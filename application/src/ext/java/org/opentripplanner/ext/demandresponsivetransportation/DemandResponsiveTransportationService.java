package org.opentripplanner.ext.demandresponsivetransportation;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.routing.api.request.PassengerFareType;

/**
 * A service for querying ride hailing information to be used during routing.
 */
public interface DemandResponsiveTransportationService {
  /**
   * Get the next arrivals for a specific location.
   *
   * @param paxAppId the passenger app ID
   * @param areaId the DRT service area ID
   * @param userId the user ID
   * @param rideType the type of ride
   * @param fromCoordinate pickup location
   * @param toCoordinate dropoff location
   * @param regularPassengers number of regular passengers
   * @param wheelchairPassengers number of wheelchair passengers
   * @param desiredPickupTime requested pickup time
   * @param context identifies the caller (shifting vs decorating) for logging
   * @param passengerFareType optional passenger fare types for pricing calculation
   * @param pickupShift whether this is a pickup shift request (true for egress decoration)
   * @param acceptLanguage Accept-Language header value to forward to the DRT provider
   * @param requestId the caller's request id, sent as {@code X-Request-Id}; null sends none
   * @param areaTimezone the area's IANA zone, sent with the area id as
   *                     {@code X-Area-Timezone}; null sends none
   */
  ShotlArrivalEstimateResponse arrivalTimes(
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
  );

  /**
   * The estimate of a leg asked by its latest desired dropoff time instead of a pickup time (a
   * DRT access timed to its train). Same parameters as {@link #arrivalTimes} otherwise. The
   * default has none: a provider that cannot place a ride by its dropoff time answers null.
   */
  default ShotlArrivalEstimateResponse arrivalTimesByDropoff(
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
    return null;
  }

  /**
   * Estimates the legs of one routing phase (every access leg, or every egress leg) that share
   * everything but their places and their pickup or dropoff time. Answers one response per item, in order, with
   * null where a leg has no estimate.
   * <p>
   * The default asks for each leg on its own, concurrently on the DRT I/O pool, which is what the
   * callers did before batches existed. A leg whose call fails the request is answered null and
   * the others are still asked; the batch then throws {@link DrtEstimateFailedException} with the
   * answers it got.
   *
   * @throws DrtEstimateFailedException when the provider failed the request (not when it only
   *                                    refused some legs)
   */
  default List<ShotlArrivalEstimateResponse> arrivalTimesBatch(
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
    var io = DrtIoExecutor.getInstance();
    var failure = new AtomicReference<DrtEstimateFailure>();
    var futures = items
      .stream()
      .map(item ->
        CompletableFuture.supplyAsync(
          () -> {
            try {
              return estimateOne(
                item,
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
                areaTimezone
              );
            } catch (DrtEstimateFailedException e) {
              failure.accumulateAndGet(e.failure(), DrtEstimateFailure::worse);
              return null;
            }
          },
          io
        )
      )
      .toList();
    List<ShotlArrivalEstimateResponse> answers = futures
      .stream()
      .map(CompletableFuture::join)
      .toList();
    if (failure.get() != null) {
      throw new DrtEstimateFailedException(failure.get(), answers, null);
    }
    return answers;
  }

  /** One item of a batch asked on its own: by its dropoff time, or by its pickup time. */
  private ShotlArrivalEstimateResponse estimateOne(
    DrtEstimateItem item,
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
    String areaTimezone
  ) {
    return item.byDropoffTime()
      ? arrivalTimesByDropoff(
        paxAppId,
        areaId,
        userId,
        rideType,
        item.from(),
        item.to(),
        regularPassengers,
        wheelchairPassengers,
        item.dropoffTime(),
        context,
        passengerFareType,
        acceptLanguage,
        requestId,
        areaTimezone
      )
      : arrivalTimes(
        paxAppId,
        areaId,
        userId,
        rideType,
        item.from(),
        item.to(),
        regularPassengers,
        wheelchairPassengers,
        item.pickupTime(),
        context,
        passengerFareType,
        pickupShift,
        acceptLanguage,
        requestId,
        areaTimezone
      );
  }

  /**
   * Why the provider failed this request, if it did: set by the per-request service once a call
   * fails, so the routing can report it next to the itineraries that need no estimate.
   */
  default Optional<DrtEstimateFailure> estimateFailure() {
    return Optional.empty();
  }
}
