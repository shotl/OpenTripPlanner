package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Instant;
import org.opentripplanner.framework.geometry.WgsCoordinate;

/**
 * A cache key for DRT estimate requests.
 * <p>
 * Coordinates are expected to be rounded (to ~10m) before creating this record
 * to increase cache hit rate. A pickup time is rounded to 5-minute intervals; a dropoff time
 * (an access timed to its train) is kept to the second, so each departure gets its own ride.
 */
public record DrtEstimateRequest(
  String userId,
  String areaId,
  String rideType,
  WgsCoordinate startPosition,
  WgsCoordinate endPosition,
  int regularPassengers,
  int wheelchairPassengers,
  long pickupTimeRounded,
  boolean byDropoff
) {
  /**
   * Creates a cache key with coordinates rounded to ~10m and pickup time rounded to 5 minutes.
   */
  public static DrtEstimateRequest create(
    String userId,
    String areaId,
    String rideType,
    WgsCoordinate from,
    WgsCoordinate to,
    int regularPassengers,
    int wheelchairPassengers,
    Instant desiredPickupTime
  ) {
    // Round pickup time to 5-minute intervals to increase cache hits
    long pickupTimeSeconds = desiredPickupTime != null ? desiredPickupTime.getEpochSecond() : 0;
    long roundedPickupTime = (pickupTimeSeconds / 300) * 300; // 300 seconds = 5 minutes

    return new DrtEstimateRequest(
      userId,
      areaId,
      rideType,
      from.roundToApproximate10m(),
      to.roundToApproximate10m(),
      regularPassengers,
      wheelchairPassengers,
      roundedPickupTime,
      false
    );
  }

  /** The cache key of a batch item: by its pickup time, or by its exact dropoff time. */
  public static DrtEstimateRequest create(
    String userId,
    String areaId,
    String rideType,
    DrtEstimateItem item,
    int regularPassengers,
    int wheelchairPassengers
  ) {
    if (!item.byDropoffTime()) {
      return create(
        userId,
        areaId,
        rideType,
        item.from(),
        item.to(),
        regularPassengers,
        wheelchairPassengers,
        item.pickupTime()
      );
    }
    return new DrtEstimateRequest(
      userId,
      areaId,
      rideType,
      item.from().roundToApproximate10m(),
      item.to().roundToApproximate10m(),
      regularPassengers,
      wheelchairPassengers,
      item.dropoffTime().getEpochSecond(),
      true
    );
  }
}
