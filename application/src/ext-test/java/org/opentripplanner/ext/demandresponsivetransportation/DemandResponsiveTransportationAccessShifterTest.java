package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.opentripplanner._support.time.ZoneIds;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.model.GenericLocation;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.DefaultAccessEgress;
import org.opentripplanner.routing.api.request.DemandResponsiveExtData;
import org.opentripplanner.routing.api.request.Passengers;
import org.opentripplanner.routing.api.request.RequestModes;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.StreetMode;
import org.opentripplanner.street.search.state.TestStateBuilder;

/**
 * Tests for DemandResponsiveTransportationAccessShifter.
 *
 * These tests verify that DRT access times are correctly shifted based on the
 * expected pickup time and that the access duration is adjusted to the actual
 * DRT travel duration returned by the DRT service.
 */
class DemandResponsiveTransportationAccessShifterTest {

  private static final Instant NOW = OffsetDateTime.parse("2023-03-23T17:00:00+01:00").toInstant();
  private static final GenericLocation FROM = new GenericLocation(0d, 0d);
  private static final GenericLocation TO = new GenericLocation(1d, 1d);
  private static final WgsCoordinate STOP_COORDINATE = new WgsCoordinate(0.5, 0.5);

  private final DemandResponsiveTransportationService service =
    new TestDemandResponsiveTransportationService();

  static Stream<Arguments> arrivalDelayTestCases() {
    return Stream.of(
      // Leave now - should shift by the full arrival delay (10 minutes)
      Arguments.of(NOW, TestDemandResponsiveTransportationService.DEFAULT_ARRIVAL_DELAY),
      // Future departure - service still returns +10min delay from desired time
      Arguments.of(
        NOW.plus(Duration.ofMinutes(30)),
        TestDemandResponsiveTransportationService.DEFAULT_ARRIVAL_DELAY
      ),
      // Very future departure - still gets shifted
      Arguments.of(
        NOW.plus(Duration.ofHours(2)),
        TestDemandResponsiveTransportationService.DEFAULT_ARRIVAL_DELAY
      )
    );
  }

  @ParameterizedTest
  @MethodSource("arrivalDelayTestCases")
  void testArrivalDelay(Instant searchTime, Duration expectedDelay) {
    var req = createRouteRequest(searchTime);

    var result = DemandResponsiveTransportationAccessShifter.arrivalDelay(
      req,
      List.of(service),
      NOW,
      STOP_COORDINATE
    );

    assertTrue(result.isSuccess(), "arrivalDelay should succeed");
    assertEquals(
      expectedDelay,
      result.successValue().pickupDelay(),
      "Pickup delay should match expected"
    );
    assertEquals(
      Duration.ofMinutes(30),
      result.successValue().drtTravelDuration(),
      "DRT travel duration should be 30 minutes"
    );
  }

  @Test
  void testShiftAccesses() {
    var drivingState = TestStateBuilder.ofDriving().streetEdge().streetEdge().build();
    var access = new DefaultAccessEgress(0, drivingState);

    RouteRequest req = createRouteRequest(NOW);

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(access),
      List.of(service),
      req,
      NOW
    );

    assertEquals(1, shifted.size(), "Should return one shifted access");

    var shiftedAccess = shifted.get(0);
    assertTrue(
      shiftedAccess instanceof DemandResponsiveTransportationAccessAdapter,
      "Shifted access should be wrapped in DemandResponsiveTransportationAccessAdapter"
    );

    // No departure shift: the pickup delay is inside the duration, counted once (F1)
    int requested = NOW.atZone(ZoneIds.BERLIN).toLocalTime().toSecondOfDay();
    assertEquals(
      requested,
      shiftedAccess.earliestDepartureTime(requested),
      "The access leaves at the requested time; the pickup delay is not added again"
    );

