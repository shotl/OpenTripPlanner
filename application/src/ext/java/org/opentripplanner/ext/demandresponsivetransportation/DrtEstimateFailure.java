package org.opentripplanner.ext.demandresponsivetransportation;

import javax.annotation.Nullable;

/**
 * Why the DRT provider gave no estimates for a request (spec intermodal-fixes F7), as opposed to
 * refusing one leg (no vehicle at that time), which is not a failure: that leg just has no DRT.
 *
 * @param refused true when the provider refused the request itself (an unknown user, area or
 *                ride type: a 4xx, or a whole batch refused with a reason); false for a technical
 *                failure (5xx, timeout, connection, unreadable answer)
 * @param description the provider's reason code when refused, {@link #TECHNICAL} otherwise
 */
public record DrtEstimateFailure(boolean refused, String description) {
  /** The description of a technical failure. */
  public static final String TECHNICAL = "technical";

  public static DrtEstimateFailure technical() {
    return new DrtEstimateFailure(false, TECHNICAL);
  }

  /** A refusal with the provider's reason code; without a code it is a technical failure. */
  public static DrtEstimateFailure refused(@Nullable String reasonCode) {
    return reasonCode == null || reasonCode.isBlank()
      ? technical()
      : new DrtEstimateFailure(true, reasonCode);
  }

  /**
   * The failure to report when a request met two: the first refusal, since it names what the
   * caller can change, else the first technical failure.
   */
  public static DrtEstimateFailure worse(
    @Nullable DrtEstimateFailure first,
    @Nullable DrtEstimateFailure second
  ) {
    if (first == null) {
      return second;
    }
    if (second == null || first.refused() || !second.refused()) {
      return first;
    }
    return second;
  }
}
