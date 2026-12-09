package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.opentripplanner.model.plan.PlanTestConstants.A;
import static org.opentripplanner.model.plan.PlanTestConstants.B;
import static org.opentripplanner.model.plan.PlanTestConstants.C;
import static org.opentripplanner.model.plan.PlanTestConstants.D;
import static org.opentripplanner.model.plan.PlanTestConstants.F;
import static org.opentripplanner.model.plan.PlanTestConstants.T11_00;
import static org.opentripplanner.model.plan.PlanTestConstants.T11_02;
import static org.opentripplanner.model.plan.PlanTestConstants.T11_10;
import static org.opentripplanner.model.plan.PlanTestConstants.T11_20;
import static org.opentripplanner.model.plan.TestItineraryBuilder.newItinerary;
import static org.opentripplanner.model.plan.TestItineraryBuilder.newTime;
import static org.opentripplanner.utils.time.TimeUtils.time;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.opentripplanner.ext.demandresponsivetransportation.model.DRTLeg;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.model.plan.Itinerary;
import org.opentripplanner.model.plan.Leg;
import org.opentripplanner.model.plan.StreetLeg;
import org.opentripplanner.routing.api.request.DemandResponsiveExtData;
import org.opentripplanner.routing.api.request.PassengerFareType;
import org.opentripplanner.routing.api.request.Passengers;
import org.opentripplanner.routing.api.request.RouteRequest;

/** The decoration of RAPTOR's itineraries with the provider's estimates. */
class DecorateWithDRTTest {

  static final int T11_40 = T11_00 + 40 * 60;

  /** Answers every batch item with the estimate a function gives, and records what it asked. */
  static class FakeService implements DemandResponsiveTransportationService {

    final List<DrtEstimateItem> asked = new ArrayList<>();
    int batches = 0;
    private final Function<DrtEstimateItem, ShotlArrivalEstimateResponse> answer;

    FakeService(Function<DrtEstimateItem, ShotlArrivalEstimateResponse> answer) {
      this.answer = answer;
    }

    @Override
    public ShotlArrivalEstimateResponse arrivalTimes(
      String paxAppId,
      String areaId,
      String userId,
      String rideType,
      WgsCoordinate fromCoordinate,
      WgsCoordinate toCoordinate,
      int regularPassengers,
      int wheelchairPassengers,
      Instant desiredPickupTime,
      DrtRequestContext context,
      List<PassengerFareType> passengerFareType,
      boolean pickupShift,
      String acceptLanguage,
      String requestId,
      String areaTimezone
    ) {
      throw new AssertionError("the decoration asks in one batch");
    }

    @Override
    public List<ShotlArrivalEstimateResponse> arrivalTimesBatch(
      String paxAppId,
      String areaId,
      String userId,
      String rideType,
      int regularPassengers,
      int wheelchairPassengers,
      DrtRequestContext context,
      List<PassengerFareType> passengerFareType,
      boolean pickupShift,
      String acceptLanguage,
      String requestId,
      String areaTimezone,
      List<DrtEstimateItem> items
    ) {
      batches++;
      asked.addAll(items);
      return items.stream().map(answer).toList();
    }
  }

  static ShotlArrivalEstimateResponse estimate(
    long pickupEpoch,
    long dropoffEpoch,
    long walkToPickup,
    long walkFromDropoff
  ) {
    return new ShotlArrivalEstimateResponse(
      "ride-" + pickupEpoch,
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
      pickupEpoch,
      dropoffEpoch,
      null,
      new ShotlArrivalEstimateResponse.ShotlPassengers(1, 0),
      "vehicle-1",
      null,
      walkToPickup,
      walkFromDropoff
    );
  }

  static long epoch(int secondsOfDay) {
    return newTime(secondsOfDay).toEpochSecond();
  }

