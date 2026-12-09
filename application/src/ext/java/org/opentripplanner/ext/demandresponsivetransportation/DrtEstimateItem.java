package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Instant;
import javax.annotation.Nullable;
import org.opentripplanner.framework.geometry.WgsCoordinate;

/**
 * One DRT leg of a batch: its pickup and dropoff places and either the desired pickup time or
 * the latest desired dropoff time (an access timed to its train). Everything else (area,
 * passenger, fares) is shared by the whole batch.
 */
public record DrtEstimateItem(
  WgsCoordinate from,
  WgsCoordinate to,
  @Nullable Instant pickupTime,
  @Nullable Instant dropoffTime
) {
  /** An item asked by its desired pickup time. */
  public DrtEstimateItem(WgsCoordinate from, WgsCoordinate to, Instant pickupTime) {
    this(from, to, pickupTime, null);
  }

  /** An item asked by its latest desired dropoff time. */
  public static DrtEstimateItem byDropoff(WgsCoordinate from, WgsCoordinate to, Instant dropoff) {
    return new DrtEstimateItem(from, to, null, dropoff);
  }

  /** Whether the item is asked by its dropoff time. */
  public boolean byDropoffTime() {
    return dropoffTime != null;
  }
}
