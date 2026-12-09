package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.opentripplanner.ext.demandresponsivetransportation.model.DRTLeg;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.model.SystemNotice;
import org.opentripplanner.model.plan.Itinerary;
import org.opentripplanner.model.plan.Leg;
import org.opentripplanner.model.plan.StreetLeg;
import org.opentripplanner.routing.algorithm.filterchain.framework.spi.ItineraryListFilter;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decorates the car legs of RAPTOR's itineraries with the DRT provider's estimates, before any
 * other filter, so the filter chain ranks and crops on real times and costs.
 * <ul>
 *   <li><b>Access</b> (a car leg before the first transit leg): asked again by its latest dropoff,
 *   the first transit departure minus the Shotl → transit margin minus the walk from the dropoff
 *   to the platform, so each itinerary gets a DRT ride timed to its own first train. In leave-at
 *   the passenger never leaves before the requested time: when the re-timed ride would need
 *   that, or the provider answers no ride by that dropoff, the itinerary keeps the estimate the
 *   access shifting took before RAPTOR (if that one connects; in arrive-by it was asked by dropoff
 *   at the requested time, so it still arrives by then). A dropoff later than
 *   asked does not serve the itinerary.</li>
 *   <li><b>Egress</b> (a car leg after a transit leg): asked by its pickup, the transit arrival
 *   plus the walk and the egress margin.</li>
 *   <li>Any other car leg: asked by its pickup at the requested time.</li>
 * </ul>
 * All of them go in one batch per call of this filter: every leg is collected first, deduplicated
 * by its exact places and time, fetched once, and the answers are applied without further I/O.
 * Every DRT leg then becomes walk, DRT, walk ({@link DrtFinalLegs}), and a connection the real
 * times cannot make removes the itinerary.
 */
public class DecorateWithDRT implements ItineraryListFilter {

  private static final Logger LOG = LoggerFactory.getLogger(DecorateWithDRT.class);

  public static final String NO_DRT_AVAILABLE = "no-drt-available";
  /**
   * An arrive-by itinerary that, with the real DRT times, ends after the requested time: it no
   * longer answers the request, so it is removed before ranking and cropping.
   */
  public static final String DRT_ARRIVES_LATE = "drt-arrives-late";
  private final List<DemandResponsiveTransportationService> drtServices;
  private final RouteRequest request;

  /**
   * Original (non-rounded) parameters for a DRT estimate API call: a pickup time, or the latest
   * dropoff time of an access timed to its train. One instance is kept per unique call.
   */
  private record FetchParams(
    WgsCoordinate from,
    WgsCoordinate to,
    @Nullable Instant pickupTime,
    @Nullable Instant dropoffTime
  ) {
    static FetchParams byPickup(WgsCoordinate from, WgsCoordinate to, Instant pickupTime) {
      return new FetchParams(from, to, pickupTime, null);
    }

    static FetchParams byDropoff(WgsCoordinate from, WgsCoordinate to, Instant dropoffTime) {
      return new FetchParams(from, to, null, dropoffTime);
    }

    DrtEstimateItem toItem() {
      return new DrtEstimateItem(from, to, pickupTime, dropoffTime);
    }
  }

  /** Where a car leg sits in its itinerary. */
  private enum Position {
    /** Before the first transit leg, with a transit leg after it. */
    ACCESS,
    /** After a transit leg. */
    EGRESS,
    /** No transit leg in the itinerary. */
    OTHER,
  }

  public DecorateWithDRT(
    List<DemandResponsiveTransportationService> drtServices,
    RouteRequest request
  ) {
    this.drtServices = drtServices;
    this.request = request;
  }

  @Override
  public List<Itinerary> filter(List<Itinerary> itineraries) {
    return drtServices
      .stream()
      .flatMap(service -> decorateWithDeduplication(itineraries, service).stream())
      .toList();
  }

