package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.RoutingAccessEgress;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.street.search.state.CarPickupState;
import org.opentripplanner.transit.model.framework.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Replaces the car duration and cost of each DRT access with the provider's estimate at the
 * requested time, before Raptor. The access keeps no departure shift: its duration already runs
 * from the door (walk, wait, ride, walk, margin; see
 * {@link DemandResponsiveTransportationAccessAdapter}).
 */
public class DemandResponsiveTransportationAccessShifter {

  private static final Logger LOG = LoggerFactory.getLogger(
    DemandResponsiveTransportationAccessShifter.class
  );

  /**
   * Given a list of {@link RoutingAccessEgress}, shift the ones that contain driving
   * so that they use actual DRT travel times instead of car-based durations.
   * <p>
   * For access: calls Shotl with origin → stop coordinates, shifts pickup time and duration.
   * For egress: calls Shotl with stop → destination coordinates, adjusts duration.
   */
  public static List<RoutingAccessEgress> shiftAccesses(
    boolean isAccess,
    List<RoutingAccessEgress> results,
    List<DemandResponsiveTransportationService> services,
    RouteRequest request,
    Instant now
  ) {
    if (!isAccess) {
      // Egress shifting is deferred to the leg decoration phase (DecorateWithDRT),
      // which has the actual transit arrival time to use as the pickup time.
      // The DRT egress reluctance is already applied during the CAR street search
      // (in TransitRouter.fetchAccessEgresses) to inflate the egress generalized cost.
      return results;
    }

    if (!shouldShift(request, Instant.now())) {
      return results;
    }

    var fromCoordinate = new WgsCoordinate(request.from().getCoordinate());
    // The final legs ask from the origin to the transit stop itself, so the provider's walking
    // seconds cover the whole walk; older callers ask to the car drop-off vertex.
    boolean finalLegs =
      request.demandResponsiveExtData() != null && request.demandResponsiveExtData().finalLegs();
    Instant desiredPickupTime = request.dateTime();

    // Phase 1: Identify car accesses and collect unique (from, to, pickupTime) keys
    record ShiftKey(WgsCoordinate from, WgsCoordinate to, Instant pickupTime) {}
    record AccessEntry(RoutingAccessEgress ae, ShiftKey key) {}
    var carAccesses = new ArrayList<AccessEntry>();
    var shifted = new ArrayList<RoutingAccessEgress>();
    var uniqueKeys = new LinkedHashMap<ShiftKey, ShiftKey>();

    for (var ae : results) {
      if (!ae.getLastState().containsModeCar()) {
        shifted.add(ae);
        continue;
      }
      var stopCoord = finalLegs ? stopCoordinate(ae) : stopCoordinateFromAccessEgress(ae, true);
      var key = new ShiftKey(fromCoordinate, stopCoord, desiredPickupTime);
      carAccesses.add(new AccessEntry(ae, key));
      uniqueKeys.putIfAbsent(key, key);
    }

    if (carAccesses.isEmpty()) {
      return results;
    }

    LOG.info(
      "[DRT] ACCESS shifting | totalCarAccesses={} | uniqueEstimates={}",
      carAccesses.size(),
      uniqueKeys.size()
    );

    // Phase 2: Fetch every unique estimate in one batch
    var keys = new ArrayList<>(uniqueKeys.keySet());
    var shiftResults = new HashMap<ShiftKey, Result<DrtShiftResult, Error>>();
    var ext = request.demandResponsiveExtData();
    if (ext != null) {
      var items = keys
        .stream()
        .map(key -> new DrtEstimateItem(key.from(), key.to(), key.pickupTime()))
        .toList();
      var responses = services
        .get(0)
        .arrivalTimesBatch(
          ext.paxAppId(),
          ext.areaId(),
          ext.userId(),
          ext.rideType(),
          ext.passengers().regular(),
          ext.passengers().wheelchair(),
          DrtRequestContext.ACCESS_SHIFTING,
          ext.passengerFareType(),
          true,
          ext.acceptLanguage(),
          ext.requestId(),
          ext.areaTimezone(),
          items
        );
      for (int i = 0; i < keys.size(); i++) {
        var key = keys.get(i);
        var response = i < responses.size() ? responses.get(i) : null;
        var result = shiftFrom(key.pickupTime(), response, key.from(), key.to());
        if (result.isFailure()) {
          LOG.error(
            "Could not fetch DRT estimate from ({},{}) to ({},{}): {}",
            key.from().latitude(),
            key.from().longitude(),
            key.to().latitude(),
            key.to().longitude(),
            result.failureValue()
          );
        }
        shiftResults.put(key, result);
      }
    }

    // Phase 3: Apply results — build adapters for successes, discard failures
    var preferences = request.preferences();
    int accessBufferSeconds = request.demandResponsiveExtData() != null
      ? request.demandResponsiveExtData().accessBufferSeconds()
      : 0;
    // Raptor adds the transfer slack after an access with a ride; the adapter takes it off its
    // duration so the connection needs only the drop-off, the walk and the margin (F18).
    int transferSlackSeconds = (int) preferences.transfer().slack().toSeconds();
    for (var access : carAccesses) {
      var result = shiftResults.get(access.key());
      if (result != null && result.isSuccess()) {
        var shift = result.successValue();
        shifted.add(
          new DemandResponsiveTransportationAccessAdapter(
            access.ae(),
            shift.pickupDelay(),
            shift.drtTravelDuration(),
            shift.walkToPickupSeconds(),
            shift.walkFromDropoffSeconds(),
            shift.waitingSeconds(),
            accessBufferSeconds,
            transferSlackSeconds,
            preferences.walk().reluctance(),
            preferences.car().reluctance(),
            shift.shotlResponse()
          )
        );
      }
    }

    return shifted;
  }

