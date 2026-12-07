package org.opentripplanner.routing.algorithm;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import javax.annotation.Nullable;
import org.opentripplanner.ext.demandresponsivetransportation.DemandResponsiveTransportationService;
import org.opentripplanner.ext.demandresponsivetransportation.DrtIoExecutor;
import org.opentripplanner.ext.demandresponsivetransportation.DrtLogContext;
import org.opentripplanner.ext.demandresponsivetransportation.DrtRequestContext;
import org.opentripplanner.ext.demandresponsivetransportation.model.DRTLeg;
import org.opentripplanner.framework.application.OTPFeature;
import org.opentripplanner.framework.application.OTPRequestTimeoutException;
import org.opentripplanner.model.plan.Itinerary;
import org.opentripplanner.model.plan.Leg;
import org.opentripplanner.model.plan.StreetLeg;
import org.opentripplanner.model.plan.grouppriority.TransitGroupPriorityItineraryDecorator;
import org.opentripplanner.model.plan.paging.cursor.PageCursorInput;
import org.opentripplanner.raptor.api.request.RaptorTuningParameters;
import org.opentripplanner.raptor.api.request.SearchParams;
import org.opentripplanner.routing.algorithm.filterchain.ItineraryListFilterChain;
import org.opentripplanner.routing.algorithm.mapping.PagingServiceFactory;
import org.opentripplanner.routing.algorithm.mapping.RouteRequestToFilterChainMapper;
import org.opentripplanner.routing.algorithm.mapping.RoutingResponseMapper;
import org.opentripplanner.routing.algorithm.raptoradapter.router.AdditionalSearchDays;
import org.opentripplanner.routing.algorithm.raptoradapter.router.FilterTransitWhenDirectModeIsEmpty;
import org.opentripplanner.routing.algorithm.raptoradapter.router.TransitRouter;
import org.opentripplanner.routing.algorithm.raptoradapter.router.street.DirectFlexRouter;
import org.opentripplanner.routing.algorithm.raptoradapter.router.street.DirectStreetRouter;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.routing.api.response.RoutingError;
import org.opentripplanner.routing.api.response.RoutingErrorCode;
import org.opentripplanner.routing.api.response.RoutingResponse;
import org.opentripplanner.routing.error.RoutingValidationException;
import org.opentripplanner.routing.framework.DebugTimingAggregator;
import org.opentripplanner.service.paging.PagingService;
import org.opentripplanner.standalone.api.OtpServerRequestContext;
import org.opentripplanner.street.search.TraverseMode;
import org.opentripplanner.transit.model.network.grouppriority.TransitGroupPriorityService;
import org.opentripplanner.utils.time.ServiceDateUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Does a complete transit search, including access and egress legs.
 * <p>
 * This class has a request scope, hence the "Worker" name.
 */
public class RoutingWorker {

  private static final Logger LOG = LoggerFactory.getLogger(RoutingWorker.class);

  /** An object that accumulates profiling and debugging info for inclusion in the response. */
  private final DebugTimingAggregator debugTimingAggregator;

  private final RouteRequest request;
  private final OtpServerRequestContext serverContext;
  /**
   * The transit service time-zero normalized for the current search. All transit times are relative
   * to a "time-zero". This enables us to use an integer(small memory footprint). The times are
   * number for seconds past the {@code transitSearchTimeZero}. In the internal model all times are
   * stored relative to the {@link java.time.LocalDate}, but to be able
   * to compare trip times for different service days we normalize all times by calculating an
   * offset. Now all times for the selected trip patterns become relative to the {@code
   * transitSearchTimeZero}.
   */
  private final ZonedDateTime transitSearchTimeZero;
  private final AdditionalSearchDays additionalSearchDays;
  private final TransitGroupPriorityService transitGroupPriorityService;
  private SearchParams raptorSearchParamsUsed = null;
  private PageCursorInput pageCursorInput = null;

