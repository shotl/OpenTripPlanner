package org.opentripplanner.apis.gtfs.datafetchers;

import static org.opentripplanner.apis.gtfs.GraphQLUtils.toGraphQL;

import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import org.opentripplanner.apis.gtfs.generated.GraphQLDataFetchers;
import org.opentripplanner.apis.gtfs.generated.GraphQLTypes;
import org.opentripplanner.apis.support.mapping.PlannerErrorMapper;
import org.opentripplanner.routing.api.response.RoutingError;

public class RoutingErrorImpl implements GraphQLDataFetchers.GraphQLRoutingError {

  @Override
  public DataFetcher<GraphQLTypes.GraphQLRoutingErrorCode> code() {
    return environment -> toGraphQL(getSource(environment).code);
  }

  @Override
  public DataFetcher<String> description() {
    return environment -> {
      var error = getSource(environment);
      return error.description != null
        ? error.description
        : PlannerErrorMapper.mapMessage(error).message.get(environment.getLocale());
    };
  }

  @Override
  public DataFetcher<GraphQLTypes.GraphQLInputField> inputField() {
    return environment -> toGraphQL(getSource(environment).inputField);
  }

  private RoutingError getSource(DataFetchingEnvironment environment) {
    return environment.getSource();
  }
}
