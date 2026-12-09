package org.opentripplanner.routing.algorithm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.opentripplanner.api.common.Message;
import org.opentripplanner.apis.support.mapping.PlannerErrorMapper;
import org.opentripplanner.ext.demandresponsivetransportation.DemandResponsiveTransportationService;
import org.opentripplanner.ext.demandresponsivetransportation.DrtEstimateFailure;
import org.opentripplanner.ext.demandresponsivetransportation.DrtRequestContext;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.api.request.PassengerFareType;
import org.opentripplanner.routing.api.response.RoutingError;
import org.opentripplanner.routing.api.response.RoutingErrorCode;

/** Spec intermodal-fixes F7: a failed DRT request becomes a routing error with its reason. */
class RoutingWorkerDrtEstimateFailureTest {

  private static DemandResponsiveTransportationService failedWith(
    Optional<DrtEstimateFailure> failure
  ) {
    return new DemandResponsiveTransportationService() {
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
        return null;
      }

      @Override
      public Optional<DrtEstimateFailure> estimateFailure() {
        return failure;
      }
    };
  }

  @Test
  void aFailedRequestIsReportedWithTheProviderReason() {
    var errors = RoutingWorker.drtEstimateFailures(
      List.of(
        failedWith(Optional.of(DrtEstimateFailure.refused("resource-not-found"))),
        failedWith(Optional.empty())
      )
    );

    assertEquals(
      List.of(new RoutingError(RoutingErrorCode.DRT_ESTIMATE_FAILED, null, "resource-not-found")),
      errors
    );
  }

  @Test
  void aTechnicalFailureIsReportedAsTechnical() {
    var errors = RoutingWorker.drtEstimateFailures(
      List.of(failedWith(Optional.of(DrtEstimateFailure.technical())))
    );

    assertEquals("technical", errors.get(0).description);
  }

  @Test
  void noFailureAndNoServiceReportNothing() {
    assertEquals(
      List.of(),
      RoutingWorker.drtEstimateFailures(List.of(failedWith(Optional.empty())))
    );
    assertEquals(List.of(), RoutingWorker.drtEstimateFailures(null));
  }

  @Test
  void theLegacyMessageOfTheCodeIsASystemError() {
    var error = new RoutingError(RoutingErrorCode.DRT_ESTIMATE_FAILED, null, "technical");

    assertEquals(Message.SYSTEM_ERROR, PlannerErrorMapper.mapMessage(error).message);
  }
}