  public RoutingWorker(OtpServerRequestContext serverContext, RouteRequest request, ZoneId zoneId) {
    request.applyPageCursor();
    this.request = request;
    this.serverContext = serverContext;
    this.debugTimingAggregator = new DebugTimingAggregator(
      serverContext.meterRegistry(),
      request.preferences().system().tags()
    );
    this.transitSearchTimeZero = ServiceDateUtils.asStartOfService(request.dateTime(), zoneId);
    this.additionalSearchDays = createAdditionalSearchDays(
      serverContext.raptorTuningParameters(),
      zoneId,
      request
    );
    this.transitGroupPriorityService = TransitGroupPriorityService.of(
      request.preferences().transit().relaxTransitGroupPriority(),
      request.journey().transit().priorityGroupsByAgency(),
      request.journey().transit().priorityGroupsGlobal()
    );
  }

  public RoutingResponse route() {
    OTPRequestTimeoutException.checkForTimeout();

    // If no direct mode is set, then we set one.
    // See {@link FilterTransitWhenDirectModeIsEmpty}
    var emptyDirectModeHandler = new FilterTransitWhenDirectModeIsEmpty(
      request.journey().direct().mode()
    );

    request.journey().direct().setMode(emptyDirectModeHandler.resolveDirectMode());

    this.debugTimingAggregator.finishedPrecalculating();

    var itineraries = Collections.synchronizedList(new ArrayList<Itinerary>());
    var routingErrors = Collections.synchronizedSet(new HashSet<RoutingError>());

    if (OTPFeature.ParallelRouting.isOn()) {
      // TODO: This is not using {@link OtpRequestThreadFactory} which means we do not get
      //       graceful timeout handling here. DrtLogContext carries the log trace parameters
      //       (the request's correlationId) to the threads.
      try {
        CompletableFuture.allOf(
          CompletableFuture.runAsync(
            DrtLogContext.withCallerContext(() -> routeDirectStreet(itineraries, routingErrors))
          ),
          CompletableFuture.runAsync(
            DrtLogContext.withCallerContext(() -> routeDirectFlex(itineraries, routingErrors))
          ),
          CompletableFuture.runAsync(
            DrtLogContext.withCallerContext(() -> routeTransit(itineraries, routingErrors))
          )
        ).join();
      } catch (CompletionException e) {
        RoutingValidationException.unwrapAndRethrowCompletionException(e);
      }
    } else {
      // Direct street routing
      routeDirectStreet(itineraries, routingErrors);

      // Direct flex routing
      routeDirectFlex(itineraries, routingErrors);

      // Transit routing
      routeTransit(itineraries, routingErrors);
    }

    // Set C2 value for Street and FLEX if transit-group-priority is used
    new TransitGroupPriorityItineraryDecorator(transitGroupPriorityService).decorate(itineraries);

    debugTimingAggregator.finishedRouting();

    // Filter itineraries
    List<Itinerary> filteredItineraries;
    {
      // Remove walk-only results when using direct flex mode since we expect
      // actual flex service usage, not just walking.
      // DRT is excluded: the walk-only itinerary should compete naturally with DRT
      // and transit results so the best solution (WALK, DRT, or both) is returned.
      boolean removeWalkAllTheWayResultsFromDirectFlex =
        request.journey().direct().mode() == StreetMode.FLEXIBLE;

      ItineraryListFilterChain filterChain = RouteRequestToFilterChainMapper.createFilterChain(
        request,
        serverContext,
        earliestDepartureTimeUsed(),
        searchWindowUsed(),
        emptyDirectModeHandler.removeWalkAllTheWayResults() ||
        removeWalkAllTheWayResultsFromDirectFlex,
        it -> pageCursorInput = it
      );

      filteredItineraries = filterChain.filter(itineraries);
      routingErrors.addAll(filterChain.getRoutingErrors());
    }
    routingErrors.addAll(
      drtEstimateFailures(serverContext.demandResponsiveTransportationServices())
    );

    if (LOG.isDebugEnabled()) {
      LOG.debug(
        "Return TripPlan with {} filtered itineraries out of {} total.",
        filteredItineraries.stream().filter(it -> !it.isFlaggedForDeletion()).count(),
        itineraries.size()
      );
    }

    this.debugTimingAggregator.finishedFiltering();

    // Restore original directMode.
    request.journey().direct().setMode(emptyDirectModeHandler.originalDirectMode());

    // Adjust the search-window for the next search if the current search-window
    // is off (too few or too many results found).

    var pagingService = createPagingService(itineraries);

    return RoutingResponseMapper.map(
      request,
      raptorSearchParamsUsed,
      filteredItineraries,
      routingErrors,
      debugTimingAggregator,
      serverContext.transitService(),
      pagingService
    );
  }