  /**
   * Three-phase decoration: collect unique requests, fetch them in one batch, apply results.
   * <p>
   * Deduplication uses exact coordinates and times (no rounding). Two legs that map to the exact
   * same API call parameters share one fetch.
   */
  private List<Itinerary> decorateWithDeduplication(
    List<Itinerary> itineraries,
    DemandResponsiveTransportationService service
  ) {
    // Phase 1: Collect unique DRT estimate requests across all itineraries
    var uniqueRequests = new LinkedHashMap<FetchParams, FetchParams>();
    var extData = request.demandResponsiveExtData();
    int totalCarLegs = 0;
    int accessLegs = 0;

    for (var itinerary : itineraries) {
      if (itinerary.isFlaggedForDeletion()) continue;
      var legs = itinerary.getLegs();
      for (var leg : legs) {
        var key = fetchParams(leg, legs);
        if (key == null) continue;
        totalCarLegs++;
        if (key.dropoffTime() != null) {
          accessLegs++;
        }
        uniqueRequests.putIfAbsent(key, key);
      }
    }

    if (uniqueRequests.isEmpty()) {
      // Nothing left to estimate, but legs the access shifting already estimated still
      // become the final legs.
      return itineraries.stream().map(i -> applyEstimates(i, Map.of())).toList();
    }

    LOG.info(
      "[DRT] decoration | totalCarLegs={} | accessLegsTimedToTheirTrain={} | uniqueEstimates={}",
      totalCarLegs,
      accessLegs,
      uniqueRequests.size()
    );

    if (extData == null) {
      // Without the DRT request data no leg can be estimated (this used to throw).
      return itineraries;
    }

    // Phase 2: Fetch every unique estimate in one batch
    var requested = new ArrayList<>(uniqueRequests.keySet());
    var responses = service.arrivalTimesBatch(
      extData.paxAppId(),
      extData.areaId(),
      extData.userId(),
      extData.rideType(),
      extData.passengers().regular(),
      extData.passengers().wheelchair(),
      DrtRequestContext.LEG_DECORATING,
      extData.passengerFareType(),
      true,
      extData.acceptLanguage(),
      extData.requestId(),
      extData.areaTimezone(),
      requested.stream().map(FetchParams::toItem).toList()
    );

    var estimates = new HashMap<FetchParams, ShotlArrivalEstimateResponse>();
    for (int i = 0; i < requested.size(); i++) {
      var params = requested.get(i);
      var response = i < responses.size() ? responses.get(i) : null;
      estimates.put(params, response);
      if (response != null) {
        LOG.info(
          "[DRT] decoration estimate | from=({},{}) → ({},{}) | pickupTime={} | dropoffTime={} | expectedPickup={} | expectedDropoff={} | walkToPickup={}s | walkFromDropoff={}s",
          params.from().latitude(),
          params.from().longitude(),
          params.to().latitude(),
          params.to().longitude(),
          params.pickupTime(),
          params.dropoffTime(),
          response.user_expected_pickup_time(),
          response.user_expected_dropoff_time(),
          seconds(response.pickup_walking_seconds()),
          seconds(response.dropoff_walking_seconds())
        );
      }
    }

    // Phase 3: Apply fetched estimates to each itinerary (CPU-only, no I/O)
    return itineraries.stream().map(i -> applyEstimates(i, estimates)).toList();
  }

