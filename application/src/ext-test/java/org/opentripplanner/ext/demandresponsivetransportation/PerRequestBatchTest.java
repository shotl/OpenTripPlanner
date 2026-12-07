package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.api.request.PassengerFareType;

/** The per-request cache sends only the legs it has not estimated yet, once per rounded key. */
class PerRequestBatchTest {

  private static final Instant AT = Instant.ofEpochSecond(1_760_000_000L);

  /** Records every batch it is asked and answers each leg with an estimate named by its index. */
  private static class Recording implements DemandResponsiveTransportationService {

    final List<Integer> batchSizes = new ArrayList<>();
    final List<String> requestIds = new ArrayList<>();
    final List<String> areaTimezones = new ArrayList<>();
    int answered = 0;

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
      throw new AssertionError("the cache must ask in batches");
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
      batchSizes.add(items.size());
      requestIds.add(requestId);
      areaTimezones.add(areaTimezone);
      var out = new ArrayList<ShotlArrivalEstimateResponse>();
      for (var item : items) {
        int n = answered++;
        out.add(
          n == 1
            ? null
            : new ShotlArrivalEstimateResponse(
              "e" + n,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null
            )
        );
      }
      return out;
    }
  }

  private static DrtEstimateItem to(double lat) {
    return new DrtEstimateItem(new WgsCoordinate(41.38, 2.17), new WgsCoordinate(lat, 2.18), AT);
  }

  private static List<ShotlArrivalEstimateResponse> ask(
    PerRequestDemandResponsiveTransportationService s,
    List<DrtEstimateItem> items
  ) {
    return s.arrivalTimesBatch(
      "app",
      "area",
      "user",
      "RIDE_NOW",
      1,
      0,
      DrtRequestContext.LEG_DECORATING,
      List.of(),
      true,
      "es",
      "req-1",
      "Europe/Madrid",
      items
    );
  }

  @Test
  void sendsOnlyTheMissesOncePerKey() {
    var delegate = new Recording();
    var cache = new PerRequestDemandResponsiveTransportationService(delegate);

    // 41.40 and 41.400001 round to the same ~10 m key: one estimate.
    var first = ask(cache, List.of(to(41.40), to(41.400001), to(41.41)));
    var second = ask(cache, List.of(to(41.41), to(41.42)));

    assertEquals(List.of(2, 1), delegate.batchSizes);
    assertEquals(List.of("req-1", "req-1"), delegate.requestIds, "the id goes on with the misses");
    assertEquals(List.of("Europe/Madrid", "Europe/Madrid"), delegate.areaTimezones);
    assertEquals("e0", first.get(0).id());
    assertSame(first.get(0), first.get(1));
    assertNull(first.get(2), "a leg without an estimate is remembered as such");
    assertNull(second.get(0));
    assertEquals("e2", second.get(1).id());
  }

  /**
   * An access timed to its train is cached by its exact dropoff time: never merged with a pickup
   * item at the same time, nor with the dropoff of the next train (pickup times round to 5 min).
   */
  @Test
  void keysADropoffItemByItsExactDropoffTime() {
    var delegate = new Recording();
    var cache = new PerRequestDemandResponsiveTransportationService(delegate);
    var from = new WgsCoordinate(41.38, 2.17);
    var stop = new WgsCoordinate(41.40, 2.18);

    var answers = ask(
      cache,
      List.of(
        new DrtEstimateItem(from, stop, AT),
        DrtEstimateItem.byDropoff(from, stop, AT),
        DrtEstimateItem.byDropoff(from, stop, AT.plusSeconds(60)),
        DrtEstimateItem.byDropoff(from, stop, AT.plusSeconds(60))
      )
    );

    assertEquals(List.of(3), delegate.batchSizes);
    assertEquals("e0", answers.get(0).id());
    assertNull(answers.get(1));
    assertEquals("e2", answers.get(2).id());
    assertSame(answers.get(2), answers.get(3));
  }

  /** A delegate whose batches fail the request, answering the first leg only. */
  private static final class Failing extends Recording {

    private final DrtEstimateFailure failure;

    Failing(DrtEstimateFailure failure) {
      this.failure = failure;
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
      var answers = new ArrayList<>(
        super.arrivalTimesBatch(
          paxAppId,
          areaId,
          userId,
          rideType,
          regularPassengers,
          wheelchairPassengers,
          context,
          passengerFareType,
          pickupShift,
          acceptLanguage,
          requestId,
          areaTimezone,
          items
        )
      );
      for (int i = 1; i < answers.size(); i++) {
        answers.set(i, null);
      }
      throw new DrtEstimateFailedException(failure, answers, null);
    }
  }

  /**
   * F7: a failed request answers the legs it still got, remembers the failure for the routing,
   * and does not ask again for the legs it already asked.
   */
  @Test
  void remembersAFailedRequestAndAnswersWhatItGot() {
    var delegate = new Failing(DrtEstimateFailure.technical());
    var cache = new PerRequestDemandResponsiveTransportationService(delegate);

    var answers = ask(cache, List.of(to(41.40), to(41.41)));
    ask(cache, List.of(to(41.40), to(41.41)));

    assertEquals("e0", answers.get(0).id());
    assertNull(answers.get(1));
    assertEquals(List.of(2), delegate.batchSizes, "the failed legs are not asked again");
    assertEquals(Optional.of(DrtEstimateFailure.technical()), cache.estimateFailure());
  }

  /** A refusal names what the caller can change, so it wins over a technical failure. */
  @Test
  void aRefusalWinsOverATechnicalFailure() {
    assertEquals(
      DrtEstimateFailure.refused("resource-not-found"),
      DrtEstimateFailure.worse(
        DrtEstimateFailure.technical(),
        DrtEstimateFailure.refused("resource-not-found")
      )
    );
    assertEquals(
      DrtEstimateFailure.refused("a"),
      DrtEstimateFailure.worse(DrtEstimateFailure.refused("a"), DrtEstimateFailure.refused("b"))
    );
    assertEquals(DrtEstimateFailure.technical(), DrtEstimateFailure.refused(null));
  }

  /** One leg without an estimate is no failure of the request. */
  @Test
  void aLegWithoutAnEstimateIsNoFailure() {
    var cache = new PerRequestDemandResponsiveTransportationService(new Recording());

    var answers = ask(cache, List.of(to(41.40), to(41.41)));

    assertNull(answers.get(1));
    assertEquals(Optional.empty(), cache.estimateFailure());
  }
}
