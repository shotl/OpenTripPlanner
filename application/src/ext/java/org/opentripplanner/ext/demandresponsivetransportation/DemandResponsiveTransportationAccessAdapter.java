package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Duration;
import javax.annotation.Nullable;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.model.TimeAndCost;
import org.opentripplanner.raptor.api.model.RaptorCostConverter;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.DefaultAccessEgress;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.RoutingAccessEgress;
import org.opentripplanner.street.search.state.State;

/**
 * Adapts a DRT access (not an egress) to the estimate of the DRT provider (Shotl), so Raptor
 * sees the real door-to-platform time and cost instead of the car time of the street search.
 * <p>
 * The duration runs from the passenger's door to the platform, counted once: the walk to the
 * pickup, the wait for the vehicle, the ride, the walk from the drop-off to the platform and the
 * request's Shotl → transit margin ({@code accessBufferSeconds}). There is no departure shift:
 * the access leaves at the requested time like any other access, and Raptor is free to move it
 * later to meet a later departure.
 * <p>
 * The access counts as one ride ({@link #numberOfRides()}), as upstream flex does, so Raptor adds
 * the request's transfer slack before the first boarding. That slack is not a rule of the DRT
 * connection: the duration given to Raptor is the door-to-platform duration minus the transfer
 * slack (never below zero), so that Raptor's slack adds back exactly what was taken and a
 * connection holds when {@code drop-off + walk to the platform + margin <= departure}.
 * <p>
 * The generalized cost is computed from the real parts, each with its reluctance:
 * <pre>
 *   cost = (walkToPickup + walkFromDropoff) × walkReluctance
 *        + (waiting + accessBuffer) × 1.0
 *        + drtDuration × carReluctance
 * </pre>
 */
public final class DemandResponsiveTransportationAccessAdapter extends DefaultAccessEgress {

  /** The provider's pickup delay at the requested time; kept for logging. */
  private final Duration pickupDelay;
  private final int drtDurationSeconds;
  private final int walkToPickupSeconds;
  private final int walkFromDropoffSeconds;
  private final int waitingSeconds;
  private final int accessBufferSeconds;
  private final int transferSlackSeconds;
  private final double transferWaitReluctance;
  private final double walkReluctance;
  private final double carReluctance;

  @Nullable
  private final ShotlArrivalEstimateResponse shotlResponse;

  public DemandResponsiveTransportationAccessAdapter(
    RoutingAccessEgress access,
    Duration pickupDelay,
    Duration drtDuration,
    long walkToPickupSeconds,
    long walkFromDropoffSeconds,
    long waitingSeconds,
    int accessBufferSeconds,
    int transferSlackSeconds,
    double transferWaitReluctance,
    double walkReluctance,
    double carReluctance,
    @Nullable ShotlArrivalEstimateResponse shotlResponse
  ) {
    this(
      access.stop(),
      pickupDelay,
      (int) drtDuration.toSeconds(),
      (int) walkToPickupSeconds,
      (int) walkFromDropoffSeconds,
      (int) waitingSeconds,
      accessBufferSeconds,
      transferSlackSeconds,
      transferWaitReluctance,
      walkReluctance,
      carReluctance,
      access.getLastState(),
      shotlResponse
    );
  }

  public DemandResponsiveTransportationAccessAdapter(
    DemandResponsiveTransportationAccessAdapter other,
    TimeAndCost penalty
  ) {
    super(other, penalty);
    this.pickupDelay = other.pickupDelay;
    this.drtDurationSeconds = other.drtDurationSeconds;
    this.walkToPickupSeconds = other.walkToPickupSeconds;
    this.walkFromDropoffSeconds = other.walkFromDropoffSeconds;
    this.waitingSeconds = other.waitingSeconds;
    this.accessBufferSeconds = other.accessBufferSeconds;
    this.transferSlackSeconds = other.transferSlackSeconds;
    this.transferWaitReluctance = other.transferWaitReluctance;
    this.walkReluctance = other.walkReluctance;
    this.carReluctance = other.carReluctance;
    this.shotlResponse = other.shotlResponse;
  }

  private DemandResponsiveTransportationAccessAdapter(
    int stopIndex,
    Duration pickupDelay,
    int drtDurationSeconds,
    int walkToPickupSeconds,
    int walkFromDropoffSeconds,
    int waitingSeconds,
    int accessBufferSeconds,
    int transferSlackSeconds,
    double transferWaitReluctance,
    double walkReluctance,
    double carReluctance,
    State lastState,
    @Nullable ShotlArrivalEstimateResponse shotlResponse
  ) {
    super(
      stopIndex,
      raptorDurationSeconds(
        walkToPickupSeconds +
        waitingSeconds +
        drtDurationSeconds +
        walkFromDropoffSeconds +
        accessBufferSeconds,
        transferSlackSeconds
      ),
      raptorCost(
        computeGeneralizedCost(
          walkToPickupSeconds,
          drtDurationSeconds,
          walkFromDropoffSeconds,
          waitingSeconds,
          accessBufferSeconds,
          walkReluctance,
          carReluctance
        ),
        walkToPickupSeconds +
        waitingSeconds +
        drtDurationSeconds +
        walkFromDropoffSeconds +
        accessBufferSeconds,
        transferSlackSeconds,
        transferWaitReluctance
      ),
      TimeAndCost.ZERO,
      lastState
    );
    this.pickupDelay = pickupDelay;
    this.drtDurationSeconds = drtDurationSeconds;
    this.walkToPickupSeconds = walkToPickupSeconds;
    this.walkFromDropoffSeconds = walkFromDropoffSeconds;
    this.waitingSeconds = waitingSeconds;
    this.accessBufferSeconds = accessBufferSeconds;
    this.transferSlackSeconds = transferSlackSeconds;
    this.transferWaitReluctance = transferWaitReluctance;
    this.walkReluctance = walkReluctance;
    this.carReluctance = carReluctance;
    this.shotlResponse = shotlResponse;
  }