  static RouteRequest request(int secondsOfDay, boolean arriveBy, int accessBuffer) {
    var request = new RouteRequest();
    request.setDateTime(newTime(secondsOfDay).toInstant());
    request.setArriveBy(arriveBy);
    request.setDemandResponsiveExtData(
      DemandResponsiveExtData.builder()
        .paxAppId("app")
        .userId("user-1")
        .areaId("area-1")
        .rideType("SHARED")
        .passengers(new Passengers(1, 0))
        .accessBufferSeconds(accessBuffer)
        .build()
    );
    return request;
  }

  static List<String> shape(Itinerary itinerary) {
    return itinerary
      .getLegs()
      .stream()
      .map(l ->
        l instanceof DRTLeg ? "DRT" : l.isTransitLeg() ? "BUS" : ((StreetLeg) l).getMode().name()
      )
      .toList();
  }

  static DRTLeg drtLeg(Itinerary itinerary) {
    return (DRTLeg) itinerary.getLegs().stream().filter(DRTLeg.class::isInstance).findFirst().get();
  }

  static Leg transitLeg(Itinerary itinerary) {
    return itinerary.getLegs().stream().filter(Leg::isTransitLeg).findFirst().get();
  }

  /** Origin A, walk to the car, drive, walk to stop B, bus to F. */
  static Itinerary carAccess(int busDeparture, int busArrival) {
    return newItinerary(A, T11_00)
      .walk(60, C)
      .drive(T11_02, T11_10, D)
      .walk(120, B)
      .bus(1, busDeparture, busArrival, F)
      .build();
  }

  @Test
  void everyDrtLegBecomesWalkDrtWalkWhateverTheCallerSentAsFinalLegs() {
    var request = request(T11_00, false, 0);
    var service = new FakeService(item ->
      estimate(epoch(T11_00 + 180), epoch(T11_00 + 720), 120, 120)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccess(T11_20, T11_40))
    );

