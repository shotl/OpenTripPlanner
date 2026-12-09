package org.opentripplanner.routing.api.response;

import java.util.Objects;
import javax.annotation.Nullable;
import org.opentripplanner.utils.tostring.ToStringBuilder;

public class RoutingError {

  public final RoutingErrorCode code;
  public final InputField inputField;

  /**
   * A machine-readable description that replaces the generic message of the code, when the code
   * has one (the DRT provider's reason code of {@link RoutingErrorCode#DRT_ESTIMATE_FAILED}).
   */
  @Nullable
  public final String description;

  public RoutingError(RoutingErrorCode code, InputField inputField) {
    this(code, inputField, null);
  }

  public RoutingError(
    RoutingErrorCode code,
    @Nullable InputField inputField,
    @Nullable String description
  ) {
    this.code = code;
    this.inputField = inputField;
    this.description = description;
  }

  @Override
  public int hashCode() {
    return Objects.hash(code, inputField, description);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    RoutingError that = (RoutingError) o;
    return (
      code == that.code &&
      inputField == that.inputField &&
      Objects.equals(description, that.description)
    );
  }

  @Override
  public String toString() {
    return ToStringBuilder.of(RoutingError.class)
      .addEnum("code", code)
      .addEnum("inputField", inputField)
      .addStr("description", description)
      .toString();
  }
}
