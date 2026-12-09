package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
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
    var access = new DefaultAccessEgress(
      0,
      TestStateBuilder.ofDriving().streetEdge().streetEdge().build()
    );

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(access),
      List.of(service),
      req,
      NOW
    );

    assertEquals(1, shifted.size(), "the access is estimated");
    var adapter = (DemandResponsiveTransportationAccessAdapter) shifted.get(0);
    assertEquals(expectedDelay, adapter.pickupDelay(), "Pickup delay should match expected");
    // walk 120 s + wait (10 min delay - 2 min walk) + ride 30 min + walk 60 s
    assertEquals(120 + 480 + 1800 + 60, adapter.doorToPlatformSeconds());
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

  /** A car access to the stop at (n, n): {@code TestStateBuilder} puts each street edge there. */
  private static DefaultAccessEgress carAccessToStop(int stopIndex, int streetEdges) {
    var builder = TestStateBuilder.ofDriving();
    for (int k = 0; k < streetEdges; k++) {
      builder = builder.streetEdge();
    }
    return new DefaultAccessEgress(stopIndex, builder.build());
  }

  private static RouteRequest drtRequest(Instant dateTime, boolean arriveBy, int accessBuffer) {
    var req = new RouteRequest();
    req.setDateTime(dateTime);
    req.setArriveBy(arriveBy);
    req.setFrom(FROM);
    req.setTo(TO);
    req
      .journey()
      .setModes(
        RequestModes.of().withAccessMode(StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION).build()
      );
    req.setDemandResponsiveExtData(
      DemandResponsiveExtData.builder()
        .paxAppId("app")
        .userId("user-1")
        .areaId("area-1")
        .rideType("SHARED")
        .passengers(new Passengers(1, 0))
        .accessBufferSeconds(accessBuffer)
        .build()
    );
    return req;
  }

  private static long epoch(String isoTime) {
    return OffsetDateTime.parse(isoTime).toEpochSecond();
  }

  /**
   * Arrive by 08:09 (bug 1 of the 2026-12-07 verification): every first-mile station is estimated
   * before the search too, asked by its latest drop-off (the requested arrival time), so RAPTOR
   * chooses among the stations the provider can serve. The station it answers late (the one
   * fastest by car) and the one it refuses are dropped; the station it serves gets walk + ride +
   * walk + margin as its duration, with no wait.
   */
  @Test
  void arriveByEstimatesEveryStationByItsLatestDropoffAndDropsTheLateAndRefusedOnes() {
    var arriveBy = OffsetDateTime.parse("2026-12-09T08:09:00+01:00").toInstant();
    int margin = 120;
    var fastestByCar = carAccessToStop(0, 2); // stop at (3, 3)
    var refused = carAccessToStop(1, 3); // stop at (4, 4)
    var served = carAccessToStop(2, 4); // stop at (5, 5)
    var service = new DecorateWithDRTTest.FakeService(item -> {
      if (item.to().latitude() == 3) {
        // drop off by 08:09 answered with a ride an hour late
        return DecorateWithDRTTest.estimate(
          epoch("2026-12-09T08:51:00+01:00"),
          epoch("2026-12-09T09:05:18+01:00"),
          60,
          60
        );
      }
      if (item.to().latitude() == 4) {
        return null;
      }
      return DecorateWithDRTTest.estimate(
        epoch("2026-12-09T07:30:55+01:00"),
        epoch("2026-12-09T07:38:00+01:00"),
        55,
        90
      );
    });

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(fastestByCar, refused, served),
      List.of(service),
      drtRequest(arriveBy, true, margin),
      NOW
    );

    assertEquals(1, service.batches, "one batch before the search");
    assertEquals(3, service.asked.size(), "every station is estimated");
    for (var item : service.asked) {
      assertNull(item.pickupTime(), "arrive-by asks by drop-off, not by pickup");
      assertEquals(arriveBy, item.dropoffTime(), "the latest drop-off is the requested arrival");
    }
    assertEquals(1, shifted.size(), "only the station the provider serves in time stays");
    var adapter = (DemandResponsiveTransportationAccessAdapter) shifted.get(0);
    assertEquals(2, adapter.stop());
    // walk 55 s + ride 07:30:55-07:38:00 (425 s) + walk 90 s + margin 120 s, no wait
    assertEquals(55 + 425 + 90 + margin, adapter.doorToPlatformSeconds());
    assertEquals(Duration.ZERO, adapter.pickupDelay());
    assertNotNull(adapter.getShotlResponse(), "the decoration reuses the estimate");
  }

  /**
   * Arrive-by edges: a drop-off exactly at the requested arrival is kept, and an answer without a
   * pickup time drops its station instead of failing the search.
   */
  @Test
  void arriveByKeepsADropoffAtTheRequestedTimeAndDropsAnAnswerWithoutPickup() {
    var arriveBy = OffsetDateTime.parse("2026-12-09T08:09:00+01:00").toInstant();
    var service = new DecorateWithDRTTest.FakeService(item -> {
      if (item.to().latitude() == 3) {
        return DecorateWithDRTTest.estimate(
          epoch("2026-12-09T07:55:00+01:00"),
          arriveBy.getEpochSecond(),
          0,
          0
        );
      }
      return new ShotlArrivalEstimateResponse(
        "ride-no-pickup",
        "user-1",
        "SHARED",
        "DRAFT",
        "123456",
        null,
        null,
        null,
        null,
        null,
        null,
        null, // no pickup time
        epoch("2026-12-09T08:00:00+01:00"),
        null,
        new ShotlArrivalEstimateResponse.ShotlPassengers(1, 0),
        "vehicle-1",
        null,
        0L,
        0L
      );
    });

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(carAccessToStop(0, 2), carAccessToStop(1, 3)),
      List.of(service),
      drtRequest(arriveBy, true, 0),
      NOW
    );

    assertEquals(1, shifted.size(), "the on-time station stays, the answer without pickup goes");
    assertEquals(0, ((DemandResponsiveTransportationAccessAdapter) shifted.get(0)).stop());
  }

  /** Leave-at is unchanged: asked by pickup at the requested time, no drop-off bound. */
  @Test
  void leaveAtAsksByPickupAtTheRequestedTimeAndKeepsALaterDropoff() {
    var leaveAt = OffsetDateTime.parse("2026-12-09T07:30:00+01:00").toInstant();
    var service = new DecorateWithDRTTest.FakeService(item ->
      DecorateWithDRTTest.estimate(
        epoch("2026-12-09T08:51:00+01:00"),
        epoch("2026-12-09T09:05:00+01:00"),
        0,
        60
      )
    );

    var shifted = DemandResponsiveTransportationAccessShifter.shiftAccesses(
      true,
      List.of(carAccessToStop(0, 2)),
      List.of(service),
      drtRequest(leaveAt, false, 0),
      NOW
    );

    assertEquals(1, service.asked.size());
    assertEquals(leaveAt, service.asked.get(0).pickupTime());
    assertNull(service.asked.get(0).dropoffTime());
    assertEquals(1, shifted.size());
    var adapter = (DemandResponsiveTransportationAccessAdapter) shifted.get(0);
    // wait 07:30-08:51 (4860 s) + ride 840 s + walk 60 s
    assertEquals(4860 + 840 + 60, adapter.doorToPlatformSeconds());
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
