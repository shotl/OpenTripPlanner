package org.opentripplanner.apis.support.mapping;

import java.time.Duration;
import java.util.Map;
import javax.annotation.Nullable;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.routing.api.request.preference.AccessEgressPreferences;
import org.opentripplanner.utils.time.DurationUtils;

/**
 * Maps the per-request DRT reach limits ({@code drt.accessEgress}) onto the request's access and
 * egress preferences (spec intermodal-fixes §4.10). A limit left out keeps what the server's
 * configuration or OTP's default says.
 * <p>
 * OTP's own rule for per-request access/egress limits applies, as for Transmodel's
 * {@code maxAccessEgressDurationForMode}: a request can lower the server's limit for the mode
 * ({@code routingDefaults.accessEgress.maxDuration(ForMode)} and
 * {@code maxStopCount(ForMode)} in router-config, else OTP's default) but never raise it. A value
 * above it, a negative duration or a stop count below 1 is rejected with an
 * {@link IllegalArgumentException}, which the API answers as an error.
 */
public final class DrtAccessEgressMapper {

  private DrtAccessEgressMapper() {}

  /**
   * @param configured the server's access/egress preferences, before this request changed them
   * @param maxWalkDuration the longest walk to or from a stop: the {@code WALK} limit
   * @param maxDrtDuration the longest DRT drive to or from a stop: the
   *                       {@code DEMAND_RESPONSIVE_TRANSPORTATION} limit
   * @param maxDrtStopCount the most stops a DRT access or egress reaches
   * @throws IllegalArgumentException when a value is negative (a stop count below 1) or above the
   *                                  server's limit for the mode
   */
  public static void map(
    RouteRequest request,
    AccessEgressPreferences configured,
    @Nullable Duration maxWalkDuration,
    @Nullable Duration maxDrtDuration,
    @Nullable Integer maxDrtStopCount
  ) {
    if (maxWalkDuration == null && maxDrtDuration == null && maxDrtStopCount == null) {
      return;
    }
    assertDuration("maxWalkDuration", maxWalkDuration, configured, StreetMode.WALK);
    assertDuration(
      "maxDrtDuration",
      maxDrtDuration,
      configured,
      StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION
    );
    assertStopCount(maxDrtStopCount, configured);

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
  public static void map(
    RouteRequest request,
    AccessEgressPreferences configured,
    @Nullable Map<String, Object> accessEgress
  ) {
    if (accessEgress == null) {
      return;
    }
    map(
      request,
      configured,
      (Duration) accessEgress.get("maxWalkDuration"),
      (Duration) accessEgress.get("maxDrtDuration"),
      (Integer) accessEgress.get("maxDrtStopCount")
    );
  }

  private static void assertDuration(
    String field,
    @Nullable Duration value,
    AccessEgressPreferences configured,
    StreetMode mode
  ) {
    if (value == null) {
      return;
    }
    if (value.isNegative()) {
      throw new IllegalArgumentException(
        "Invalid drt.accessEgress.%s: %s is negative.".formatted(
            field,
            DurationUtils.durationToStr(value)
          )
      );
    }
    var limit = configured.maxDuration().valueOf(mode);
    if (value.compareTo(limit) > 0) {
      throw new IllegalArgumentException(
        "Invalid drt.accessEgress.%s: %s is above the server's limit %s for mode %s.".formatted(
            field,
            DurationUtils.durationToStr(value),
            DurationUtils.durationToStr(limit),
            mode
          )
      );
    }
  }

  private static void assertStopCount(@Nullable Integer value, AccessEgressPreferences configured) {
    if (value == null) {
      return;
    }
    if (value < 1) {
      throw new IllegalArgumentException(
        "Invalid drt.accessEgress.maxDrtStopCount: %d is below 1.".formatted(value)
      );
    }
    int limit = configured
      .maxStopCountLimit()
      .limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION);
    if (value > limit) {
      throw new IllegalArgumentException(
        "Invalid drt.accessEgress.maxDrtStopCount: %d is above the server's limit %d.".formatted(
            value,
            limit
          )
      );
    }
  }
}
