package org.opentripplanner.apis.transmodel.model.plan;

import graphql.Scalars;
import graphql.schema.GraphQLInputObjectType;
import graphql.schema.GraphQLNonNull;
import org.opentripplanner.apis.transmodel.model.framework.TransmodelScalars;

public class DRTInputType {

  public static final GraphQLInputObjectType PASSENGERS_INPUT_TYPE =
    GraphQLInputObjectType.newInputObject()
      .name("DRTPassengersInput")
      .description("Passenger information for a DRT ride.")
      .field(f ->
        f
          .name("regular")
          .description("Number of regular passengers.")
          .type(new GraphQLNonNull(Scalars.GraphQLInt))
      )
      .field(f ->
        f
          .name("wheelchair")
          .description("Number of wheelchair passengers.")
          .type(new GraphQLNonNull(Scalars.GraphQLInt))
      )
      .build();

  public static final GraphQLInputObjectType ACCESS_EGRESS_INPUT_TYPE =
    GraphQLInputObjectType.newInputObject()
      .name("DRTAccessEgressInput")
      .description(
        "How far OTP looks for transit stops from the origin and to the destination when the " +
        "access and egress mode is DRT, for this request. A field left out keeps the server's " +
        "configuration or OTP's default. A value can lower the server's limit for its mode but " +
        "never raise it: a value above the limit, a negative duration or a stop count below 1 " +
        "is rejected with an error."
      )
      .field(f ->
        f
          .name("maxWalkDuration")
          .description(
            "The longest walk to or from a stop (the WALK access/egress limit). At most the " +
            "server's limit for WALK."
          )
          .type(TransmodelScalars.DURATION_SCALAR)
      )
      .field(f ->
        f
          .name("maxDrtDuration")
          .description(
            "The longest DRT drive to or from a stop (the DRT access/egress limit). At most the " +
            "server's limit for DRT."
          )
          .type(TransmodelScalars.DURATION_SCALAR)
      )
      .field(f ->
        f
          .name("maxDrtStopCount")
          .description(
            "The most stops a DRT access or egress reaches. From 1 to the server's limit for DRT."
          )
          .type(Scalars.GraphQLInt)
      )
      .build();

  public static final GraphQLInputObjectType INPUT_TYPE = GraphQLInputObjectType.newInputObject()
    .name("DRTInput")
    .description("Input for DRT (Demand Responsive Transport) ride request.")
    .field(f ->
      f.name("areaId").description("Area ID for the DRT service.").type(Scalars.GraphQLString)
    )
    .field(f -> f.name("paxAppId").description("Passenger app ID.").type(Scalars.GraphQLString))
    .field(f ->
      f.name("userId").description("User ID for the DRT service.").type(Scalars.GraphQLString)
    )
    .field(f ->
      f.name("rideType").description("Type of ride requested.").type(Scalars.GraphQLString)
    )
    .field(f ->
      f
        .name("passengers")
        .description(
          "Passenger information for the DRT ride. Required: a request without it is a " +
          "validation error."
        )
        .type(new GraphQLNonNull(PASSENGERS_INPUT_TYPE))
    )
    .field(f ->
      f
        .name("egressReluctance")
        .description(
          "Reluctance multiplier applied to CAR-based egress generalized cost before RAPTOR routing. " +
          "A value of 1.0 (default) means no cost inflation. Values greater than 1.0 make DRT egress " +
          "paths appear more expensive, compensating for the fact that real DRT travel times are " +
          "typically longer than plain CAR routing estimates."
        )
        .type(Scalars.GraphQLFloat)
        .defaultValueLiteral(graphql.language.FloatValue.of(1.0))
    )
    .field(f ->
      f
        .name("accessEgress")
        .description(
          "How far OTP looks for stops by DRT and on foot for this request. Absent keeps the " +
          "server's configuration."
        )
        .type(ACCESS_EGRESS_INPUT_TYPE)
    )
    .build();
}