  private Itinerary applyEstimates(
    Itinerary i,
    Map<FetchParams, ShotlArrivalEstimateResponse> estimates
  ) {
    if (i.isFlaggedForDeletion() || !hasDrtOrCarLeg(i)) {
      // An itinerary without a DRT leg (walk, transit with walk access) is not touched.
      return i;
    }

    var allLegs = i.getLegs();
    var decoratedLegs = new ArrayList<Leg>(allLegs.size());
    int costDelta = 0;
    for (var leg : allLegs) {
      var decorated = decorateLegFromEstimates(i, leg, allLegs, estimates);
      if (decorated != leg && position(leg, allLegs) != Position.OTHER) {
        costDelta += costDelta(leg, decorated, allLegs);
      }
      decoratedLegs.add(decorated);
      if (i.isFlaggedForDeletion()) {
        return i;
      }
    }

    var fixedLegs = fixTemporalOverlaps(decoratedLegs);
    if (costDelta != 0 && i.getGeneralizedCost() != Itinerary.UNKNOWN) {
      i.setGeneralizedCost(i.getGeneralizedCost() + costDelta);
    }
    i.setLegs(fixedLegs);
    var extData = request.demandResponsiveExtData();
    var finals = DrtFinalLegs.build(
      fixedLegs,
      extData != null ? extData.accessBufferSeconds() : 0,
      extData != null ? extData.egressBufferSeconds() : 0,
      request.preferences().walk().reluctance()
    );
    if (finals.isEmpty()) {
      LOG.info("[DRT] itinerary removed: a DRT leg cannot make its connection with the real times");
      flagForDeletion(i);
    } else {
      i.setLegs(finals.get());
      if (arrivesAfterTheRequestedTime(i)) {
        LOG.info(
          "[DRT] itinerary removed: arrive-by asked for {} and the real DRT times end at {}",
          request.dateTime(),
          i.endTime()
        );
        i.flagForDeletion(
          new SystemNotice(
            DRT_ARRIVES_LATE,
            "This itinerary is marked as deleted by the " + DRT_ARRIVES_LATE + " filter."
          )
        );
      }
    }
    return i;
  }

  private static boolean hasDrtOrCarLeg(Itinerary i) {
    return i
      .getLegs()
      .stream()
      .anyMatch(l -> l instanceof DRTLeg || (l instanceof StreetLeg sl && sl.getMode().isInCar()));
  }

  /** In arrive-by, an itinerary must end by the requested time (spec intermodal-fixes F3). */
  private boolean arrivesAfterTheRequestedTime(Itinerary i) {
    return request.arriveBy() && i.endTime().toInstant().isAfter(request.dateTime());
  }

  private Leg decorateLegFromEstimates(
    Itinerary i,
    Leg leg,
    List<Leg> allLegs,
    Map<FetchParams, ShotlArrivalEstimateResponse> estimates
  ) {
    if (!(leg instanceof StreetLeg sl) || !sl.getMode().isInCar()) {
      return leg;
    }
    var position = position(leg, allLegs);
    if (position == Position.ACCESS) {
      return decorateAccessLeg(i, sl, allLegs, estimates);
    }
    if (leg instanceof DRTLeg) {
      return leg;
    }

    boolean isEgress = position == Position.EGRESS;
    var key = fetchParams(leg, allLegs);
    var drtEstimationResponse = estimates.get(key);

    if (drtEstimationResponse == null) {
      LOG.warn(
        "[DRT] No estimate available for {} leg from ({},{}) to ({},{}) at {} — flagging itinerary for deletion",
        isEgress ? "egress" : "direct",
        leg.getFrom().coordinate.latitude(),
        leg.getFrom().coordinate.longitude(),
        leg.getTo().coordinate.latitude(),
        leg.getTo().coordinate.longitude(),
        key.pickupTime()
      );
      flagForDeletion(i);
      return leg;
    }

    long waitingSeconds;
    int legCost;
    DRTLeg drtLeg;
    if (isEgress) {
      var legStartTime = leg.getStartTime();
      // The wait is counted from when the passenger sets off from the transit stop (the start of
      // the street walk the final legs replace by the provider's walk), so no second goes
      // uncharged now that the cost takes that walk off.
      waitingSeconds = DRTLeg.computeWaitingSeconds(
        drtEstimationResponse,
        DrtFinalLegs.setOffTime(allLegs, allLegs.indexOf(leg))
      );
      legCost = DRTLeg.computeGeneralizedCost(
        drtEstimationResponse,
        request.preferences().walk().reluctance(),
        request.preferences().car().reluctance(),
        waitingSeconds,
        1.0 // waitReluctance, same as transit wait
      );
      drtLeg = new DRTLeg(sl, drtEstimationResponse, legCost, legStartTime);
    } else {
      waitingSeconds = 0;
      legCost = DRTLeg.computeGeneralizedCost(
        drtEstimationResponse,
        request.preferences().walk().reluctance(),
        request.preferences().car().reluctance()
      );
      drtLeg = new DRTLeg(sl, drtEstimationResponse, legCost);
    }

    LOG.info(
      "[DRT] {} leg decorated | from=({},{}) → ({},{}) | legStartTime={} | desiredPickupTime={} | egressBuffer={}s | shotlExpectedPickup={} | shotlExpectedDropoff={} | walkToPickup={}s | waitingSeconds={}s | cost={}",
      isEgress ? "egress" : "direct",
      leg.getFrom().coordinate.latitude(),
      leg.getFrom().coordinate.longitude(),
      leg.getTo().coordinate.latitude(),
      leg.getTo().coordinate.longitude(),
      leg.getStartTime().toInstant(),
      key.pickupTime(),
      isEgress ? egressBufferSeconds() : 0,
      Instant.ofEpochSecond(drtEstimationResponse.user_expected_pickup_time()),
      Instant.ofEpochSecond(drtEstimationResponse.user_expected_dropoff_time()),
      drtEstimationResponse.pickup_walking_seconds(),
      waitingSeconds,
      legCost
    );

    return drtLeg;
  }