  private static AdditionalSearchDays createAdditionalSearchDays(
    RaptorTuningParameters raptorTuningParameters,
    ZoneId zoneId,
    RouteRequest request
  ) {
    var searchDateTime = ZonedDateTime.ofInstant(request.dateTime(), zoneId);
    var maxWindow = raptorTuningParameters.dynamicSearchWindowCoefficients().maxWindow();

    return new AdditionalSearchDays(
      request.arriveBy(),
      searchDateTime,
      request.searchWindow(),
      maxWindow,
      request.preferences().system().maxJourneyDuration()
    );
  }

  /**
   * Calculate the earliest-departure-time used in the transit search.
   * This method returns {@code null} if no transit search is performed.
   */
  @Nullable
  private Instant earliestDepartureTimeUsed() {
    if (raptorSearchParamsUsed == null) {
      return null;
    }
    if (!raptorSearchParamsUsed.isEarliestDepartureTimeSet()) {
      return null;
    }
    return transitSearchTimeZero
      .plusSeconds(raptorSearchParamsUsed.earliestDepartureTime())
      .toInstant();
  }

  /**
   * Calculate the search-window earliest-departure-time used in the transit search.
   * This method returns {@code null} if no transit search is performed.
   */
  @Nullable
  private Duration searchWindowUsed() {
    return raptorSearchParamsUsed == null
      ? null
      : Duration.ofSeconds(raptorSearchParamsUsed.searchWindowInSeconds());
  }

  private List<Itinerary> routeDirectStreet(
    List<Itinerary> itineraries,
    Collection<RoutingError> routingErrors
  ) {
    // TODO: Add support for via search to the direct-street search and remove this.
    //       The direct search is used to prune away silly transit results and it
    //       would be nice to also support via as a feature in the direct-street
    //       search.
    if (request.isViaSearch()) {
      return null;
    }

    debugTimingAggregator.startedDirectStreetRouter();
    try {
      var directResults = DirectStreetRouter.route(serverContext, request);
      // If direct mode is DRT, shift the itineraries with real DRT data (times, cost)
      // BEFORE the filter chain runs, so cost-based filters see the real DRT cost.
      if (request.journey().direct().mode() == StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION) {
        directResults = shiftDirectDrtItineraries(directResults);
        // Also run a WALK direct search so the walk-only baseline enters the filter
        // chain and prunes transit itineraries that are worse than just walking.
        var savedMode = request.journey().direct().mode();
        request.journey().direct().setMode(StreetMode.WALK);
        try {
          itineraries.addAll(DirectStreetRouter.route(serverContext, request));
        } finally {
          request.journey().direct().setMode(savedMode);
        }
      }
      itineraries.addAll(directResults);
    } catch (RoutingValidationException e) {
      routingErrors.addAll(e.getRoutingErrors());
    } finally {
      debugTimingAggregator.finishedDirectStreetRouter();
    }
    return null;
  }

  /**
   * A routing error for each DRT provider that failed this request (refused it, or could not
   * answer), next to the itineraries that need no estimate (spec intermodal-fixes F7). A leg the
   * provider refused on its own is not a failure.
   */
  static List<RoutingError> drtEstimateFailures(
    @Nullable List<DemandResponsiveTransportationService> services
  ) {
    if (services == null) {
      return List.of();
    }
    return services
      .stream()
      .map(DemandResponsiveTransportationService::estimateFailure)
      .flatMap(Optional::stream)
      .map(f -> new RoutingError(RoutingErrorCode.DRT_ESTIMATE_FAILED, null, f.description()))
      .toList();
  }

