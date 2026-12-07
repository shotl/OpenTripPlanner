package org.opentripplanner.routing.api.request;

import java.io.Serializable;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Extended data for demand responsive transportation requests.
 * Contains user and area identification information, ride type, and passenger details.
 */
public class DemandResponsiveExtData implements Serializable {

  /**
   * Default DRT egress reluctance (1.0 = no cost inflation).
   * Values > 1.0 inflate the CAR-based egress generalized cost before RAPTOR,
   * compensating for the fact that DRT is typically slower than self-driving.
   */
  public static final double DEFAULT_EGRESS_RELUCTANCE = 1.0;
  public static final int DEFAULT_ACCESS_BUFFER_SECONDS = 0;
  public static final int DEFAULT_EGRESS_BUFFER_SECONDS = 0;
  public static final String DEFAULT_ACCEPT_LANGUAGE = "en_US";

  /** The header the DRT calls of a request carry its {@link #requestId()} in. */
  public static final String REQUEST_ID_HEADER = "X-Request-Id";

  /** A request id is 1 to 128 characters of letters, digits and {@code . _ : -}. */
  private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

  /** The header the DRT calls of a request carry {@code <areaId>=<areaTimezone>} in. */
  public static final String AREA_TIMEZONE_HEADER = "X-Area-Timezone";

  /** An area id goes in the area time zone header only as 1 to 128 of {@code [A-Za-z0-9._:-]}. */
  private static final Pattern AREA_ID = REQUEST_ID;

  /** An area time zone is 1 to 64 characters of letters, digits and {@code / _ + -}. */
  private static final Pattern AREA_TIMEZONE = Pattern.compile("[A-Za-z0-9/_+-]{1,64}");

  @Nullable
  private final String paxAppId;

  @Nullable
  private final String userId;

  @Nullable
  private final String areaId;

  @Nullable
  private final String rideType;

  @Nullable
  private final Passengers passengers;

  @Nullable
  private final List<PassengerFareType> passengerFareType;

  private final double egressReluctance;
  private final int accessBufferSeconds;
  private final int egressBufferSeconds;
  private final String acceptLanguage;
  private final boolean finalLegs;

  @Nullable
  private final String requestId;