  /**
   * Creates a copy of this adapter for a sibling stop that shares the same parent station
   * as the original DRT stop. The DRT leg is identical (same estimate, same route to the DRT
   * stop), but additional walk time is added for the transfer from the DRT stop to the sibling
   * stop.
   * <p>
   * This avoids extra DRT API calls: the DRT estimate is computed once for the car-accessible
   * stop, then reused for all sibling stops with only the walk time difference.
   */
  public DemandResponsiveTransportationAccessAdapter forSiblingStop(
    int siblingStopIndex,
    int additionalWalkSeconds
  ) {
    return new DemandResponsiveTransportationAccessAdapter(
      siblingStopIndex,
      this.pickupDelay,
      this.drtDurationSeconds,
      this.walkToPickupSeconds,
      this.walkFromDropoffSeconds + additionalWalkSeconds,
      this.waitingSeconds,
      this.accessBufferSeconds,
      this.transferSlackSeconds,
      this.transferWaitReluctance,
      this.walkReluctance,
      this.carReluctance,
      this.getLastState(),
      this.shotlResponse
    );
  }

  /**
   * The duration Raptor gets: the door-to-platform duration minus the transfer slack Raptor adds
   * after an access with a ride, never below zero.
   */
  static int raptorDurationSeconds(int doorToPlatformSeconds, int transferSlackSeconds) {
    return Math.max(0, doorToPlatformSeconds - Math.max(0, transferSlackSeconds));
  }

  /**
   * The cost Raptor gets. Raptor costs the time from the access arrival to the boarding as wait
   * ({@code waitReluctance} per second), and that time now includes the seconds taken off the
   * duration, which the real cost already holds (walk, wait, ride, margin). They are taken off
   * the cost too, so the path's cost is the real one (never below zero).
   */
  static int raptorCost(
    int realCost,
    int doorToPlatformSeconds,
    int transferSlackSeconds,
    double transferWaitReluctance
  ) {
    int removed =
      doorToPlatformSeconds - raptorDurationSeconds(doorToPlatformSeconds, transferSlackSeconds);
    return Math.max(
      0,
      realCost - RaptorCostConverter.toRaptorCost(removed * transferWaitReluctance)
    );
  }

  @Override
  public int numberOfRides() {
    // We only support one leg at the moment
    return 1;
  }

  @Override
  public RoutingAccessEgress withPenalty(TimeAndCost penalty) {
    return new DemandResponsiveTransportationAccessAdapter(this, penalty);
  }

  /**
   * Returns the original Shotl API response stored during the access shifting phase,
   * or {@code null} if no response was stored (e.g., for the no-shift case).
   */
  @Nullable
  public ShotlArrivalEstimateResponse getShotlResponse() {
    return shotlResponse;
  }

  /** The provider's pickup delay at the requested time (logging only; no departure shift). */
  public Duration pickupDelay() {
    return pickupDelay;
  }

  /** Walk to the pickup + wait + ride + walk to the platform + margin, counted once. */
  public int doorToPlatformSeconds() {
    return (
      walkToPickupSeconds +
      waitingSeconds +
      drtDurationSeconds +
      walkFromDropoffSeconds +
      accessBufferSeconds
    );
  }

  public double getWalkReluctance() {
    return walkReluctance;
  }

  public double getCarReluctance() {
    return carReluctance;
  }

  @Override
  public String toString() {
    return asString(true, false, null);
  }

  /**
   * Compute the generalized cost (in Raptor centi-seconds) for a DRT access/egress path,
   * applying walk reluctance to walking portions, car reluctance to the DRT ride portion,
   * and a wait reluctance (1.0, same as transit wait) to the waiting time at the pickup point.
   */
  private static int computeGeneralizedCost(
    int walkToPickupSeconds,
    int drtDurationSeconds,
    int walkFromDropoffSeconds,
    int waitingSeconds,
    int accessBufferSeconds,
    double walkReluctance,
    double carReluctance
  ) {
    double walkCost = (walkToPickupSeconds + walkFromDropoffSeconds) * walkReluctance;
    double waitCost = (waitingSeconds + accessBufferSeconds) * 1.0; // waitReluctance = 1.0, same as transit wait
    double drtCost = drtDurationSeconds * carReluctance;
    return RaptorCostConverter.toRaptorCost(walkCost + waitCost + drtCost);
  }
}