  /**
   * For each direct DRT itinerary, call the DRT provider API to replace stale A*-based car
   * times and costs with real DRT pickup/dropoff times and correctly computed generalized cost.
   * This is analogous to what {@link DemandResponsiveTransportationAccessShifter} does for
   * DRT access legs before Raptor.
   * <p>
   * Itineraries for which the DRT service returns no estimate are discarded.
   */
  private List<Itinerary> shiftDirectDrtItineraries(List<Itinerary> itineraries) {
    var drtServices = serverContext.demandResponsiveTransportationServices();
    if (drtServices == null || drtServices.isEmpty()) {
      return itineraries;
    }
    if (request.demandResponsiveExtData() == null) {
      return itineraries;
    }

    var service = drtServices.get(0);
    double walkReluctance = request.preferences().walk().reluctance();
    double carReluctance = request.preferences().car().reluctance();

    ExecutorService io = DrtIoExecutor.getInstance();
    var futures = itineraries
      .stream()
      .map(i ->
        CompletableFuture.supplyAsync(
          () -> shiftDirectDrtItinerary(request, i, service, walkReluctance, carReluctance),
          io
        )
      )
      .toList();
    return futures.stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();
  }

  /**
   * Shift a single direct DRT itinerary by calling the DRT API for each car leg,
   * replacing it with a {@link DRTLeg} that has real times and correct generalized cost.
   * <p>
   * Both modes ask the ride from the itinerary's origin to its destination, as the access
   * re-timing does (spec intermodal-fixes F2), so the provider's walks are the whole walks the
   * final legs show, and they replace the street walks next to the car leg in the cost too.
   * Leave-at asks it by pickup at the requested time. Arrive-by asks it by its latest dropoff, the
   * requested arrival minus the walk from the dropoff to the destination. That walk is OTP's
   * street walk after the car leg (no estimate exists before this ask). The passenger then leaves
   * in time for the pickup (no wait), and the legs before the ride move with it. Whether the
   * answer still arrives by the requested time is the decoration's real-answer check (F3): an
   * itinerary that ends late is removed there.
   *
   * @return the updated itinerary, or {@code null} if DRT is not available for this trip: no
   *         answer, or an answer without its pickup or dropoff time (no times are invented).
   */
  @Nullable
  static Itinerary shiftDirectDrtItinerary(
    RouteRequest request,
    Itinerary itinerary,
    DemandResponsiveTransportationService service,
    double walkReluctance,
    double carReluctance
  ) {
    var extData = request.demandResponsiveExtData();
    var allLegs = itinerary.getLegs();
    var updatedLegs = new ArrayList<Leg>(allLegs.size());
    int costDelta = 0;

    for (int index = 0; index < allLegs.size(); index++) {
      var leg = allLegs.get(index);
      if (leg instanceof StreetLeg sl && sl.getMode().isInCar()) {
        Instant latestDropoff = request.arriveBy()
          ? request.dateTime().minusSeconds(walkAfterSeconds(allLegs, index))
          : null;
        var origin = allLegs.get(0).getFrom().coordinate;
        var destination = allLegs.get(allLegs.size() - 1).getTo().coordinate;
        var drtResponse = latestDropoff != null
          ? service.arrivalTimesByDropoff(
            extData.paxAppId(),
            extData.areaId(),
            extData.userId(),
            extData.rideType(),
            origin,
            destination,
            extData.passengers().regular(),
            extData.passengers().wheelchair(),
            latestDropoff,
            DrtRequestContext.DIRECT_SHIFTING,
            extData.passengerFareType(),
            extData.acceptLanguage(),
            extData.requestId(),
            extData.areaTimezone()
          )
          : service.arrivalTimes(
            extData.paxAppId(),
            extData.areaId(),
            extData.userId(),
            extData.rideType(),
            origin,
            destination,
            extData.passengers().regular(),
            extData.passengers().wheelchair(),
            request.dateTime(),
            DrtRequestContext.DIRECT_SHIFTING,
            extData.passengerFareType(),
            true,
            extData.acceptLanguage(),
            extData.requestId(),
            extData.areaTimezone()
          );

        if (
          drtResponse == null ||
          drtResponse.user_expected_pickup_time() == null ||
          drtResponse.user_expected_dropoff_time() == null
        ) {
          LOG.warn(
            "No DRT estimate with times for direct ride ({},{}) → ({},{}), discarding itinerary",
            origin.latitude(),
            origin.longitude(),
            destination.latitude(),
            destination.longitude()
          );
          return null;
        }

        // Leave-at: the user departs at request.dateTime(), and waits at the pickup point until
        // the vehicle comes. Arrive-by: the user leaves in time for the pickup, without a wait.
        var legStartTime = request.dateTime().atZone(sl.getStartTime().getZone());
        long waitingSeconds = latestDropoff != null
          ? 0
          : DRTLeg.computeWaitingSeconds(drtResponse, legStartTime);
        int legCost = DRTLeg.computeGeneralizedCost(
          drtResponse,
          walkReluctance,
          carReluctance,
          waitingSeconds,
          1.0 // waitReluctance, same as transit wait
        );
        costDelta += legCost - sl.getGeneralizedCost() - adjacentWalkCost(allLegs, index);
        updatedLegs.add(
          latestDropoff != null
            ? new DRTLeg(sl, drtResponse, legCost)
            : new DRTLeg(sl, drtResponse, legCost, legStartTime)
        );

        LOG.info(
          "[DRT] direct decoration | from=({},{}) → ({},{}) | {}={} | expectedPickup={} | expectedDropoff={} | walkToPickup={}s | walkFromDropoff={}s | waitingSeconds={}s | cost={}",
          sl.getFrom().coordinate.latitude(),
          sl.getFrom().coordinate.longitude(),
          sl.getTo().coordinate.latitude(),
          sl.getTo().coordinate.longitude(),
          latestDropoff != null ? "latestDropoff" : "pickupTime",
          latestDropoff != null ? latestDropoff : request.dateTime(),
          drtResponse.user_expected_pickup_time(),
          drtResponse.user_expected_dropoff_time(),
          drtResponse.pickup_walking_seconds() != null ? drtResponse.pickup_walking_seconds() : 0L,
          drtResponse.dropoff_walking_seconds() != null
            ? drtResponse.dropoff_walking_seconds()
            : 0L,
          waitingSeconds,
          legCost
        );
      } else {
        updatedLegs.add(leg);
      }
    }

    // Arrive-by: the legs before the ride end when it starts (the passenger leaves later or
    // earlier than the street search guessed).
    if (request.arriveBy()) {
      updatedLegs = alignLegsBeforeFirstDrtLeg(updatedLegs);
    }

    // Fix temporal overlaps: if the DRT leg times push into adjacent walk legs, shift them.
    updatedLegs = fixTemporalOverlaps(updatedLegs);

    // setLegs recalculates duration, walkDuration, etc. from the new leg times.
    itinerary.setLegs(updatedLegs);

    // Update the itinerary-level generalized cost with the delta between real DRT and A* car cost.
    if (itinerary.getGeneralizedCost() != Itinerary.UNKNOWN && costDelta != 0) {
      itinerary.setGeneralizedCost(itinerary.getGeneralizedCost() + costDelta);
    }

    return itinerary;
  }

