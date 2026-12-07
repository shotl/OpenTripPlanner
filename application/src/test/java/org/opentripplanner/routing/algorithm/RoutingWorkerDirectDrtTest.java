package org.opentripplanner.routing.algorithm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.opentripplanner.model.plan.PlanTestConstants.A;
import static org.opentripplanner.model.plan.PlanTestConstants.B;
import static org.opentripplanner.model.plan.PlanTestConstants.C;
import static org.opentripplanner.model.plan.PlanTestConstants.D;
import static org.opentripplanner.model.plan.TestItineraryBuilder.newItinerary;
import static org.opentripplanner.model.plan.TestItineraryBuilder.newTime;
import static org.opentripplanner.utils.time.TimeUtils.time;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.opentripplanner.ext.demandresponsivetransportation.DecorateWithDRT;
import org.opentripplanner.ext.demandresponsivetransportation.DemandResponsiveTransportationService;
import org.opentripplanner.ext.demandresponsivetransportation.DrtRequestContext;
import org.opentripplanner.ext.demandresponsivetransportation.model.DRTLeg;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.model.plan.Itinerary;
import org.opentripplanner.model.plan.Leg;
import org.opentripplanner.routing.api.request.DemandResponsiveExtData;
import org.opentripplanner.routing.api.request.PassengerFareType;
import org.opentripplanner.routing.api.request.Passengers;
import org.opentripplanner.routing.api.request.RouteRequest;

/**
 * The direct DRT ride: leave-at asks it by pickup at the requested time, arrive-by by its latest
 * dropoff (the requested arrival minus the walk after the ride), and the decoration removes an
 * arrive-by answer that still ends late (spec intermodal-fixes F2, F3 on the direct leg).
 */
class RoutingWorkerDirectDrtTest {

  /** Records each ask: "pickup@<epoch>" or "dropoff@<epoch>", and answers with a function. */
  static class FakeService implements DemandResponsiveTransportationService {

    final List<String> asked = new ArrayList<>();
    final List<List<WgsCoordinate>> endpoints = new ArrayList<>();
    private final Function<Instant, ShotlArrivalEstimateResponse> answer;

    FakeService(Function<Instant, ShotlArrivalEstimateResponse> answer) {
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
      assertEquals(DrtRequestContext.DIRECT_SHIFTING, context);
      asked.add("pickup@" + desiredPickupTime.getEpochSecond());
      endpoints.add(List.of(fromCoordinate, toCoordinate));
      return answer.apply(desiredPickupTime);
    }

    @Override
    public ShotlArrivalEstimateResponse arrivalTimesByDropoff(
      String paxAppId,
      String areaId,
      String userId,
      String rideType,
      WgsCoordinate fromCoordinate,
      WgsCoordinate toCoordinate,
      int regularPassengers,
      int wheelchairPassengers,
      Instant desiredDropoffTime,
      DrtRequestContext context,
      List<PassengerFareType> passengerFareType,
      String acceptLanguage,
      String requestId,
      String areaTimezone
    ) {
      assertEquals(DrtRequestContext.DIRECT_SHIFTING, context);
      asked.add("dropoff@" + desiredDropoffTime.getEpochSecond());
      endpoints.add(List.of(fromCoordinate, toCoordinate));
      return answer.apply(desiredDropoffTime);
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

  static ShotlArrivalEstimateResponse withoutTimes() {
    return withTimes(null, null);
  }

  static ShotlArrivalEstimateResponse withTimes(Long pickupEpoch, Long dropoffEpoch) {
    var e = estimate(0, 0, 0, 0);
    return new ShotlArrivalEstimateResponse(
      e.id(),
      e.user_id(),
      e.type(),
      e.status(),
      e.code(),
      null,
      null,
      null,
      null,
      null,
      null,
      pickupEpoch,
      dropoffEpoch,
      null,
      e.passengers(),
      e.vehicle_id(),
      null,
      null,
      null
    );
  }

  static long epoch(int secondsOfDay) {
    return newTime(secondsOfDay).toEpochSecond();
  }

  static RouteRequest request(int secondsOfDay, boolean arriveBy) {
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
        .build()
    );
    return request;
  }

  /**
   * The direct street search's answer for an arrive-by at 19:00: walk 60 s to the car, drive,
   * walk 120 s to the destination, arriving at 19:00.
   */
  static Itinerary directArrivingAt1900() {
    return newItinerary(A, time("18:39"))
      .walk(60, C)
      .drive(time("18:40"), time("18:58"), D)
      .walk(120, B)
      .build();
  }