    // The duration from the door to the platform:
    // 120s + 480s (10min delay - 2min walk) + 1800s + 60s = 2460s,
    // minus the default transfer slack (120s) Raptor adds back after an access with a ride (F18)
    var adapter = (DemandResponsiveTransportationAccessAdapter) shiftedAccess;
    assertEquals(2460, adapter.doorToPlatformSeconds());
    assertEquals(
      2460 - 120,
      shiftedAccess.durationInSeconds(),
      "Access duration is walk (120s) + waiting (480s) + DRT (1800s) + walk (60s) - transfer slack (120s)"
    );
  }

  @Test
  void testShiftAccessesSendsTheRequestIdAndAreaTimezone() {
    var drivingState = TestStateBuilder.ofDriving().streetEdge().streetEdge().build();
    var access = new DefaultAccessEgress(0, drivingState);
    var recording = new TestDemandResponsiveTransportationService();
    RouteRequest req = createRouteRequest(NOW);
    req.setDemandResponsiveExtData(
      DemandResponsiveExtData.builder()
        .paxAppId("test-app-id")
        .userId("test-user-id")
        .areaId("test-area-id")
        .rideType("SHARED")
        .passengers(new Passengers(1, 0))
        .requestId("quote-9")
        .areaTimezone("Europe/Madrid")
        .build()
    );

    DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(access),
      List.of(recording),
      req,
      NOW
    );

    assertEquals(List.of("quote-9"), recording.requestIds);
    assertEquals(List.of("Europe/Madrid"), recording.areaTimezones);
  }

  @Test
  void testShiftAccessesOnlyForDrtMode() {
    var walkingState = TestStateBuilder.ofWalking().streetEdge().build();
    var access = new DefaultAccessEgress(0, walkingState);

    RouteRequest req = createRouteRequest(NOW);

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(access),
      List.of(service),
      req,
      NOW
    );

    // Walking-only accesses should not be shifted (they don't contain car mode)
    assertEquals(1, shifted.size(), "Should return the access");
    // The original access is returned unchanged (not wrapped)
    assertEquals(access, shifted.get(0), "Walking access should not be wrapped");
  }

  @Test
  void testEgressNotShiftedBeforeRaptor() {
    var drivingState = TestStateBuilder.ofDriving().streetEdge().streetEdge().build();
    var egress = new DefaultAccessEgress(0, drivingState);

    RouteRequest req = createRouteRequest(NOW);

    var result = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      false, // egress
      List.of(egress),
      List.of(service),
      req,
      NOW
    );

    assertEquals(1, result.size(), "Egress should be returned unmodified");
    assertSame(
      egress,
      result.get(0),
      "Egress shifting is deferred to leg decoration; DRT egress reluctance is applied " +
      "during the CAR street search in TransitRouter, not here"
    );
  }

  @Test
  void testEgressNotShiftedEvenWithReluctance() {
    // Even when egressReluctance > 1.0 is set, the shifter should NOT inflate costs.
    // The reluctance is applied at the street routing level (TransitRouter), not here.
    var drivingState = TestStateBuilder.ofDriving().streetEdge().streetEdge().build();
    var egress = new DefaultAccessEgress(0, drivingState);

    RouteRequest req = createRouteRequestWithEgressReluctance(NOW, 3.0);

    var result = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      false, // egress
      List.of(egress),
      List.of(service),
      req,
      NOW
    );

    assertEquals(1, result.size(), "Egress should be returned unmodified");
    assertSame(
      egress,
      result.get(0),
      "Shifter should not inflate egress cost — that's done during street routing"
    );
  }

  @Test
  void testArriveByNotShifted() {
    var req = createRouteRequest(NOW);
    req.setArriveBy(true);

    var result = DemandResponsiveTransportationAccessShifter.arrivalDelay(
      req,
      List.of(service),
      NOW,
      STOP_COORDINATE
    );

    assertTrue(result.isSuccess(), "arrivalDelay should succeed");
    assertEquals(
      Duration.ZERO,
      result.successValue().pickupDelay(),
      "arriveBy requests should not be shifted (return zero delay)"
    );
  }

  private RouteRequest createRouteRequest(Instant searchTime) {
    return createRouteRequestWithEgressReluctance(
      searchTime,
      DemandResponsiveExtData.DEFAULT_EGRESS_RELUCTANCE
    );
  }

  private RouteRequest createRouteRequestWithEgressReluctance(
    Instant searchTime,
    double egressReluctance
  ) {
    var req = new RouteRequest();
    req.setDateTime(searchTime);
    req.setFrom(FROM);
    req.setTo(TO);
    req
      .journey()
      .setModes(
        RequestModes.of().withAccessMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION).build()
      );

    // Set up DRT-specific data
    req.setDemandResponsiveExtData(
      new DemandResponsiveExtData(
        "test-app-id", // paxAppId
        "test-user-id", // userId
        "test-area-id", // areaId
        "SHARED", // rideType
        new Passengers(1, 0),
        null, // passengerFareType
        egressReluctance
      )
    );

    return req;
  }

  /**
   * Verify that the car reluctance replacement logic (used in TransitRouter for DRT egress)
   * correctly modifies the preferences on a cloned RouteRequest.
   * The egressReluctance replaces (not multiplies) the car reluctance.
   */
  @Test
  void testCarReluctanceInflationForEgress() {
    RouteRequest req = createRouteRequestWithEgressReluctance(NOW, 2.5);
    double originalCarReluctance = req.preferences().car().reluctance();
    RouteRequest cloned = req.clone();

    double egressReluctance = cloned.demandResponsiveExtData().egressReluctance();

    cloned.withPreferences(p -> p.withCar(c -> c.withReluctance(egressReluctance)));

    // Original request should be unchanged
    assertEquals(
      originalCarReluctance,
      req.preferences().car().reluctance(),
      "Original request car reluctance should be unmodified"
    );

    // Cloned request should have the egressReluctance as the car reluctance (replacement)
    assertEquals(
      2.5,
      cloned.preferences().car().reluctance(),
      0.001,
      "Cloned request car reluctance should be replaced by egressReluctance"
    );
  }

  @Test
  void testDefaultEgressReluctanceIsOne() {
    var data = new DemandResponsiveExtData("app", "user", "area", "SHARED", new Passengers(1, 0));
    assertEquals(1.0, data.egressReluctance(), "Default egress reluctance should be 1.0");
  }
}
