package org.opentripplanner.apis.gtfs.mapping.routerequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.RouteRequestMapperTest.createArgsCopy;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.RouteRequestMapperTest.executionContext;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.routing.api.request.framework.CostLinearFunction;
import org.opentripplanner.routing.api.request.preference.AccessEgressPreferences;
import org.opentripplanner.routing.api.request.preference.ItineraryFilterPreferences;

/**
 * The optional inputs of spec intermodal-fixes §5.1: the itinerary filter inputs and the DRT reach
 * limits. Each one absent keeps the server's configuration.
 */
class RouteRequestMapperIntermodalInputsTest {

  private static RouteRequest map(Map<String, Object> itineraryFilter, Map<String, Object> drt) {
    var args = createArgsCopy(RouteRequestMapperTest.ARGS);
    if (itineraryFilter != null) {
      args.put("itineraryFilter", itineraryFilter);
    }
    if (drt != null) {
      args.put("drt", drt);
    }
    var env = executionContext(args, Locale.ENGLISH, RouteRequestMapperTest.CONTEXT);
    return RouteRequestMapper.toRouteRequest(env, RouteRequestMapperTest.CONTEXT);
  }

  private static ItineraryFilterPreferences filters(Map<String, Object> itineraryFilter) {
    return map(itineraryFilter, null).preferences().itineraryFilter();
  }

  private static AccessEgressPreferences accessEgress(Map<String, Object> accessEgress) {
    var drt = new HashMap<String, Object>();
    drt.put("areaId", "area-1");
    drt.put("passengers", Map.of("regular", 1, "wheelchair", 0));
    drt.put("accessEgress", accessEgress);
    return map(null, drt).preferences().street().accessEgress();
  }

  private static final ItineraryFilterPreferences DEFAULT_FILTERS = filters(Map.of());
  private static final AccessEgressPreferences DEFAULT_ACCESS_EGRESS = map(null, null)
    .preferences()
    .street()
    .accessEgress();

  @Test
  void minTransitDurationIsSetAndZeroTurnsTheFilterOff() {
    assertEquals(
      Duration.ofMinutes(2),
      filters(Map.of("minTransitDuration", Duration.ofMinutes(2))).minTransitDuration()
    );
    assertNull(filters(Map.of("minTransitDuration", Duration.ZERO)).minTransitDuration());
  }

  @Test
  void transitCostLimitMapsOntoTheTransitGeneralizedCostLimit() {
    var limit = filters(
      Map.of(
        "transitCostLimit",
        Map.of("constant", Duration.ofMinutes(15), "factor", 1.5, "intervalRelaxFactor", 0.4)
      )
    ).transitGeneralizedCostLimit();

    assertEquals(CostLinearFunction.of(Duration.ofMinutes(15), 1.5), limit.costLimitFunction());
    assertEquals(0.4, limit.intervalRelaxFactor());
  }

  @Test
  void transitCostLimitWithoutARelaxFactorKeepsTheConfiguredOne() {
    var limit = filters(
      Map.of("transitCostLimit", Map.of("constant", Duration.ofMinutes(10), "factor", 2.0))
    ).transitGeneralizedCostLimit();

    assertEquals(CostLinearFunction.of(Duration.ofMinutes(10), 2.0), limit.costLimitFunction());
    assertEquals(
      DEFAULT_FILTERS.transitGeneralizedCostLimit().intervalRelaxFactor(),
      limit.intervalRelaxFactor()
    );
  }

  @Test
  void transitVsDirectCostLimitTurnsTheTransitVsStreetFilterOn() {
    var limit = filters(
      Map.of("transitVsDirectCostLimit", Map.of("constant", Duration.ofMinutes(1), "factor", 1.3))
    ).removeTransitWithHigherCostThanBestOnStreetOnly();

    assertEquals(CostLinearFunction.of(Duration.ofMinutes(1), 1.3), limit);
  }

  @Test
  void absentFilterInputsKeepTheConfiguration() {
    var filters = filters(Map.of());

    assertEquals(DEFAULT_FILTERS.minTransitDuration(), filters.minTransitDuration());
    assertEquals(
      DEFAULT_FILTERS.transitGeneralizedCostLimit(),
      filters.transitGeneralizedCostLimit()
    );
    assertNull(filters.removeTransitWithHigherCostThanBestOnStreetOnly());
  }