    var itinerary = result.get(0);
    assertFalse(itinerary.isFlaggedForDeletion());
    assertEquals(List.of("WALK", "DRT", "WALK", "BUS"), shape(itinerary));
  }

  /** An access the access shifting estimated before RAPTOR: the car leg is already a DRT leg. */
  static Itinerary drtAccess(
    ShotlArrivalEstimateResponse beforeRaptor,
    int start,
    int busDeparture,
    int busArrival
  ) {
    var itinerary = newItinerary(A, start)
      .walk(60, C)
      .drive(start + 60, start + 600, D)
      .walk(60, B)
      .bus(1, busDeparture, busArrival, F)
      .build();
    var legs = new ArrayList<Leg>();
    for (var leg : itinerary.getLegs()) {
      legs.add(
        leg instanceof StreetLeg sl && sl.getMode().isInCar()
          ? new DRTLeg(sl, beforeRaptor, 600)
          : leg
      );
    }
    itinerary.setLegs(legs);
    return itinerary;
  }

  /** Origin A, walk, car, walk 120 s to stop B, bus at the given times. */
  static Itinerary carAccessAt(int start, int busDeparture, int busArrival) {
    return newItinerary(A, start)
      .walk(60, C)
      .drive(start + 60, start + 1200, D)
      .walk(120, B)
      .bus(1, busDeparture, busArrival, F)
      .build();
  }

  /** Arrive by 09:00 with the 08:41 train: the access is asked by 08:41 - margin - walk (F2). */
  @Test
  void arriveByAsksTheAccessByItsLatestDropoffAndKeepsTheTrain() {
    int margin = 60;
    var request = request(time("09:00"), true, margin);
    var service = new FakeService(item ->
      estimate(epoch(time("08:15")), epoch(time("08:37")), 60, 120)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccessAt(time("08:00"), time("08:41"), time("08:58")))
    );

    assertEquals(1, service.asked.size());
    var item = service.asked.get(0);
    assertNull(item.pickupTime(), "an access timed to its train is asked by its dropoff");
    assertEquals(newTime(time("08:41")).toInstant().minusSeconds(margin + 120), item.dropoffTime());
    var itinerary = result.get(0);
    assertFalse(itinerary.isFlaggedForDeletion());
    assertEquals(List.of("WALK", "DRT", "WALK", "BUS"), shape(itinerary));
    assertEquals(newTime(time("08:15")), drtLeg(itinerary).getStartTime());
    assertEquals(newTime(time("08:41")), transitLeg(itinerary).getStartTime());
  }

  @Test
  void aProviderDropoffLaterThanAskedRemovesTheItinerary() {
    var request = request(time("09:00"), true, 60);
    // asked by 08:38, the provider drops off at 08:39
    var service = new FakeService(item ->
      estimate(epoch(time("08:17")), epoch(time("08:39")), 60, 30)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccessAt(time("08:00"), time("08:41"), time("08:58")))
    );

    assertTrue(result.get(0).isFlaggedForDeletion());
  }

  /**
   * Three RAPTOR itineraries with the same DRT access estimated at 07:30 and trains at 07:51,
   * 08:01 and 08:11 give three access items, each by its own latest dropoff, in one batch, and
   * three DRT rides timed to their trains (F4).
   */
  @Test
  void eachItineraryGetsItsOwnDrtRideTimedToItsTrain() {
    var request = request(time("07:30"), false, 0);
    var beforeRaptor = estimate(epoch(time("07:35")), epoch(time("07:45")), 0, 60);
    var service = new FakeService(item ->
      estimate(
        item.dropoffTime().getEpochSecond() - 600,
        item.dropoffTime().getEpochSecond(),
        0,
        60
      )
    );
    var trains = List.of(time("07:51"), time("08:01"), time("08:11"));

    var result = new DecorateWithDRT(List.of(service), request).filter(
      trains.stream().map(t -> drtAccess(beforeRaptor, time("07:30"), t, t + 900)).toList()
    );

    assertEquals(1, service.batches, "one decoration batch");
    assertEquals(
      trains.stream().map(t -> newTime(t).toInstant().minusSeconds(60)).toList(),
      service.asked.stream().map(DrtEstimateItem::dropoffTime).toList()
    );
    for (int k = 0; k < trains.size(); k++) {
      var itinerary = result.get(k);
      assertFalse(itinerary.isFlaggedForDeletion());
      var drt = drtLeg(itinerary);
      assertEquals(newTime(trains.get(k) - 60), drt.getEndTime(), "drops off for its own train");
      assertEquals(newTime(trains.get(k)), transitLeg(itinerary).getStartTime());
    }
  }

  /**
   * Leave at 07:30: when the vehicle can make the train only if the passenger leaves before
   * 07:30, the itinerary keeps the estimate at the requested time, which connects.
   */
  @Test
  void leaveAtNeverLeavesBeforeTheRequestedTime() {
    var request = request(time("07:30"), false, 0);
    var beforeRaptor = estimate(epoch(time("07:35")), epoch(time("07:45")), 120, 60);
    // re-timed: pickup 07:28 after a 120 s walk, so the passenger would leave at 07:26
    var service = new FakeService(item ->
      estimate(epoch(time("07:28")), epoch(time("07:38")), 120, 60)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(drtAccess(beforeRaptor, time("07:30"), time("07:51"), time("08:10")))
    );

    var itinerary = result.get(0);
    assertFalse(itinerary.isFlaggedForDeletion());
    assertEquals(newTime(time("07:35")), drtLeg(itinerary).getStartTime());
    assertEquals(newTime(time("07:33")), itinerary.startTime(), "leaves at 07:33");
  }

  /**
   * Arrive by 09:00: the access shifting estimated the station by drop-off at 09:00 (08:40-08:52,
   * walk to the platform 90 s). After RAPTOR the access is asked again for its 08:41 train, by
   * 08:41 - margin - that walk, and the ride timed to the train replaces it.
   */
  @Test
  void anArriveByAccessEstimatedBeforeRaptorIsTimedToItsTrain() {
    int margin = 60;
    var request = request(time("09:00"), true, margin);
    var beforeRaptor = estimate(epoch(time("08:40")), epoch(time("08:52")), 60, 90);
    var service = new FakeService(item ->
      estimate(
        item.dropoffTime().getEpochSecond() - 720,
        item.dropoffTime().getEpochSecond(),
        60,
        90
      )
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(drtAccess(beforeRaptor, time("08:00"), time("08:41"), time("08:58")))
    );

    assertEquals(1, service.asked.size());
    var latestDropoff = newTime(time("08:41")).toInstant().minusSeconds(margin + 90);
    assertEquals(latestDropoff, service.asked.get(0).dropoffTime());
    var itinerary = result.get(0);
    assertFalse(itinerary.isFlaggedForDeletion());
    assertEquals(latestDropoff, drtLeg(itinerary).getEndTime().toInstant());
    assertEquals(newTime(time("08:41")), transitLeg(itinerary).getStartTime());
    assertTrue(itinerary.endTime().toInstant().compareTo(request.dateTime()) <= 0);
  }

  /**
   * Arrive by 09:00: asked for the 08:41 train, the provider drops off later than asked. The ride
   * the access shifting got by drop-off at 09:00 (08:20-08:30) still makes the 08:41, so it is
   * kept, as leave-at keeps its estimate at the requested time; one that does not connect goes.
   */
  @Test
  void anArriveByAccessKeepsItsEstimateBeforeRaptorOnlyWhenItConnects() {
    var request = request(time("09:00"), true, 60);
    var late = new FakeService(item -> estimate(epoch(time("08:30")), epoch(time("08:45")), 60, 90)
    );
    var connects = estimate(epoch(time("08:20")), epoch(time("08:30")), 60, 90);
    var misses = estimate(epoch(time("08:30")), epoch(time("08:40")), 60, 90);

    var result = new DecorateWithDRT(List.of(late), request).filter(
      List.of(
        drtAccess(connects, time("08:00"), time("08:41"), time("08:58")),
        drtAccess(misses, time("08:00"), time("08:41"), time("08:58"))
      )
    );

    assertFalse(result.get(0).isFlaggedForDeletion());
    assertEquals(newTime(time("08:30")), drtLeg(result.get(0)).getEndTime());
    assertTrue(result.get(1).isFlaggedForDeletion());
  }

  @Test
  void anAccessWithoutAnEstimateBeforeRaptorOrByItsDropoffRemovesTheItinerary() {
    var request = request(time("09:00"), true, 0);
    var service = new FakeService(item -> null);

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccessAt(time("08:00"), time("08:41"), time("08:58")))
    );

    assertTrue(result.get(0).isFlaggedForDeletion());
  }

  /** Bus to stop B at 18:40, then walk, car and walk to the destination F. */
  static Itinerary carEgress(int busDeparture, int busArrival) {
    return newItinerary(A, busDeparture)
      .bus(1, busDeparture, busArrival, B)
      .walk(60, C)
      .drive(busArrival + 60, busArrival + 600, D)
      .walk(60, F)
      .build();
  }

  /**
   * An access without an estimate before RAPTOR (arrive-by) carried the car leg's street cost and
   * the street walks next to it: the DRT leg's cost replaces all three, so each walk is counted
   * once. Timed to its train, it has no wait.
   */
  @Test
  void anArriveByAccessCountsEachWalkOnce() {
    var request = request(time("09:00"), true, 60);
    var service = new FakeService(item ->
      estimate(epoch(time("08:15")), epoch(time("08:37")), 60, 120)
    );
    var itinerary = carAccessAt(time("08:00"), time("08:41"), time("08:58"));
    var legs = itinerary.getLegs();
    int walksAndCar =
      legs.get(0).getGeneralizedCost() +
      legs.get(1).getGeneralizedCost() +
      legs.get(2).getGeneralizedCost();
    int before = itinerary.getGeneralizedCost();

    var result = new DecorateWithDRT(List.of(service), request).filter(List.of(itinerary));

    var decorated = result.get(0);
    assertFalse(decorated.isFlaggedForDeletion());
    // walks 60 + 120 s, ride 22 min, no wait
    double walkReluctance = request.preferences().walk().reluctance();
    double carReluctance = request.preferences().car().reluctance();
    int drtCost = (int) Math.round(180 * walkReluctance + 1320 * carReluctance);
    assertEquals(before - walksAndCar + drtCost, decorated.getGeneralizedCost());
  }

  /**
   * The DRT egress cost replaces the car leg and the street walks next to it: the final legs show
   * the provider's walks, which the DRT leg's cost counts, so each walk is counted once.
   */
  @Test
  void aDrtEgressCountsEachWalkOnce() {
    var request = request(time("18:00"), false, 0);
    var service = new FakeService(item ->
      estimate(epoch(time("18:45")), epoch(time("18:58")), 90, 240)
    );
    var itinerary = carEgress(time("18:20"), time("18:40"));
    var legs = itinerary.getLegs();
    int carAndWalks =
      legs.get(1).getGeneralizedCost() +
      legs.get(2).getGeneralizedCost() +
      legs.get(3).getGeneralizedCost();
    int before = itinerary.getGeneralizedCost();

    var result = new DecorateWithDRT(List.of(service), request).filter(List.of(itinerary));

    var decorated = result.get(0);
    assertFalse(decorated.isFlaggedForDeletion());
    // The passenger sets off from the stop at the bus arrival, 18:40: at the pickup 18:41:30
    // after the provider's 90 s walk, the vehicle comes at 18:45 (210 s wait, every second from
    // the arrival charged once); walks 90 + 240 s, ride 13 min.
    double walkReluctance = request.preferences().walk().reluctance();
    double carReluctance = request.preferences().car().reluctance();
    int drtCost = (int) Math.round(330 * walkReluctance + 210 + 780 * carReluctance);
    assertEquals(before - carAndWalks + drtCost, decorated.getGeneralizedCost());
  }

  /**
   * Arrive by 19:00: the real egress drops off at 18:58 and the walk takes 4 minutes, so the
   * itinerary ends at 19:02 and no longer answers the request (F3). Dropping off at 18:50 it ends
   * at 18:54 and stays.
   */
  @Test
  void anArriveByItineraryThatEndsAfterTheRequestedTimeIsRemoved() {
    var request = request(time("19:00"), true, 0);
    var late = new FakeService(item -> estimate(epoch(time("18:45")), epoch(time("18:58")), 60, 240)
    );
    var onTime = new FakeService(item ->
      estimate(epoch(time("18:42")), epoch(time("18:50")), 60, 240)
    );

    var lateResult = new DecorateWithDRT(List.of(late), request).filter(
      List.of(carEgress(time("18:20"), time("18:40")))
    );
    var onTimeResult = new DecorateWithDRT(List.of(onTime), request).filter(
      List.of(carEgress(time("18:20"), time("18:40")))
    );

    var removed = lateResult.get(0);
    assertTrue(removed.isFlaggedForDeletion());
    assertEquals(newTime(time("19:02")), removed.endTime());
    assertEquals(
      List.of(DecorateWithDRT.DRT_ARRIVES_LATE),
      removed.getSystemNotices().stream().map(n -> n.tag()).toList()
    );
    var kept = onTimeResult.get(0);
    assertFalse(kept.isFlaggedForDeletion());
    assertEquals(newTime(time("18:54")), kept.endTime());
  }

  /** In leave-at the requested time is a departure: arriving after it is the normal case. */
  @Test
  void aLeaveAtItineraryIsNeverRemovedForEndingAfterTheRequestedTime() {
    var request = request(time("18:20"), false, 0);
    var service = new FakeService(item ->
      estimate(epoch(time("18:45")), epoch(time("18:58")), 60, 240)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carEgress(time("18:20"), time("18:40")))
    );

    assertFalse(result.get(0).isFlaggedForDeletion());
  }

  /**
   * F7: a provider that fails the request leaves the DRT itineraries without an estimate, the
   * walk itinerary is still returned, and the failure is there for the routing to report.
   */
  @Test
  void aFailedRequestRemovesTheDrtItinerariesAndKeepsTheOthers() {
    var request = request(T11_00, false, 0);
    var failing = new FakeService(item -> null) {
      @Override
      public List<ShotlArrivalEstimateResponse> arrivalTimesBatch(
        String paxAppId,
        String areaId,
        String userId,
        String rideType,
        int regularPassengers,
        int wheelchairPassengers,
        DrtRequestContext context,
        List<PassengerFareType> passengerFareType,
        boolean pickupShift,
        String acceptLanguage,
        String requestId,
        String areaTimezone,
        List<DrtEstimateItem> items
      ) {
        throw new DrtEstimateFailedException(
          DrtEstimateFailure.refused("resource-not-found"),
          java.util.Collections.nCopies(items.size(), null),
          null
        );
      }
    };
    var service = new PerRequestDemandResponsiveTransportationService(failing);
    var walk = newItinerary(A, T11_00).walk(600, F).build();

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccess(T11_20, T11_40), walk)
    );

    assertTrue(result.get(0).isFlaggedForDeletion());
    assertFalse(result.get(1).isFlaggedForDeletion());
    assertEquals(
      Optional.of(DrtEstimateFailure.refused("resource-not-found")),
      service.estimateFailure()
    );
  }

  /**
   * Review finding: the latest dropoff is asked with a guessed walk to the platform (RAPTOR's 120 s
   * street walk). An answer by that dropoff whose own walk is 240 s misses the 08:41 train with the
   * 60 s margin; arrive-by has no estimate to fall back on, so the itinerary goes.
   */
  @Test
  void aReTimedAccessWhoseOwnWalkMissesTheTrainIsNotOffered() {
    var request = request(time("09:00"), true, 60);
    var service = new FakeService(item ->
      estimate(epoch(time("08:15")), epoch(time("08:38")), 60, 240)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(carAccessAt(time("08:00"), time("08:41"), time("08:58")))
    );

    assertTrue(result.get(0).isFlaggedForDeletion());
  }

  /** In leave-at the same miss falls back to the before-RAPTOR estimate, which connects. */
  @Test
  void leaveAtFallsBackWhenTheReTimedWalkMissesTheTrain() {
    var request = request(time("07:30"), false, 0);
    var beforeRaptor = estimate(epoch(time("07:35")), epoch(time("07:45")), 120, 60);
    // re-timed by 07:50 (train 07:51 - 60 s walk): dropoff 07:50 but a 180 s walk -> 07:53
    var service = new FakeService(item ->
      estimate(epoch(time("07:40")), epoch(time("07:50")), 120, 180)
    );

    var result = new DecorateWithDRT(List.of(service), request).filter(
      List.of(drtAccess(beforeRaptor, time("07:30"), time("07:51"), time("08:10")))
    );

    var itinerary = result.get(0);
    assertFalse(itinerary.isFlaggedForDeletion());
    assertEquals(newTime(time("07:35")), drtLeg(itinerary).getStartTime(), "the 07:35 ride");
  }

  /** Review finding: an itinerary without a DRT leg is returned as RAPTOR built it. */
  @Test
  void anItineraryWithoutADrtLegIsNotTouched() {
    var request = request(time("11:30"), true, 0);
    var transit = newItinerary(A, T11_00).walk(60, B).bus(1, T11_10, T11_40, F).build();
    var legsBefore = transit.getLegs();

    var result = new DecorateWithDRT(List.of(new FakeService(item -> null)), request).filter(
      List.of(transit)
    );

    assertFalse(result.get(0).isFlaggedForDeletion());
    assertEquals(legsBefore, result.get(0).getLegs());
  }
}
