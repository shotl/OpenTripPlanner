package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.api.request.PassengerFareType;

/**
 * The default batch asks leg by leg, concurrently (a provider without the batch route): an
 * answered leg, a refused leg (null) and a failed one are told apart (spec intermodal-fixes F7).
 */
class DefaultBatchFallbackTest {

  private static final Instant AT = Instant.ofEpochSecond(1_760_000_000L);

  /** Answers by the destination latitude: 1 an estimate, 2 refused, 3 technical, 4 refused request. */
  private static final DemandResponsiveTransportationService LEG_BY_LEG =
    new DemandResponsiveTransportationService() {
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
        return switch ((int) toCoordinate.latitude()) {
          case 1 -> estimate("e1");
          case 3 -> throw new DrtEstimateFailedException(DrtEstimateFailure.technical(), null);
          case 4 -> throw new DrtEstimateFailedException(
            DrtEstimateFailure.refused("resource-not-found"),
            null
          );
          default -> null;
        };
      }
    };

  private static ShotlArrivalEstimateResponse estimate(String id) {
    return new ShotlArrivalEstimateResponse(
      id,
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
    );
  }

  private static DrtEstimateItem to(int latitude) {
    return new DrtEstimateItem(
      new WgsCoordinate(41.38, 2.17),
      new WgsCoordinate(latitude, 2.18),
      AT
    );
  }

  private static List<ShotlArrivalEstimateResponse> batch(List<DrtEstimateItem> items) {
    return LEG_BY_LEG.arrivalTimesBatch(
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
      null,
      null,
      items
    );
  }

  @Test
  void answeredAndRefusedLegsAreNoFailure() {
    var answers = batch(List.of(to(1), to(2)));

    assertEquals("e1", answers.get(0).id());
    assertNull(answers.get(1));
  }

  @Test
  void aFailedLegFailsTheBatchWithTheAnswersItGotAndTheRefusalWins() {
    var failed = assertThrows(DrtEstimateFailedException.class, () ->
      batch(List.of(to(1), to(3), to(2), to(4)))
    );

    assertEquals(DrtEstimateFailure.refused("resource-not-found"), failed.failure());
    assertEquals(4, failed.partial().size());
    assertEquals("e1", failed.partial().get(0).id());
    assertNull(failed.partial().get(1));
    assertNull(failed.partial().get(2));
    assertNull(failed.partial().get(3));
  }

  @Test
  void aTechnicalFailureAloneIsTechnical() {
    var failed = assertThrows(DrtEstimateFailedException.class, () -> batch(List.of(to(3))));

    assertEquals(DrtEstimateFailure.technical(), failed.failure());
  }
}
