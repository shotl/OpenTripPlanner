package org.opentripplanner.apis.gtfs.mapping.routerequest;

import static org.opentripplanner.apis.gtfs.mapping.routerequest.BicyclePreferencesMapper.setBicyclePreferences;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.CarPreferencesMapper.setCarPreferences;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.ModePreferencesMapper.setModes;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.ScooterPreferencesMapper.setScooterPreferences;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.TransitPreferencesMapper.setTransitPreferences;
import static org.opentripplanner.apis.gtfs.mapping.routerequest.WalkPreferencesMapper.setWalkPreferences;

import graphql.schema.DataFetchingEnvironment;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.opentripplanner.apis.gtfs.GraphQLRequestContext;
import org.opentripplanner.apis.gtfs.generated.GraphQLTypes;
import org.opentripplanner.apis.support.mapping.DrtAccessEgressMapper;
import org.opentripplanner.framework.graphql.GraphQLUtils;
import org.opentripplanner.model.GenericLocation;
import org.opentripplanner.routing.algorithm.filterchain.api.TransitGeneralizedCostFilterParams;
import org.opentripplanner.routing.api.request.DemandResponsiveExtData;
import org.opentripplanner.routing.api.request.PassengerFareType;
import org.opentripplanner.routing.api.request.Passengers;
import org.opentripplanner.routing.api.request.RouteRequest;
import org.opentripplanner.routing.api.request.framework.CostLinearFunction;
import org.opentripplanner.routing.api.request.preference.AccessEgressPreferences;
import org.opentripplanner.routing.api.request.preference.ItineraryFilterPreferences;
import org.opentripplanner.routing.api.request.preference.RoutingPreferences;
import org.opentripplanner.transit.model.framework.FeedScopedId;
import org.opentripplanner.utils.time.DurationUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RouteRequestMapper {

  private static final Logger LOG = LoggerFactory.getLogger(RouteRequestMapper.class);

  public static RouteRequest toRouteRequest(
    DataFetchingEnvironment environment,
    GraphQLRequestContext context
  ) {
    RouteRequest request = context.defaultRouteRequest();
    // the server's limits, before this request changes them
    var configuredAccessEgress = request.preferences().street().accessEgress();
    var args = new GraphQLTypes.GraphQLQueryTypePlanConnectionArgs(environment.getArguments());
    var dateTime = args.getGraphQLDateTime();
    if (dateTime.getGraphQLEarliestDeparture() != null) {
      request.setDateTime(args.getGraphQLDateTime().getGraphQLEarliestDeparture().toInstant());
    } else if (dateTime.getGraphQLLatestArrival() != null) {
      request.setDateTime(args.getGraphQLDateTime().getGraphQLLatestArrival().toInstant());
      request.setArriveBy(true);
    } else {
      request.setDateTime(Instant.now());
    }
    request.setFrom(parseGenericLocation(args.getGraphQLOrigin()));
    request.setTo(parseGenericLocation(args.getGraphQLDestination()));
    request.setLocale(GraphQLUtils.getLocale(environment, args.getGraphQLLocale()));
    request.setSearchWindow(
      args.getGraphQLSearchWindow() != null
        ? DurationUtils.requireNonNegativeMax2days(args.getGraphQLSearchWindow(), "searchWindow")
        : null
    );

    if (args.getGraphQLBefore() != null) {
      request.setPageCursorFromEncoded(args.getGraphQLBefore());
      if (args.getGraphQLLast() != null) {
        request.setNumItineraries(args.getGraphQLLast());
      }
    } else if (args.getGraphQLAfter() != null) {
      request.setPageCursorFromEncoded(args.getGraphQLAfter());
      if (args.getGraphQLFirst() != null) {
        request.setNumItineraries(args.getGraphQLFirst());
      }
    } else if (args.getGraphQLFirst() != null) {
      request.setNumItineraries(args.getGraphQLFirst());
    }

    request.withPreferences(preferences -> setPreferences(preferences, request, args, environment));

    setModes(request.journey(), args.getGraphQLModes(), environment);

    // sadly we need to use the raw collection because it is cast to the wrong type
    mapViaPoints(request, environment.getArgument("via"));

    setDrtInput(
      request,
      configuredAccessEgress,
      args.getGraphQLDrt(),
      drtRequestId(environment),
      drtAreaTimezone(environment)
    );

    return request;
  }

  /**
   * {@code drt.requestId}, read from the raw argument like {@code via}: the generated GraphQLTypes
   * of the DRT input are maintained by hand in this fork, and regenerating them would rewrite the
   * other DRT fields.
   */
  @Nullable
  static String drtRequestId(DataFetchingEnvironment environment) {
    return rawDrtString(environment, "requestId");
  }

  /** {@code drt.areaTimezone}, read from the raw argument like {@link #drtRequestId}. */
  @Nullable
  static String drtAreaTimezone(DataFetchingEnvironment environment) {
    return rawDrtString(environment, "areaTimezone");
  }

  @Nullable
  private static String rawDrtString(DataFetchingEnvironment environment, String field) {
    Map<String, Object> drt = environment.getArgument("drt");
    return drt != null && drt.get(field) instanceof String value ? value : null;
  }

  private static void setPreferences(
    RoutingPreferences.Builder prefs,
    RouteRequest request,
    GraphQLTypes.GraphQLQueryTypePlanConnectionArgs args,
    DataFetchingEnvironment environment
  ) {
    var preferenceArgs = args.getGraphQLPreferences();
    prefs.withItineraryFilter(filters ->
      setItineraryFilters(filters, args.getGraphQLItineraryFilter())
    );
    prefs.withTransit(transit -> {
      prefs.withTransfer(transfer -> setTransitPreferences(transit, transfer, args, environment));
    });
    setStreetPreferences(prefs, request, preferenceArgs.getGraphQLStreet(), environment);
    setAccessibilityPreferences(request, preferenceArgs.getGraphQLAccessibility());
  }

  private static void setItineraryFilters(
    ItineraryFilterPreferences.Builder filterPreferences,
    GraphQLTypes.GraphQLPlanItineraryFilterInput filters
  ) {
    if (filters.getGraphQLItineraryFilterDebugProfile() != null) {
      filterPreferences.withDebug(
        ItineraryFilterDebugProfileMapper.map(filters.getGraphQLItineraryFilterDebugProfile())
      );
    }
    if (filters.getGraphQLGroupSimilarityKeepOne() != null) {
      filterPreferences.withGroupSimilarityKeepOne(filters.getGraphQLGroupSimilarityKeepOne());
    }
    if (filters.getGraphQLGroupSimilarityKeepThree() != null) {
      filterPreferences.withGroupSimilarityKeepThree(filters.getGraphQLGroupSimilarityKeepThree());
    }
    if (filters.getGraphQLGroupedOtherThanSameLegsMaxCostMultiplier() != null) {
      filterPreferences.withGroupedOtherThanSameLegsMaxCostMultiplier(
        filters.getGraphQLGroupedOtherThanSameLegsMaxCostMultiplier()
      );
    }
    var minTransitDuration = filters.getGraphQLMinTransitDuration();
    if (minTransitDuration != null) {
      // zero turns the filter off (spec intermodal-fixes F6)
      filterPreferences.withMinTransitDuration(
        minTransitDuration.isZero() ? null : minTransitDuration
      );
    }
    var transitCostLimit = filters.getGraphQLTransitCostLimit();
    if (isSet(transitCostLimit)) {
      var relax = transitCostLimit.getGraphQLIntervalRelaxFactor() != null
        ? transitCostLimit.getGraphQLIntervalRelaxFactor()
        : filterPreferences.original().transitGeneralizedCostLimit().intervalRelaxFactor();
      filterPreferences.withTransitGeneralizedCostLimit(
        new TransitGeneralizedCostFilterParams(costLimit(transitCostLimit), relax)
      );
    }
    var transitVsDirectCostLimit = filters.getGraphQLTransitVsDirectCostLimit();
    if (isSet(transitVsDirectCostLimit)) {
      filterPreferences.withRemoveTransitWithHigherCostThanBestOnStreetOnly(
        costLimit(transitVsDirectCostLimit)
      );
    }
  }

  /** The generated types build an empty input when the argument is absent. */
  private static boolean isSet(@Nullable GraphQLTypes.GraphQLPlanCostLimitInput limit) {
    return limit != null && limit.getGraphQLConstant() != null && limit.getGraphQLFactor() != null;
  }

  private static CostLinearFunction costLimit(GraphQLTypes.GraphQLPlanCostLimitInput limit) {
    return CostLinearFunction.of(limit.getGraphQLConstant(), limit.getGraphQLFactor());
  }

  private static void setStreetPreferences(
    RoutingPreferences.Builder preferences,
    RouteRequest request,
    GraphQLTypes.GraphQLPlanStreetPreferencesInput args,
    DataFetchingEnvironment environment
  ) {
    setRentalAvailabilityPreferences(preferences, request);

    if (args == null) {
      return;
    }

    preferences.withBike(bicycle ->
      setBicyclePreferences(bicycle, args.getGraphQLBicycle(), environment)
    );
    preferences.withCar(car -> setCarPreferences(car, args.getGraphQLCar(), environment));
    preferences.withScooter(scooter -> setScooterPreferences(scooter, args.getGraphQLScooter()));
    preferences.withWalk(walk -> setWalkPreferences(walk, args.getGraphQLWalk()));
  }

  private static void setRentalAvailabilityPreferences(
    RoutingPreferences.Builder preferences,
    RouteRequest request
  ) {
    preferences.withBike(bike ->
      bike.withRental(rental -> rental.withUseAvailabilityInformation(request.isTripPlannedForNow())
      )
    );
    preferences.withCar(car ->
      car.withRental(rental -> rental.withUseAvailabilityInformation(request.isTripPlannedForNow()))
    );
    preferences.withScooter(scooter ->
      scooter.withRental(rental ->
        rental.withUseAvailabilityInformation(request.isTripPlannedForNow())
      )
    );
  }

  private static void setAccessibilityPreferences(
    RouteRequest request,
    GraphQLTypes.GraphQLAccessibilityPreferencesInput preferenceArgs
  ) {
    if (preferenceArgs != null && preferenceArgs.getGraphQLWheelchair() != null) {
      request.setWheelchair(preferenceArgs.getGraphQLWheelchair().getGraphQLEnabled());
    }
  }

  private static GenericLocation parseGenericLocation(
    GraphQLTypes.GraphQLPlanLabeledLocationInput locationInput
  ) {
    var stopLocation = locationInput.getGraphQLLocation().getGraphQLStopLocation();
    if (stopLocation.getGraphQLStopLocationId() != null) {
      var stopId = stopLocation.getGraphQLStopLocationId();
      if (FeedScopedId.isValidString(stopId)) {
        return new GenericLocation(
          locationInput.getGraphQLLabel(),
          FeedScopedId.parse(stopId),
          null,
          null
        );
      } else {
        throw new IllegalArgumentException("Stop id %s is not of valid format.".formatted(stopId));
      }
    }

    var coordinate = locationInput.getGraphQLLocation().getGraphQLCoordinate();
    return new GenericLocation(
      locationInput.getGraphQLLabel(),
      null,
      coordinate.getGraphQLLatitude(),
      coordinate.getGraphQLLongitude()
    );
  }

  static void mapViaPoints(RouteRequest request, List<Map<String, Map<String, Object>>> via) {
    request.setViaLocations(ViaLocationMapper.mapToViaLocations(via));
  }

  private static void setDrtInput(
    RouteRequest request,
    AccessEgressPreferences configuredAccessEgress,
    GraphQLTypes.GraphQLDrtInput drtInput,
    @Nullable String requestId,
    @Nullable String areaTimezone
  ) {
    if (drtInput == null) {
      return;
    }
    var accessEgress = drtInput.getGraphQLAccessEgress();
    if (accessEgress != null) {
      DrtAccessEgressMapper.map(
        request,
        configuredAccessEgress,
        accessEgress.getGraphQLMaxWalkDuration(),
        accessEgress.getGraphQLMaxDrtDuration(),
        accessEgress.getGraphQLMaxDrtStopCount()
      );
    }
    // Check if drtInput has meaningful data (not just an empty object from the code generator)
    if (!hasDrtData(drtInput)) {
      return;
    }

    var passengers = drtInput.getGraphQLPassengers();
    var fareTypeInputs = drtInput.getGraphQLPassengerFareType();
    List<PassengerFareType> passengerFareTypes = null;
    if (fareTypeInputs != null && !fareTypeInputs.isEmpty()) {
      passengerFareTypes = fareTypeInputs
        .stream()
        .map(ft -> new PassengerFareType(ft.getGraphQLType(), ft.getGraphQLCount()))
        .collect(java.util.stream.Collectors.toList());
    }
    double egressReluctance = drtInput.getGraphQLEgressReluctance() != null
      ? drtInput.getGraphQLEgressReluctance()
      : DemandResponsiveExtData.DEFAULT_EGRESS_RELUCTANCE;
    int accessBufferSeconds = drtInput.getGraphQLAccessBufferSeconds() != null
      ? drtInput.getGraphQLAccessBufferSeconds()
      : DemandResponsiveExtData.DEFAULT_ACCESS_BUFFER_SECONDS;
    int egressBufferSeconds = drtInput.getGraphQLEgressBufferSeconds() != null
      ? drtInput.getGraphQLEgressBufferSeconds()
      : DemandResponsiveExtData.DEFAULT_EGRESS_BUFFER_SECONDS;
    var extData = new DemandResponsiveExtData(
      drtInput.getGraphQLPaxAppId(),
      drtInput.getGraphQLUserId(),
      drtInput.getGraphQLAreaId(),
      drtInput.getGraphQLRideType(),
      passengers != null
        ? new Passengers(passengers.getGraphQLRegular(), passengers.getGraphQLWheelchair())
        : null,
      passengerFareTypes,
      egressReluctance,
      accessBufferSeconds,
      egressBufferSeconds,
      request.locale() != null ? request.locale().toLanguageTag() : null,
      Boolean.TRUE.equals(drtInput.getGraphQLFinalLegs()),
      requestId,
      areaTimezone
    );
    LOG.info("[DRT] GraphQL DRT input parsed: {}", extData);
    request.setDemandResponsiveExtData(extData);
  }

  /**
   * Check if the DRT input has any meaningful data. The GraphQL code generator may create
   * an empty object even when no drt input was provided in the query.
   */
  private static boolean hasDrtData(GraphQLTypes.GraphQLDrtInput drtInput) {
    return (
      drtInput.getGraphQLPaxAppId() != null ||
      drtInput.getGraphQLUserId() != null ||
      drtInput.getGraphQLAreaId() != null ||
      drtInput.getGraphQLRideType() != null ||
      drtInput.getGraphQLPassengers() != null ||
      drtInput.getGraphQLEgressReluctance() != null
    );
  }
}
