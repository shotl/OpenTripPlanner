package org.opentripplanner.apis.gtfs;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import graphql.ErrorType;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.opentripplanner._support.time.ZoneIds;
import org.opentripplanner.apis.support.graphql.injectdoc.ApiDocumentationProfile;
import org.opentripplanner.apis.transmodel.TransmodelGraphQLSchema;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.TransitTuningParameters;
import org.opentripplanner.routing.api.request.RouteRequest;

/**
 * A DRT input without its passengers is refused by GraphQL validation, before any mapping (it
 * used to fail with a NullPointerException in the mapper). No passenger count is defaulted.
 */
class DrtPassengersValidationTest {

  private static final String GTFS_QUERY =
    """
    {
      planConnection(
        origin: { location: { coordinate: { latitude: 41.38, longitude: 2.17 } } }
        destination: { location: { coordinate: { latitude: 41.40, longitude: 2.18 } } }
        drt: { areaId: "area-1", userId: "user-1" %s }
      ) { edges { node { start } } }
    }
    """;

  private static final String TRANSMODEL_QUERY =
    """
    {
      trip(
        from: { coordinates: { latitude: 41.38, longitude: 2.17 } }
        to: { coordinates: { latitude: 41.40, longitude: 2.18 } }
        drt: { areaId: "area-1", userId: "user-1" %s }
      ) { tripPatterns { duration } }
    }
    """;

  private static ExecutionResult gtfs(String passengers) {
    var schema = SchemaFactory.createSchemaWithDefaultInjection(new RouteRequest());
    return GraphQL.newGraphQL(schema).build().execute(GTFS_QUERY.formatted(passengers));
  }

  private static ExecutionResult transmodel(String passengers) {
    var schema = TransmodelGraphQLSchema.create(
      new RouteRequest(),
      ZoneIds.OSLO,
      ApiDocumentationProfile.DEFAULT,
      TransitTuningParameters.FOR_TEST
    );
    return GraphQL.newGraphQL(schema).build().execute(TRANSMODEL_QUERY.formatted(passengers));
  }

  /** As rides sends it: the drt input as a variable. */
  private static ExecutionResult gtfsWithVariable(Map<String, Object> drt) {
    var schema = SchemaFactory.createSchemaWithDefaultInjection(new RouteRequest());
    var query =
      """
      query ($drt: DRTInput) {
        planConnection(
          origin: { location: { coordinate: { latitude: 41.38, longitude: 2.17 } } }
          destination: { location: { coordinate: { latitude: 41.40, longitude: 2.18 } } }
          drt: $drt
        ) { edges { node { start } } }
      }
      """;
    return GraphQL.newGraphQL(schema)
      .build()
      .execute(ExecutionInput.newExecutionInput(query).variables(Map.of("drt", drt)).build());
  }

  /** Refused before execution: every error is classified as a validation error. */
  private static boolean isValidationError(ExecutionResult result) {
    return (
      !result.getErrors().isEmpty() &&
      result.getErrors().stream().allMatch(e -> e.getErrorType() == ErrorType.ValidationError)
    );
  }

  @Test
  void aDrtInputWithoutPassengersIsAValidationError() {
    assertTrue(isValidationError(gtfs("")));
    assertTrue(isValidationError(transmodel("")));
  }

  @Test
  void passengersWithoutACountAreAValidationError() {
    assertTrue(isValidationError(gtfs(", passengers: { regular: 1 }")));
    assertTrue(isValidationError(gtfs(", passengers: { wheelchair: 0 }")));
    assertTrue(isValidationError(transmodel(", passengers: { regular: 1 }")));
    assertTrue(isValidationError(transmodel(", passengers: { wheelchair: 0 }")));
  }

  @Test
  void aDrtVariableWithoutPassengersIsAValidationError() {
    assertTrue(isValidationError(gtfsWithVariable(Map.of("areaId", "area-1"))));
    assertTrue(
      isValidationError(
        gtfsWithVariable(Map.of("areaId", "area-1", "passengers", Map.of("regular", 1)))
      )
    );
    assertFalse(
      isValidationError(
        gtfsWithVariable(
          Map.of("areaId", "area-1", "passengers", Map.of("regular", 1, "wheelchair", 0))
        )
      )
    );
  }

  @Test
  void completePassengersPassValidation() {
    // Validation passes; execution then fails for want of a server context, which is not a
    // validation error.
    assertFalse(isValidationError(gtfs(", passengers: { regular: 1, wheelchair: 0 }")));
    assertFalse(isValidationError(transmodel(", passengers: { regular: 1, wheelchair: 0 }")));
  }
}