  /** The street time after a direct car leg, to the destination: the walk from the dropoff. */
  private static long walkAfterSeconds(List<Leg> legs, int carLegIndex) {
    long walk = 0;
    for (int j = carLegIndex + 1; j < legs.size(); j++) {
      walk += Math.max(0, legs.get(j).getDuration().toSeconds());
    }
    return walk;
  }

  /**
   * The cost of the street walks right before and after a car leg: the final legs replace them by
   * the provider's walks, which the DRT leg's cost already counts.
   */
  private static int adjacentWalkCost(List<Leg> legs, int carLegIndex) {
    int cost = 0;
    for (int j : new int[] { carLegIndex - 1, carLegIndex + 1 }) {
      if (
        j >= 0 &&
        j < legs.size() &&
        legs.get(j) instanceof StreetLeg walk &&
        walk.getMode() == TraverseMode.WALK
      ) {
        cost += walk.getGeneralizedCost();
      }
    }
    return cost;
  }

  /** Each leg before the first DRT leg is moved to end where the next one starts. */
  private static ArrayList<Leg> alignLegsBeforeFirstDrtLeg(ArrayList<Leg> legs) {
    int first = -1;
    for (int i = 0; i < legs.size(); i++) {
      if (legs.get(i) instanceof DRTLeg) {
        first = i;
        break;
      }
    }
    var result = new ArrayList<>(legs);
    for (int j = first - 1; j >= 0; j--) {
      var leg = result.get(j);
      var shift = Duration.between(leg.getEndTime(), result.get(j + 1).getStartTime());
      if (!shift.isZero()) {
        result.set(j, leg.withTimeShift(shift));
      }
    }
    return result;
  }