  /** The transit stop an access reaches: the vertex of its last state. */
  private static WgsCoordinate stopCoordinate(RoutingAccessEgress ae) {
    var vertex = ae.getLastState().getVertex();
    return new WgsCoordinate(vertex.getLat(), vertex.getLon());
  }

  private static WgsCoordinate stopCoordinateFromAccessEgress(
    RoutingAccessEgress ae,
    boolean isAccess
  ) {
    var state = ae.getLastState();
    if (isAccess) {
      // For access: walk backward from TransitStopVertex through the WALK_FROM_DROP_OFF
      // states to find the car drop-off vertex (last IN_CAR state). This matches
      // the coordinate the leg decorator uses as the car leg's "to" place, which is
      // determined by the CarPickupState split in GraphPathToItineraryMapper.sliceStates.
      while (state.getBackState() != null && state.getCarPickupState() != CarPickupState.IN_CAR) {
        state = state.getBackState();
      }
    } else {
      // For egress (reversed chain with proper CarPickupState after State.reverse() fix):
      // DestinationVertex(WALK_FROM_DROP_OFF) -> ... -> IN_CAR -> ... -> WALK_TO_PICKUP -> ... -> TransitStopVertex
      // Walk backward from DestinationVertex through WALK_FROM_DROP_OFF and IN_CAR states
      // to find the car pickup boundary (first WALK_TO_PICKUP). This matches the coordinate
      // the leg decorator uses as the car leg's "from" place.
      while (
        state.getBackState() != null && state.getCarPickupState() != CarPickupState.WALK_TO_PICKUP
      ) {
        state = state.getBackState();
      }
    }
    var vertex = state.getVertex();
    return new WgsCoordinate(vertex.getLat(), vertex.getLon());
  }

  private static boolean shouldShift(RouteRequest req, Instant now) {
    return (
      (req.journey().modes().accessMode == StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION ||
        req.journey().modes().egressMode == StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION) &&
      !req.arriveBy()
    );
  }

  private static Result<DrtShiftResult, Error> shiftTime(
    RouteRequest req,
    List<DemandResponsiveTransportationService> services,
    Instant now,
    WgsCoordinate fromCoordinate,
    WgsCoordinate toCoordinate,
    boolean isAccess
  ) {
    if (req.demandResponsiveExtData() == null) {
      return Result.failure(Error.NO_ARRIVAL_FOR_LOCATION);
    }

    var service = services.get(0);

    Instant desiredPickupTime = req.dateTime();

    var drtEstimationResponse = service.arrivalTimes(
      req.demandResponsiveExtData().paxAppId(),
      req.demandResponsiveExtData().areaId(),
      req.demandResponsiveExtData().userId(),
      req.demandResponsiveExtData().rideType(),
      fromCoordinate,
      toCoordinate,
      req.demandResponsiveExtData().passengers().regular(),
      req.demandResponsiveExtData().passengers().wheelchair(),
      desiredPickupTime,
      isAccess ? DrtRequestContext.ACCESS_SHIFTING : DrtRequestContext.EGRESS_SHIFTING,
      req.demandResponsiveExtData().passengerFareType(),
      true,
      req.demandResponsiveExtData().acceptLanguage(),
      req.demandResponsiveExtData().requestId(),
      req.demandResponsiveExtData().areaTimezone()
    );
    return shiftFrom(desiredPickupTime, drtEstimationResponse, fromCoordinate, toCoordinate);
  }

