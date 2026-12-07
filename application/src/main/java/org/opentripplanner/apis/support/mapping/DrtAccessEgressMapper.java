package org.opentripplanner.apis.support.mapping;

import java.time.Duration;
import java.util.Map;
import javax.annotation.Nullable;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;

/**
 * Maps the per-request DRT reach limits ({@code drt.accessEgress}) onto the request's access and
 * egress preferences (spec intermodal-fixes §4.10). A limit left out keeps what the server's
 * configuration or OTP's default says.
 */
public final class DrtAccessEgressMapper {

  private DrtAccessEgressMapper() {}

  /**
   * @param maxWalkDuration the longest walk to or from a stop: the {@code WALK} limit
   * @param maxDrtDuration the longest DRT drive to or from a stop: the
   *                       {@code DEMAND_RESPONSIVE_TRANSPORTATION} limit
   * @param maxDrtStopCount the most stops a DRT access or egress reaches
   */
  public static void map(
    RouteRequest request,
    @Nullable Duration maxWalkDuration,
    @Nullable Duration maxDrtDuration,
    @Nullable Integer maxDrtStopCount
  ) {
    if (maxWalkDuration == null && maxDrtDuration == null && maxDrtStopCount == null) {
      return;
    }
    request.withPreferences(preferences ->
      preferences.withStreet(street ->
        street.withAccessEgress(accessEgress -> {
          if (maxWalkDuration != null) {
            accessEgress.withMaxDuration(b -> b.with(StreetMode.WALK, maxWalkDuration));
          }
          if (maxDrtDuration != null) {
            accessEgress.withMaxDuration(b ->
              b.with(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION, maxDrtDuration)
            );
          }
          if (maxDrtStopCount != null) {
            accessEgress.withMaxStopCount(b ->
              b.with(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION, maxDrtStopCount)
            );
          }
        })
      )
    );
  }

  /** The same, from the raw {@code accessEgress} argument map of an API without typed inputs. */
  public static void map(RouteRequest request, @Nullable Map<String, Object> accessEgress) {
    if (accessEgress == null) {
      return;
    }
    map(
      request,
      (Duration) accessEgress.get("maxWalkDuration"),
      (Duration) accessEgress.get("maxDrtDuration"),
      (Integer) accessEgress.get("maxDrtStopCount")
    );
  }
}