  /**
   * The access leg of an itinerary with the ride timed to its first train (F2, F4): the estimate
   * asked by the latest dropoff, when it serves the itinerary; else the estimate the access
   * shifting took before RAPTOR (leave-at: by pickup at the requested time; arrive-by: by dropoff
   * at the requested time), if it connects; else no access, and the itinerary goes.
   */
  private Leg decorateAccessLeg(
    Itinerary i,
    StreetLeg leg,
    List<Leg> allLegs,
    Map<FetchParams, ShotlArrivalEstimateResponse> estimates
  ) {
    var key = fetchParams(leg, allLegs);
    var retimed = estimates.get(key);
    var beforeRaptor = leg instanceof DRTLeg drt ? drt.rideEstimate() : null;
    String rejected = retimed == null ? "no estimate by that dropoff" : null;
    if (retimed != null) {
      rejected = rejectionOf(retimed, key.dropoffTime(), firstTransitDeparture(leg, allLegs));
    }

    ShotlArrivalEstimateResponse chosen;
    if (rejected == null) {
      chosen = retimed;
    } else if (beforeRaptor != null) {
      chosen = beforeRaptor;
    } else {
      LOG.warn(
        "[DRT] access from ({},{}) to ({},{}) by dropoff {}: {} — flagging itinerary for deletion",
        key.from().latitude(),
        key.from().longitude(),
        key.to().latitude(),
        key.to().longitude(),
        key.dropoffTime(),
        rejected
      );
      flagForDeletion(i);
      return leg;
    }

    LOG.info(
      "[DRT] access leg timed to its train | from=({},{}) → ({},{}) | latestDropoff={} | {} | expectedPickup={} | expectedDropoff={} | walkToPickup={}s | walkFromDropoff={}s",
      key.from().latitude(),
      key.from().longitude(),
      key.to().latitude(),
      key.to().longitude(),
      key.dropoffTime(),
      chosen == retimed ? "re-timed" : "kept the estimate taken before RAPTOR (" + rejected + ")",
      Instant.ofEpochSecond(chosen.user_expected_pickup_time()),
      Instant.ofEpochSecond(chosen.user_expected_dropoff_time()),
      seconds(chosen.pickup_walking_seconds()),
      seconds(chosen.dropoff_walking_seconds())
    );

    if (chosen == beforeRaptor) {
      return leg;
    }
    int legCost = DRTLeg.computeGeneralizedCost(
      chosen,
      request.preferences().walk().reluctance(),
      request.preferences().car().reluctance()
    );
    return new DRTLeg(leg, chosen, legCost);
  }