  @Test
  void theDrtReachLimitsMapOntoTheAccessEgressPreferences() {
    var accessEgress = accessEgress(
      Map.of(
        "maxWalkDuration",
        Duration.ofMinutes(5),
        "maxDrtDuration",
        Duration.ofMinutes(10),
        "maxDrtStopCount",
        50
      )
    );

    assertEquals(Duration.ofMinutes(5), accessEgress.maxDuration().valueOf(StreetMode.WALK));
    assertEquals(
      Duration.ofMinutes(10),
      accessEgress.maxDuration().valueOf(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION)
    );
    assertEquals(
      50,
      accessEgress.maxStopCountLimit().limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION)
    );
  }

  @Test
  void aDrtReachLimitLeftOutKeepsTheConfiguredOne() {
    var accessEgress = accessEgress(Map.of("maxDrtDuration", Duration.ofMinutes(10)));

    assertEquals(
      DEFAULT_ACCESS_EGRESS.maxDuration().valueOf(StreetMode.WALK),
      accessEgress.maxDuration().valueOf(StreetMode.WALK)
    );
    assertEquals(
      DEFAULT_ACCESS_EGRESS.maxStopCountLimit()
        .limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION),
      accessEgress.maxStopCountLimit().limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION)
    );
    assertEquals(DEFAULT_ACCESS_EGRESS, accessEgress(Map.of()));
  }

  /** OTP's rule: a request can lower the server's limit for the mode, never raise it. */
  @Test
  void aDrtReachLimitAtTheServersLimitIsAccepted() {
    var walk = DEFAULT_ACCESS_EGRESS.maxDuration().valueOf(StreetMode.WALK);
    var drt = DEFAULT_ACCESS_EGRESS.maxDuration()
      .valueOf(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION);
    int stops = DEFAULT_ACCESS_EGRESS.maxStopCountLimit()
      .limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION);

    var accessEgress = accessEgress(
      Map.of("maxWalkDuration", walk, "maxDrtDuration", drt, "maxDrtStopCount", stops)
    );

    assertEquals(walk, accessEgress.maxDuration().valueOf(StreetMode.WALK));
    assertEquals(
      stops,
      accessEgress.maxStopCountLimit().limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION)
    );
  }

  @Test
  void aDrtReachLimitAboveTheServersLimitIsRejected() {
    var walk = DEFAULT_ACCESS_EGRESS.maxDuration().valueOf(StreetMode.WALK);
    var drt = DEFAULT_ACCESS_EGRESS.maxDuration()
      .valueOf(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION);
    int stops = DEFAULT_ACCESS_EGRESS.maxStopCountLimit()
      .limitForMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION);

    assertThrows(IllegalArgumentException.class, () ->
      accessEgress(Map.of("maxWalkDuration", walk.plusSeconds(1)))
    );
    assertThrows(IllegalArgumentException.class, () ->
      accessEgress(Map.of("maxDrtDuration", drt.plusMinutes(1)))
    );
    assertThrows(IllegalArgumentException.class, () ->
      accessEgress(Map.of("maxDrtStopCount", stops + 1))
    );
  }

  @Test
  void aNegativeDurationOrAStopCountBelowOneIsRejected() {
    assertThrows(IllegalArgumentException.class, () ->
      accessEgress(Map.of("maxWalkDuration", Duration.ofMinutes(-1)))
    );
    assertThrows(IllegalArgumentException.class, () ->
      accessEgress(Map.of("maxDrtDuration", Duration.ofSeconds(-1)))
    );
    assertThrows(IllegalArgumentException.class, () -> accessEgress(Map.of("maxDrtStopCount", 0)));
    assertThrows(IllegalArgumentException.class, () -> accessEgress(Map.of("maxDrtStopCount", -5)));
    assertEquals(
      Duration.ZERO,
      accessEgress(Map.of("maxWalkDuration", Duration.ZERO)).maxDuration().valueOf(StreetMode.WALK),
      "zero is a valid duration"
    );
  }
}