  static Itinerary shift(RouteRequest request, Itinerary itinerary, FakeService service) {
    return RoutingWorker.shiftDirectDrtItinerary(request, itinerary, service, 2.0, 1.0);
  }

  static DRTLeg drtLeg(Itinerary itinerary) {
    return (DRTLeg) itinerary.getLegs().stream().filter(DRTLeg.class::isInstance).findFirst().get();
  }

  @Test
  void arriveByAsksTheDirectRideByTheRequestedArrivalMinusTheWalkAfterIt() {
    var service = new FakeService(latest ->
      estimate(latest.getEpochSecond() - 900, latest.getEpochSecond(), 90, 0)
    );

    var shifted = shift(request(time("19:00"), true), directArrivingAt1900(), service);

    // 19:00 minus the 120 s walk from the car to the destination
    assertEquals(List.of("dropoff@" + epoch(time("18:58"))), service.asked);
    // From the itinerary's origin to its destination, as the access re-timing asks (F2): the
    // provider's walks are then the whole walks the final legs show.
    assertEquals(List.of(List.of(A.coordinate, B.coordinate)), service.endpoints);
    assertNotNull(shifted);
    var drt = drtLeg(shifted);
    // The passenger leaves in time for the pickup (18:43 - 90 s), without a wait.
    assertEquals(newTime(time("18:41:30")), drt.getStartTime());
    assertEquals(0, drt.getWaitingSeconds());
    assertEquals(newTime(time("18:58")), drt.getEndTime());
    // The walk before the ride moves with it, the walk after follows it.
    var legs = shifted.getLegs();
    assertEquals(newTime(time("18:40:30")), legs.get(0).getStartTime());
    assertEquals(drt.getStartTime(), legs.get(0).getEndTime());
    assertEquals(drt.getEndTime(), legs.get(2).getStartTime());
    assertEquals(newTime(time("19:00")), shifted.endTime());
    // No wait in arrive-by: walks 90 s x 2.0, ride 900 s x 1.0.
    assertEquals(1080, drt.getGeneralizedCost());
    // The DRT leg's cost replaces the car leg and the street walks next to it (the provider's
    // walks are the whole walks), so the itinerary costs what the DRT leg costs.
    assertEquals(1080, shifted.getGeneralizedCost());
  }

  @Test
  void arriveByWithoutAWalkAfterTheRideAsksTheRequestedArrival() {
    var service = new FakeService(latest ->
      estimate(latest.getEpochSecond() - 900, latest.getEpochSecond(), 60, 0)
    );
    var itinerary = newItinerary(A, time("18:39"))
      .walk(60, C)
      .drive(time("18:40"), time("19:00"), D)
      .build();

    var shifted = shift(request(time("19:00"), true), itinerary, service);

    assertEquals(List.of("dropoff@" + epoch(time("19:00"))), service.asked);
    assertEquals(List.of(List.of(A.coordinate, D.coordinate)), service.endpoints);
    assertEquals(newTime(time("19:00")), shifted.endTime());
  }

  @Test
  void arriveByAnswerOnTimeIsKeptByTheDecoration() {
    var service = new FakeService(latest ->
      estimate(latest.getEpochSecond() - 900, latest.getEpochSecond() - 60, 90, 30)
    );
    var request = request(time("19:00"), true);
    var shifted = shift(request, directArrivingAt1900(), service);

    var result = new DecorateWithDRT(List.of(service), request).filter(List.of(shifted));

    // The final legs take the walk from the provider: dropoff 18:57 + its 30 s walk.
    assertFalse(result.get(0).isFlaggedForDeletion());
    assertEquals(newTime(time("18:57:30")), result.get(0).endTime());
    // The direct ride is not asked again.
    assertEquals(1, service.asked.size());
  }

  @Test
  void arriveByAnswerThatStillEndsLateIsRemovedByTheDecoration() {
    // The provider's own walk from the dropoff (240 s) was not known when the dropoff was asked.
    var service = new FakeService(latest ->
      estimate(latest.getEpochSecond() - 900, latest.getEpochSecond(), 90, 240)
    );
    var request = request(time("19:00"), true);
    var shifted = shift(request, directArrivingAt1900(), service);

    var result = new DecorateWithDRT(List.of(service), request).filter(List.of(shifted));

    var removed = result.get(0);
    // dropoff 18:58 + the provider's 240 s walk
    assertEquals(newTime(time("19:02")), removed.endTime());
    assertTrue(removed.isFlaggedForDeletion());
    assertEquals(
      List.of(DecorateWithDRT.DRT_ARRIVES_LATE),
      removed.getSystemNotices().stream().map(n -> n.tag()).toList()
    );
  }