  /**
   * Why a re-timed access estimate does not serve its itinerary, or null when it does: a dropoff
   * later than asked, or one whose own walk to the platform and the margin miss the train (the
   * latest dropoff was asked with a guessed walk), and in leave-at the passenger does not leave
   * (walk to the pickup) before the requested time.
   */
  @Nullable
  private String rejectionOf(
    ShotlArrivalEstimateResponse estimate,
    Instant latestDropoff,
    Instant departure
  ) {
    if (
      estimate.user_expected_dropoff_time() == null || estimate.user_expected_pickup_time() == null
    ) {
      return "an estimate without times";
    }
    if (estimate.user_expected_dropoff_time() > latestDropoff.getEpochSecond()) {
      return "dropoff later than asked";
    }
    long atThePlatform =
      estimate.user_expected_dropoff_time() +
      seconds(estimate.dropoff_walking_seconds()) +
      accessBufferSeconds();
    if (atThePlatform > departure.getEpochSecond()) {
      return "its own walk to the platform misses the train";
    }
    long leaves = estimate.user_expected_pickup_time() - seconds(estimate.pickup_walking_seconds());
    if (!request.arriveBy() && leaves < request.dateTime().getEpochSecond()) {
      return "would leave before the requested time";
    }
    return null;
  }

  /**
   * The change of generalized cost when a leg is replaced by its DRT leg: the DRT leg's cost
   * minus what the itinerary carried for the leg. An access estimated before RAPTOR carried its
   * waiting at the pickup (at the requested time) too, and its walks were already the provider's.
   * A car leg carried its street cost, and the street walks next to it carried theirs: the final
   * legs replace those walks by the provider's, which the DRT leg's cost counts, so they are
   * taken off too and each walk is counted once.
   */
  private int costDelta(Leg original, Leg decorated, List<Leg> legs) {
    if (!(decorated instanceof DRTLeg drt)) {
      return 0;
    }
    if (original instanceof DRTLeg before) {
      long waitingBefore = Math.max(
        0,
        before.rideEstimate().user_expected_pickup_time() -
        seconds(before.rideEstimate().pickup_walking_seconds()) -
        request.dateTime().getEpochSecond()
      );
      return drt.getGeneralizedCost() - (before.getGeneralizedCost() + (int) waitingBefore);
    }
    return (
      drt.getGeneralizedCost() -
      original.getGeneralizedCost() -
      DrtFinalLegs.replacedWalkCost(legs, legs.indexOf(original))
    );
  }

  /**
   * The estimate a car leg is asked for, or null for a leg that needs none (not a car leg, or a
   * DRT leg already estimated that is not an access to time to its train). Asked from the
   * passenger's point and the transit stop (the access from the origin to the stop it boards,
   * the egress from the stop it alights at to the destination), so the provider's walking
   * seconds cover the whole walk.
   */
  @Nullable
  private FetchParams fetchParams(Leg leg, List<Leg> legs) {
    if (!(leg instanceof StreetLeg sl) || !sl.getMode().isInCar()) {
      return null;
    }
    var position = position(leg, legs);
    int index = legs.indexOf(leg);
    switch (position) {
      case ACCESS -> {
        WgsCoordinate to = leg.getTo().coordinate;
        Leg firstTransit = null;
        for (int j = index + 1; j < legs.size(); j++) {
          if (legs.get(j).isTransitLeg()) {
            firstTransit = legs.get(j);
            to = firstTransit.getFrom().coordinate;
            break;
          }
        }
        var latestDropoff = firstTransit
          .getStartTime()
          .toInstant()
          .minusSeconds(accessBufferSeconds())
          .minusSeconds(walkToPlatformSeconds(leg, legs, index));
        return FetchParams.byDropoff(legs.get(0).getFrom().coordinate, to, latestDropoff);
      }
      case EGRESS -> {
        if (leg instanceof DRTLeg) {
          return null;
        }
        WgsCoordinate from = leg.getFrom().coordinate;
        for (int j = index - 1; j >= 0; j--) {
          if (legs.get(j).isTransitLeg()) {
            from = legs.get(j).getTo().coordinate;
            break;
          }
        }
        var to = legs.get(legs.size() - 1).getTo().coordinate;
        var pickupTime = leg.getStartTime().toInstant().plusSeconds(egressBufferSeconds());
        return FetchParams.byPickup(from, to, pickupTime);
      }
      default -> {
        if (leg instanceof DRTLeg) {
          return null;
        }
        return FetchParams.byPickup(
          legs.get(0).getFrom().coordinate,
          legs.get(legs.size() - 1).getTo().coordinate,
          request.dateTime()
        );
      }
    }
  }