  /** The time shift an estimate gives a DRT access leg; a failure when there is none. */
  private static Result<DrtShiftResult, Error> shiftFrom(
    Instant desiredPickupTime,
    ShotlArrivalEstimateResponse drtEstimationResponse,
    WgsCoordinate fromCoordinate,
    WgsCoordinate toCoordinate
  ) {
    if (drtEstimationResponse == null) {
      return Result.failure(Error.NO_ARRIVAL_FOR_LOCATION);
    }

    if (drtEstimationResponse.user_expected_dropoff_time() == null) {
      LOG.warn(
        "DRT response missing dropoff time from ({},{}) to ({},{})",
        fromCoordinate.latitude(),
        fromCoordinate.longitude(),
        toCoordinate.latitude(),
        toCoordinate.longitude()
      );
      return Result.failure(Error.NO_ARRIVAL_FOR_LOCATION);
    }

    Instant userExpectedPickupTime = Instant.ofEpochSecond(
      drtEstimationResponse.user_expected_pickup_time()
    );
    Instant userExpectedDropoffTime = Instant.ofEpochSecond(
      drtEstimationResponse.user_expected_dropoff_time()
    );

    Duration pickupDelay = Duration.between(desiredPickupTime, userExpectedPickupTime);
    if (pickupDelay.isNegative()) {
      pickupDelay = Duration.ZERO;
    }

    Duration drtTravelDuration;
    if (
      drtEstimationResponse.shotl_duration_seconds() != null &&
      drtEstimationResponse.shotl_duration_seconds() > 0
    ) {
      drtTravelDuration = Duration.ofSeconds(drtEstimationResponse.shotl_duration_seconds());
    } else {
      drtTravelDuration = Duration.between(userExpectedPickupTime, userExpectedDropoffTime);
    }
    if (drtTravelDuration.isNegative() || drtTravelDuration.isZero()) {
      LOG.warn(
        "DRT travel duration is non-positive ({}) from ({},{}) to ({},{})",
        drtTravelDuration,
        fromCoordinate.latitude(),
        fromCoordinate.longitude(),
        toCoordinate.latitude(),
        toCoordinate.longitude()
      );
      return Result.failure(Error.TECHNICAL_ERROR);
    }

    long walkToPickupSeconds = drtEstimationResponse.pickup_walking_seconds() != null
      ? drtEstimationResponse.pickup_walking_seconds()
      : 0L;
    long walkFromDropoffSeconds = drtEstimationResponse.dropoff_walking_seconds() != null
      ? drtEstimationResponse.dropoff_walking_seconds()
      : 0L;

    long waitingSeconds = Math.max(0, pickupDelay.toSeconds() - walkToPickupSeconds);

    LOG.info(
      "[DRT] ACCESS shift | from=({},{}) → ({},{}) | requested={} | expectedPickup={} | expectedDropoff={} | pickupDelay={}s | waitingSeconds={}s | drtDuration={}s | walkToPickup={}s | walkFromDropoff={}s",
      fromCoordinate.latitude(),
      fromCoordinate.longitude(),
      toCoordinate.latitude(),
      toCoordinate.longitude(),
      desiredPickupTime,
      userExpectedPickupTime,
      userExpectedDropoffTime,
      pickupDelay.toSeconds(),
      waitingSeconds,
      drtTravelDuration.toSeconds(),
      walkToPickupSeconds,
      walkFromDropoffSeconds
    );

    return Result.success(
      new DrtShiftResult(
        pickupDelay,
        drtTravelDuration,
        walkToPickupSeconds,
        walkFromDropoffSeconds,
        waitingSeconds,
        drtEstimationResponse
      )
    );
  }

  /**
   * When you start a DRT search, you cannot assume to leave right away but have to take into
   * account both the pickup delay and the actual DRT travel duration to each transit stop.
   */
  protected static Result<DrtShiftResult, Error> arrivalDelay(
    RouteRequest req,
    List<DemandResponsiveTransportationService> services,
    Instant now,
    WgsCoordinate stopCoordinate
  ) {
    if (shouldShift(req, now)) {
      return shiftTime(
        req,
        services,
        now,
        new WgsCoordinate(req.from().getCoordinate()),
        stopCoordinate,
        true
      );
    } else {
      return Result.success(new DrtShiftResult(Duration.ZERO, Duration.ZERO, 0L, 0L, 0L, null));
    }
  }

  record DrtShiftResult(
    Duration pickupDelay,
    Duration drtTravelDuration,
    long walkToPickupSeconds,
    long walkFromDropoffSeconds,
    long waitingSeconds,
    ShotlArrivalEstimateResponse shotlResponse
  ) {}

  enum Error {
    NO_ARRIVAL_FOR_LOCATION,
    TECHNICAL_ERROR,
  }
}
