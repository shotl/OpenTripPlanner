package org.opentripplanner.ext.demandresponsivetransportation;

import javax.annotation.Nullable;

/**
 * Thrown by a provider when it refused the whole request with a client error (an unknown user,
 * area or ride type), carrying its reason code; null when the answer named none.
 */
public class DrtEstimateRefusedException extends RuntimeException {

  @Nullable
  private final String reasonCode;

  public DrtEstimateRefusedException(@Nullable String reasonCode, Throwable cause) {
    super("refused: " + reasonCode, cause);
    this.reasonCode = reasonCode;
  }

  @Nullable
  public String reasonCode() {
    return reasonCode;
  }
}
