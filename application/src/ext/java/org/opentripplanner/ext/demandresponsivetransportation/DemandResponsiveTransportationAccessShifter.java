package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import javax.annotation.Nullable;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.RoutingAccessEgress;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.transit.model.framework.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Replaces the car duration and cost of each DRT access with the provider's estimate, before
 * Raptor, so Raptor chooses among the stations the provider can serve. Leave-at asks each station
 * by pickup at the requested time. Arrive-by asks each station by its latest drop-off, the
 * requested arrival time (a safe upper bound: every train Raptor can choose departs before it),
 * and drops a station whose answer drops off later than that. The access keeps no departure
 * shift: its duration already runs from the door (walk, wait, ride, walk, margin; see
 * {@link DemandResponsiveTransportationAccessAdapter}). The decoration after Raptor times each
 * chosen access to its own train ({@link DecorateWithDRT}).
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

    if (!shouldShift(request)) {
      return results;
    }

    // Asked from the origin to the transit stop itself, so the provider's walking seconds cover
    // the whole walk (the final legs).
    var fromCoordinate = new WgsCoordinate(request.from().getCoordinate());
    // Leave-at: by pickup at the requested time. Arrive-by: by drop-off at the requested time.
    Instant desiredPickupTime = request.arriveBy() ? null : request.dateTime();
    Instant latestDropoffTime = request.arriveBy() ? request.dateTime() : null;

    // Phase 1: Identify car accesses and collect unique (from, to, time) keys
    record ShiftKey(
      WgsCoordinate from,
      WgsCoordinate to,
      @Nullable Instant pickupTime,
      @Nullable Instant dropoffTime
    ) {}
    record AccessEntry(RoutingAccessEgress ae, ShiftKey key) {}
    var carAccesses = new ArrayList<AccessEntry>();
    var shifted = new ArrayList<RoutingAccessEgress>();
    var uniqueKeys = new LinkedHashMap<ShiftKey, ShiftKey>();

    for (var ae : results) {
      if (!ae.getLastState().containsModeCar()) {
        shifted.add(ae);
        continue;
      }
      var stopCoord = stopCoordinate(ae);
      var key = new ShiftKey(fromCoordinate, stopCoord, desiredPickupTime, latestDropoffTime);
      carAccesses.add(new AccessEntry(ae, key));
      uniqueKeys.putIfAbsent(key, key);
    }

    if (carAccesses.isEmpty()) {
      return results;
    }

    LOG.info(
      "[DRT] ACCESS shifting | {} | totalCarAccesses={} | uniqueEstimates={}",
      request.arriveBy() ? "by latest drop-off " + latestDropoffTime : "by pickup",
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
        .map(key -> new DrtEstimateItem(key.from(), key.to(), key.pickupTime(), key.dropoffTime()))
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
        var result = shiftFrom(key.pickupTime(), key.dropoffTime(), response, key.from(), key.to());
        if (result.isFailure() && result.failureValue() != Error.DROPOFF_LATER_THAN_ASKED) {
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
            preferences.transfer().waitReluctance(),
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

  private static boolean shouldShift(RouteRequest req) {
    return (
      req.journey().modes().accessMode == StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION ||
      req.journey().modes().egressMode == StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION
    );
  }

  /**
   * The time shift an estimate gives a DRT access leg; a failure when there is none, or when it
   * drops off later than the latest drop-off asked (arrive-by). Asked by its latest drop-off, the
   * access has no wait: the passenger leaves in time for the pickup.
   */
  private static Result<DrtShiftResult, Error> shiftFrom(
    @Nullable Instant desiredPickupTime,
    @Nullable Instant latestDropoffTime,
    ShotlArrivalEstimateResponse drtEstimationResponse,
    WgsCoordinate fromCoordinate,
    WgsCoordinate toCoordinate
  ) {
    if (drtEstimationResponse == null) {
      return Result.failure(Error.NO_ARRIVAL_FOR_LOCATION);
    }

    if (
      drtEstimationResponse.user_expected_dropoff_time() == null ||
      drtEstimationResponse.user_expected_pickup_time() == null
    ) {
      LOG.warn(
        "DRT response missing pickup or dropoff time from ({},{}) to ({},{})",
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

    if (latestDropoffTime != null && userExpectedDropoffTime.isAfter(latestDropoffTime)) {
      LOG.info(
        "[DRT] ACCESS dropped | from=({},{}) → ({},{}) | latestDropoff={} | expectedDropoff={} | dropoff later than asked",
        fromCoordinate.latitude(),
        fromCoordinate.longitude(),
        toCoordinate.latitude(),
        toCoordinate.longitude(),
        latestDropoffTime,
        userExpectedDropoffTime
      );
      return Result.failure(Error.DROPOFF_LATER_THAN_ASKED);
    }

    Duration pickupDelay = desiredPickupTime == null
      ? Duration.ZERO
      : Duration.between(desiredPickupTime, userExpectedPickupTime);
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

    long waitingSeconds = desiredPickupTime == null
      ? 0L
      : Math.max(0, pickupDelay.toSeconds() - walkToPickupSeconds);

    LOG.info(
      "[DRT] ACCESS shift | from=({},{}) → ({},{}) | requestedPickup={} | latestDropoff={} | expectedPickup={} | expectedDropoff={} | pickupDelay={}s | waitingSeconds={}s | drtDuration={}s | walkToPickup={}s | walkFromDropoff={}s",
      fromCoordinate.latitude(),
      fromCoordinate.longitude(),
      toCoordinate.latitude(),
      toCoordinate.longitude(),
      desiredPickupTime,
      latestDropoffTime,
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
    DROPOFF_LATER_THAN_ASKED,
    TECHNICAL_ERROR,
  }
}
