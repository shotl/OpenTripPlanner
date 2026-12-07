package org.opentripplanner.ext.demandresponsivetransportation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.opentripplanner.ext.demandresponsivetransportation.service.shotl.ShotlArrivalEstimateResponse;

/**
 * Thrown by a {@link DemandResponsiveTransportationService} when the provider failed the request
 * (see {@link DrtEstimateFailure}). A batch carries the answers it still got, one per item in
 * order, null where a leg has none; a single call carries none.
 */
public class DrtEstimateFailedException extends RuntimeException {

  private final DrtEstimateFailure failure;
  private final List<ShotlArrivalEstimateResponse> partial;

  public DrtEstimateFailedException(DrtEstimateFailure failure, Throwable cause) {
    this(failure, List.of(), cause);
  }

  public DrtEstimateFailedException(
    DrtEstimateFailure failure,
    List<ShotlArrivalEstimateResponse> partial,
    Throwable cause
  ) {
    super(failure.description(), cause);
    this.failure = failure;
    this.partial = Collections.unmodifiableList(new ArrayList<>(partial));
  }

  public DrtEstimateFailure failure() {
    return failure;
  }

  /** The answers of a batch, one per item in order, null where a leg has none. */
  public List<ShotlArrivalEstimateResponse> partial() {
    return partial;
  }
}