  /**
   * The walk from the dropoff to the platform, which the dropoff must leave time for. It is not
   * known before the estimate: taken from the estimate of the same station before RAPTOR when
   * there is one, else from the walk RAPTOR's own access path drew after the car.
   */
  private static long walkToPlatformSeconds(Leg carLeg, List<Leg> legs, int index) {
    if (carLeg instanceof DRTLeg drt && drt.rideEstimate().dropoff_walking_seconds() != null) {
      return Math.max(0, drt.rideEstimate().dropoff_walking_seconds());
    }
    long walk = 0;
    for (int j = index + 1; j < legs.size() && !legs.get(j).isTransitLeg(); j++) {
      walk += Math.max(0, legs.get(j).getDuration().toSeconds());
    }
    return walk;
  }

  private static Position position(Leg leg, List<Leg> legs) {
    int index = legs.indexOf(leg);
    for (int j = 0; j < index; j++) {
      if (legs.get(j).isTransitLeg()) {
        return Position.EGRESS;
      }
    }
    for (int j = index + 1; j < legs.size(); j++) {
      if (legs.get(j).isTransitLeg()) {
        return Position.ACCESS;
      }
    }
    return Position.OTHER;
  }

  /** The departure of the first transit leg after an access leg. */
  private static Instant firstTransitDeparture(Leg access, List<Leg> legs) {
    for (int j = legs.indexOf(access) + 1; j < legs.size(); j++) {
      if (legs.get(j).isTransitLeg()) {
        return legs.get(j).getStartTime().toInstant();
      }
    }
    throw new IllegalStateException("an access leg without a transit leg after it");
  }

  private int accessBufferSeconds() {
    var extData = request.demandResponsiveExtData();
    return extData != null ? extData.accessBufferSeconds() : 0;
  }

  private int egressBufferSeconds() {
    var extData = request.demandResponsiveExtData();
    return extData != null ? extData.egressBufferSeconds() : 0;
  }

  private static long seconds(@Nullable Long value) {
    return value == null ? 0L : value;
  }

  private static void flagForDeletion(Itinerary i) {
    i.flagForDeletion(
      new SystemNotice(
        NO_DRT_AVAILABLE,
        "This itinerary is marked as deleted by the " + NO_DRT_AVAILABLE + " filter."
      )
    );
  }

  /**
   * After DRT decoration the leg times may change, creating overlaps or gaps.
   * <p>
   * For <b>DRT legs</b>: only fix overlaps (shift forward). Gaps before a DRT leg represent
   * real waiting time for the DRT vehicle and must be preserved — they are penalized in the
   * generalized cost instead.
   * <p>
   * For <b>non-DRT non-transit legs</b> (walks): fix both overlaps and gaps so the timeline
   * is seamless. In particular, the walk after a DRT leg should start immediately when the
   * DRT leg ends (no stale gap from pre-decoration times).
   */
  private static List<Leg> fixTemporalOverlaps(List<Leg> legs) {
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
}
