package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
  static final class FakeService implements DemandResponsiveTransportationService {

    final List<DrtEstimateItem> asked = new ArrayList<>();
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
}