  /**
   * After DRT leg times are replaced, fix the timeline so non-DRT legs (walks) connect
   * seamlessly with the DRT leg. DRT legs only have overlaps fixed; gaps before DRT legs
   * represent waiting time and are preserved.
   */
  private static ArrayList<Leg> fixTemporalOverlaps(ArrayList<Leg> legs) {
    var result = new ArrayList<Leg>(legs.size());
    ZonedDateTime previousEnd = null;
    for (Leg leg : legs) {
      if (previousEnd != null && !leg.isTransitLeg()) {
        boolean isDrt = leg instanceof DRTLeg;
        boolean hasOverlap = leg.getStartTime().isBefore(previousEnd);
        boolean hasGap = leg.getStartTime().isAfter(previousEnd);

        // DRT legs: only fix overlaps (preserve gaps = waiting time)
        // Non-DRT legs: fix both overlaps and gaps
        if (hasOverlap || (hasGap && !isDrt)) {
          Duration shift = Duration.between(leg.getStartTime(), previousEnd);
          leg = leg.withTimeShift(shift);
        }
      }
      result.add(leg);
      previousEnd = leg.getEndTime();
    }
    return result;
  }

  private Void routeDirectFlex(
    List<Itinerary> itineraries,
    Collection<RoutingError> routingErrors
  ) {
    if (!OTPFeature.FlexRouting.isOn()) {
      return null;
    }

    debugTimingAggregator.startedDirectFlexRouter();
    try {
      itineraries.addAll(DirectFlexRouter.route(serverContext, request, additionalSearchDays));
    } catch (RoutingValidationException e) {
      routingErrors.addAll(e.getRoutingErrors());
    } finally {
      debugTimingAggregator.finishedDirectFlexRouter();
    }
    return null;
  }

  private Void routeTransit(List<Itinerary> itineraries, Collection<RoutingError> routingErrors) {
    debugTimingAggregator.startedTransitRouting();
    try {
      var transitResults = TransitRouter.route(
        request,
        serverContext,
        transitGroupPriorityService,
        transitSearchTimeZero,
        additionalSearchDays,
        debugTimingAggregator
      );
      raptorSearchParamsUsed = transitResults.getSearchParams();
      itineraries.addAll(transitResults.getItineraries());
    } catch (RoutingValidationException e) {
      routingErrors.addAll(e.getRoutingErrors());
    } finally {
      debugTimingAggregator.finishedTransitRouter();
    }
    return null;
  }

  private Instant searchStartTime() {
    return transitSearchTimeZero.toInstant();
  }

  private PagingService createPagingService(List<Itinerary> itineraries) {
    return PagingServiceFactory.createPagingService(
      searchStartTime(),
      serverContext.transitTuningParameters(),
      serverContext.raptorTuningParameters(),
      request,
      raptorSearchParamsUsed,
      pageCursorInput,
      itineraries
    );
  }
}