  @Test
  void arriveByWithoutAnAnswerOrItsTimesDiscardsTheItinerary() {
    var none = new FakeService(latest -> null);
    var noTimes = new FakeService(latest -> withoutTimes());

    assertNull(shift(request(time("19:00"), true), directArrivingAt1900(), none));
    assertNull(shift(request(time("19:00"), true), directArrivingAt1900(), noTimes));
  }

  @Test
  void leaveAtWithoutAnAnswerOrItsTimesDiscardsTheItineraryWithoutFailing() {
    var none = new FakeService(pickup -> null);
    var noTimes = new FakeService(pickup -> withoutTimes());

    assertNull(shift(request(time("18:00"), false), leaveAt1800(), none));
    assertNull(shift(request(time("18:00"), false), leaveAt1800(), noTimes));
  }

  @Test
  void anAnswerMissingOnlyOneTimeIsNoAnswerInEitherMode() {
    long t = epoch(time("18:30"));
    var noDropoff = new FakeService(x -> withTimes(t, null));
    var noPickup = new FakeService(x -> withTimes(null, t));

    assertNull(shift(request(time("18:00"), false), leaveAt1800(), noDropoff));
    assertNull(shift(request(time("18:00"), false), leaveAt1800(), noPickup));
    assertNull(shift(request(time("19:00"), true), directArrivingAt1900(), noDropoff));
    assertNull(shift(request(time("19:00"), true), directArrivingAt1900(), noPickup));
  }

  @Test
  void leaveAtWithAWalkBeforeTheCarCountsBothWalksOnceAndNoWait() {
    var service = new FakeService(pickup ->
      estimate(pickup.getEpochSecond() + 300, pickup.getEpochSecond() + 1200, 90, 60)
    );
    var itinerary = newItinerary(A, time("18:00"))
      .walk(60, C)
      .drive(time("18:01"), time("18:20"), D)
      .walk(120, B)
      .build();

    var shifted = shift(request(time("18:00"), false), itinerary, service);

    assertEquals(List.of(List.of(A.coordinate, B.coordinate)), service.endpoints);
    // The passenger leaves in time for the 18:05 pickup: 18:05 - 90 s, no wait.
    var drt = drtLeg(shifted);
    assertEquals(0, drt.getWaitingSeconds());
    assertEquals(newTime(time("18:03:30")), drt.getStartTime());
    assertEquals(drt.getStartTime(), shifted.getLegs().get(0).getEndTime());
    // walks (90 + 60) s x 2.0 + ride 900 s; OTP's two walks and the car leg go.
    assertEquals(1200, shifted.getGeneralizedCost());
  }

  /** The direct street search's answer for a leave-at at 18:00: drive, walk 120 s to B. */
  static Itinerary leaveAt1800() {
    return newItinerary(A, time("18:00"))
      .drive(time("18:00"), time("18:20"), D)
      .walk(120, B)
      .build();
  }

  @Test
  void leaveAtAsksTheDirectRideByPickupAtTheRequestedTime() {
    var service = new FakeService(pickup ->
      estimate(pickup.getEpochSecond() + 300, pickup.getEpochSecond() + 1200, 60, 60)
    );
    var shifted = shift(request(time("18:00"), false), leaveAt1800(), service);

    assertEquals(List.of("pickup@" + epoch(time("18:00"))), service.asked);
    // From the itinerary's origin to its destination, as in arrive-by.
    assertEquals(List.of(List.of(A.coordinate, B.coordinate)), service.endpoints);
    var drt = drtLeg(shifted);
    // The 18:05 pickup minus the 60 s walk: no wait is charged before the ride (as OTP charges
    // none before a transit itinerary's first departure).
    assertEquals(newTime(time("18:04")), drt.getStartTime());
    assertEquals(0, drt.getWaitingSeconds());
    assertEquals(newTime(time("18:21")), drt.getEndTime());
    List<Leg> legs = shifted.getLegs();
    assertEquals(drt.getEndTime(), legs.get(1).getStartTime());
    // walks 120 s x 2.0 + ride 900 s x 1.0, replacing the car leg and the walk
    assertEquals(1140, shifted.getGeneralizedCost());
  }
}