  @Nullable
  private final String areaTimezone;

  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers,
    @Nullable List<PassengerFareType> passengerFareType,
    double egressReluctance,
    int accessBufferSeconds,
    int egressBufferSeconds,
    @Nullable String acceptLanguage
  ) {
    this(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      passengerFareType,
      egressReluctance,
      accessBufferSeconds,
      egressBufferSeconds,
      acceptLanguage,
      false
    );
  }

  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers,
    @Nullable List<PassengerFareType> passengerFareType,
    double egressReluctance,
    int accessBufferSeconds,
    int egressBufferSeconds,
    @Nullable String acceptLanguage,
    boolean finalLegs
  ) {
    this(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      passengerFareType,
      egressReluctance,
      accessBufferSeconds,
      egressBufferSeconds,
      acceptLanguage,
      finalLegs,
      null
    );
  }

  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers,
    @Nullable List<PassengerFareType> passengerFareType,
    double egressReluctance,
    int accessBufferSeconds,
    int egressBufferSeconds,
    @Nullable String acceptLanguage,
    boolean finalLegs,
    @Nullable String requestId
  ) {
    this(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      passengerFareType,
      egressReluctance,
      accessBufferSeconds,
      egressBufferSeconds,
      acceptLanguage,
      finalLegs,
      requestId,
      null
    );
  }

  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers,
    @Nullable List<PassengerFareType> passengerFareType,
    double egressReluctance,
    int accessBufferSeconds,
    int egressBufferSeconds,
    @Nullable String acceptLanguage,
    boolean finalLegs,
    @Nullable String requestId,
    @Nullable String areaTimezone
  ) {
    this.paxAppId = paxAppId;
    this.userId = userId;
    this.areaId = areaId;
    this.rideType = rideType;
    this.passengers = passengers;
    this.passengerFareType = passengerFareType;
    this.egressReluctance = egressReluctance;
    this.accessBufferSeconds = accessBufferSeconds;
    this.egressBufferSeconds = egressBufferSeconds;
    this.acceptLanguage = acceptLanguage != null ? acceptLanguage : DEFAULT_ACCEPT_LANGUAGE;
    this.finalLegs = finalLegs;
    this.requestId = validRequestId(requestId);
    this.areaTimezone = validAreaTimezone(areaTimezone);
  }

  /**
   * The request id when it is 1 to 128 characters of letters, digits and {@code . _ : -};
   * null otherwise, so an invalid id is dropped rather than forwarded.
   */
  @Nullable
  public static String validRequestId(@Nullable String requestId) {
    return requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : null;
  }

  /**
   * The zone when it is an IANA region id ({@code Europe/Madrid}, {@code UTC}) of at most 64
   * characters of letters, digits and {@code / _ + -} that {@link ZoneId#of} knows; null
   * otherwise, so an offset ({@code +01:00}, {@code Z}, {@code GMT+1}) or an unknown or invalid
   * zone is dropped rather than forwarded.
   */
  @Nullable
  public static String validAreaTimezone(@Nullable String areaTimezone) {
    if (areaTimezone == null || !AREA_TIMEZONE.matcher(areaTimezone).matches()) {
      return null;
    }
    try {
      var zone = ZoneId.of(areaTimezone);
      // ZoneId.of turns "GMT+1" into the region "GMT+01:00": only an id that is its own name is one.
      return zone instanceof ZoneOffset || !zone.getId().equals(areaTimezone) ? null : areaTimezone;
    } catch (DateTimeException e) {
      return null;
    }
  }

  /**
   * The value of {@link #AREA_TIMEZONE_HEADER}: {@code <areaId>=<areaTimezone>}, or null (no
   * header) when the zone is missing or invalid, or the area id is missing or not 1 to 128 of
   * {@code [A-Za-z0-9._:-]} (so the value never splits on a second {@code =} nor breaks a header).
   */
  @Nullable
  public static String areaTimezoneHeader(@Nullable String areaId, @Nullable String areaTimezone) {
    var zone = validAreaTimezone(areaTimezone);
    return areaId == null || zone == null || !AREA_ID.matcher(areaId).matches()
      ? null
      : areaId + "=" + zone;
  }

  /**
   * Backwards-compatible constructor without buffer seconds (defaults to 0).
   */
  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers,
    @Nullable List<PassengerFareType> passengerFareType,
    double egressReluctance
  ) {
    this(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      passengerFareType,
      egressReluctance,
      DEFAULT_ACCESS_BUFFER_SECONDS,
      DEFAULT_EGRESS_BUFFER_SECONDS,
      null
    );
  }

  /**
   * Backwards-compatible constructor without passengerFareType, egressReluctance, and buffers.
   */
  public DemandResponsiveExtData(
    @Nullable String paxAppId,
    @Nullable String userId,
    @Nullable String areaId,
    @Nullable String rideType,
    @Nullable Passengers passengers
  ) {
    this(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      null,
      DEFAULT_EGRESS_RELUCTANCE,
      DEFAULT_ACCESS_BUFFER_SECONDS,
      DEFAULT_EGRESS_BUFFER_SECONDS,
      null
    );
  }

  /**
   * PaxApp identifier for demand responsive transportation
   */
  @Nullable
  public String paxAppId() {
    return paxAppId;
  }

  /**
   * User identifier for demand responsive transportation
   */
  @Nullable
  public String userId() {
    return userId;
  }

  /**
   * Area identifier for demand responsive transportation
   */
  @Nullable
  public String areaId() {
    return areaId;
  }

  /**
   * Type of ride for demand responsive transportation
   */
  @Nullable
  public String rideType() {
    return rideType;
  }

  /**
   * Passenger information for demand responsive transportation
   */
  @Nullable
  public Passengers passengers() {
    return passengers;
  }

  /**
   * Optional passenger fare types for pricing calculation.
   * May be null or empty when not provided.
   */
  @Nullable
  public List<PassengerFareType> passengerFareType() {
    return passengerFareType;
  }

  /**
   * Reluctance multiplier applied to CAR-based egress generalized cost before RAPTOR routing.
   * A value of 1.0 means no inflation (default). Values greater than 1.0 make DRT egress paths
   * appear more expensive, preventing them from unfairly filtering out transit-only itineraries.
   * This compensates for the fact that real DRT travel times (applied during decoration) are
   * typically longer than plain CAR routing estimates used during RAPTOR.
   */
  public double egressReluctance() {
    return egressReluctance;
  }

  /**
   * Minimum buffer time (in seconds) added after DRT dropoff at a transit stop before the
   * passenger boards transit (access legs). Protects against missing the transit connection.
   */
  public int accessBufferSeconds() {
    return accessBufferSeconds;
  }

  /**
   * Minimum buffer time (in seconds) added after transit arrival before requesting DRT pickup
   * (egress legs). Protects against the DRT vehicle leaving before the passenger arrives.
   */
  public int egressBufferSeconds() {
    return egressBufferSeconds;
  }

  /**
   * Accept-Language header value to propagate to DRT service API calls.
   * Defaults to "en_US" if not set.
   */
  public String acceptLanguage() {
    return acceptLanguage;
  }

  /**
   * What the caller sent as {@code drt.finalLegs}. Ignored: the final legs (every DRT leg built
   * as walk, DRT, walk from the provider's estimate) are the only behaviour.
   *
   * @deprecated the final legs are always built; the input is accepted so older callers are not
   * refused, and goes in a later release.
   */
  @Deprecated
  public boolean finalLegs() {
    return finalLegs;
  }

  /**
   * The caller's request id (the quote's {@code X-Request-Id}), sent as {@link #REQUEST_ID_HEADER}
   * on every DRT provider call of this request. Null when the caller sent none or an invalid one.
   */
  @Nullable
  public String requestId() {
    return requestId;
  }

  /**
   * The IANA time zone of the request's area ({@code Europe/Madrid}), sent with the area as
   * {@link #AREA_TIMEZONE_HEADER} on every DRT provider call of this request. Null when the caller
   * sent none or an invalid one.
   */
  @Nullable
  public String areaTimezone() {
    return areaTimezone;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    DemandResponsiveExtData that = (DemandResponsiveExtData) o;
    return (
      Objects.equals(paxAppId, that.paxAppId) &&
      Objects.equals(userId, that.userId) &&
      Objects.equals(areaId, that.areaId) &&
      Objects.equals(rideType, that.rideType) &&
      Objects.equals(passengers, that.passengers) &&
      Objects.equals(passengerFareType, that.passengerFareType) &&
      Double.compare(egressReluctance, that.egressReluctance) == 0 &&
      accessBufferSeconds == that.accessBufferSeconds &&
      egressBufferSeconds == that.egressBufferSeconds &&
      finalLegs == that.finalLegs &&
      Objects.equals(acceptLanguage, that.acceptLanguage) &&
      Objects.equals(requestId, that.requestId) &&
      Objects.equals(areaTimezone, that.areaTimezone)
    );
  }

  @Override
  public int hashCode() {
    return Objects.hash(
      paxAppId,
      userId,
      areaId,
      rideType,
      passengers,
      passengerFareType,
      egressReluctance,
      accessBufferSeconds,
      egressBufferSeconds,
      acceptLanguage,
      finalLegs,
      requestId,
      areaTimezone
    );
  }

  @Override
  public String toString() {
    return (
      "DemandResponsiveExtData{" +
      "paxAppId='" +
      paxAppId +
      '\'' +
      "userId='" +
      userId +
      '\'' +
      ", areaId='" +
      areaId +
      '\'' +
      ", rideType='" +
      rideType +
      '\'' +
      ", passengers=" +
      passengers +
      ", passengerFareType=" +
      passengerFareType +
      ", egressReluctance=" +
      egressReluctance +
      ", accessBufferSeconds=" +
      accessBufferSeconds +
      ", egressBufferSeconds=" +
      egressBufferSeconds +
      ", acceptLanguage='" +
      acceptLanguage +
      '\'' +
      ", finalLegs=" +
      finalLegs +
      ", requestId='" +
      requestId +
      '\'' +
      ", areaTimezone='" +
      areaTimezone +
      '\'' +
      '}'
    );
  }

  /**
   * Builder for creating DemandResponsiveExtData instances
   */
  public static class Builder {

    private String paxAppId;
    private String userId;
    private String areaId;
    private String rideType;
    private Passengers passengers;
    private List<PassengerFareType> passengerFareType;
    private double egressReluctance = DEFAULT_EGRESS_RELUCTANCE;
    private int accessBufferSeconds = DEFAULT_ACCESS_BUFFER_SECONDS;
    private int egressBufferSeconds = DEFAULT_EGRESS_BUFFER_SECONDS;
    private String acceptLanguage;
    private boolean finalLegs;
    private String requestId;
    private String areaTimezone;

    public Builder paxAppId(String paxAppId) {
      this.paxAppId = paxAppId;
      return this;
    }

    public Builder userId(String userId) {
      this.userId = userId;
      return this;
    }

    public Builder areaId(String areaId) {
      this.areaId = areaId;
      return this;
    }

    public Builder rideType(String rideType) {
      this.rideType = rideType;
      return this;
    }

    public Builder passengers(Passengers passengers) {
      this.passengers = passengers;
      return this;
    }

    public Builder passengerFareType(List<PassengerFareType> passengerFareType) {
      this.passengerFareType = passengerFareType;
      return this;
    }

    public Builder egressReluctance(double egressReluctance) {
      this.egressReluctance = egressReluctance;
      return this;
    }

    public Builder accessBufferSeconds(int accessBufferSeconds) {
      this.accessBufferSeconds = accessBufferSeconds;
      return this;
    }

    public Builder egressBufferSeconds(int egressBufferSeconds) {
      this.egressBufferSeconds = egressBufferSeconds;
      return this;
    }

    public Builder acceptLanguage(String acceptLanguage) {
      this.acceptLanguage = acceptLanguage;
      return this;
    }

    public Builder finalLegs(boolean finalLegs) {
      this.finalLegs = finalLegs;
      return this;
    }

    public Builder requestId(String requestId) {
      this.requestId = requestId;
      return this;
    }

    public Builder areaTimezone(String areaTimezone) {
      this.areaTimezone = areaTimezone;
      return this;
    }

    public DemandResponsiveExtData build() {
      return new DemandResponsiveExtData(
        paxAppId,
        userId,
        areaId,
        rideType,
        passengers,
        passengerFareType,
        egressReluctance,
        accessBufferSeconds,
        egressBufferSeconds,
        acceptLanguage,
        finalLegs,
        requestId,
        areaTimezone
      );
    }
  }

  public static Builder builder() {
    return new Builder();
  }
}
