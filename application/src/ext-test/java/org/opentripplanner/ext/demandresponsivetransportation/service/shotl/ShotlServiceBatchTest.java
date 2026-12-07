package org.opentripplanner.ext.demandresponsivetransportation.service.shotl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.opentripplanner.ext.demandresponsivetransportation.DrtEstimateFailedException;
import org.opentripplanner.ext.demandresponsivetransportation.DrtEstimateFailure;
import org.opentripplanner.ext.demandresponsivetransportation.DrtEstimateItem;
import org.opentripplanner.ext.demandresponsivetransportation.DrtRequestContext;
import org.opentripplanner.framework.geometry.WgsCoordinate;
import org.opentripplanner.framework.io.OtpHttpClientFactory;
import org.opentripplanner.framework.json.ObjectMappers;
import org.opentripplanner.routing.api.request.PassengerFareType;
import org.slf4j.LoggerFactory;

/**
 * The batch call to Shotl rides against a local HTTP stub: one request per batch, results mapped
 * back by key, a 404 falling back to single calls, and a failed request (refused or technical)
 * told apart from a refused leg (spec intermodal-fixes F7).
 */
class ShotlServiceBatchTest {

  private static final ObjectMapper MAPPER = ObjectMappers.ignoringExtraFields();
  private static final Instant AT = Instant.ofEpochSecond(1_760_000_000L);

  private HttpServer server;
  private final AtomicInteger batchCalls = new AtomicInteger();
  private final AtomicInteger singleCalls = new AtomicInteger();
  private final AtomicReference<JsonNode> lastBatch = new AtomicReference<>();
  private final List<String> batchRequestIds = new CopyOnWriteArrayList<>();
  private final List<String> singleRequestIds = new CopyOnWriteArrayList<>();
  private final List<String> batchAreaTimezones = new CopyOnWriteArrayList<>();
  private final List<String> singleAreaTimezones = new CopyOnWriteArrayList<>();
  private int singleStatus = 200;
  private String singleBody = null;

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  private ShotlService start(int batchStatus, String batchBody) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v3/drt/time-estimations/batch", exchange -> {
      batchCalls.incrementAndGet();
      batchRequestIds.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Request-Id")));
      batchAreaTimezones.add(
        String.valueOf(exchange.getRequestHeaders().getFirst("X-Area-Timezone"))
      );
      lastBatch.set(MAPPER.readTree(exchange.getRequestBody()));
      var bytes = batchBody.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(batchStatus, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.createContext("/v3/drt/time-estimations", exchange -> {
      if (exchange.getRequestURI().getPath().endsWith("/batch")) {
        return;
      }
      singleCalls.incrementAndGet();
      singleRequestIds.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Request-Id")));
      singleAreaTimezones.add(
        String.valueOf(exchange.getRequestHeaders().getFirst("X-Area-Timezone"))
      );
      var bytes =
        (singleBody != null
            ? singleBody
            : "{\"success\":true,\"data\":" + estimate("single") + "}").getBytes(
            StandardCharsets.UTF_8
          );
      exchange.sendResponseHeaders(singleStatus, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
    var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    var client = new OtpHttpClientFactory().create(LoggerFactory.getLogger(getClass()));
    return new ShotlService(base, "v3/drt/time-estimations", client);
  }

  private static String estimate(String id) {
    return (
      "{\"id\":\"" +
      id +
      "\",\"status\":\"DRAFT\",\"desired_pickup_location\":{\"latitude\":41.38,\"longitude\":2.17}," +
      "\"desired_dropoff_location\":{\"latitude\":41.40,\"longitude\":2.18}," +
      "\"user_expected_pickup_time\":1760000300,\"user_expected_dropoff_time\":1760000900," +
      "\"passengers\":{\"regular\":1,\"wheelchair\":0},\"shotl_duration_seconds\":600}"
    );
  }

  private static List<DrtEstimateItem> items(int n) {
    return java.util.stream.IntStream.range(0, n)
      .mapToObj(i ->
        new DrtEstimateItem(
          new WgsCoordinate(41.38, 2.17),
          new WgsCoordinate(41.40 + i / 1000.0, 2.18),
          AT
        )
      )
      .toList();
  }

  private static List<ShotlArrivalEstimateResponse> batch(ShotlService s, int n) {
    return batch(s, n, "quote-1", "Europe/Madrid");
  }

  private static List<ShotlArrivalEstimateResponse> batch(ShotlService s, int n, String requestId) {
    return batch(s, n, requestId, null);
  }

  private static List<ShotlArrivalEstimateResponse> batch(
    ShotlService s,
    int n,
    String requestId,
    String areaTimezone
  ) {
    return s.arrivalTimesBatch(
      "app-1",
      "area-1",
      "user-1",
      "RIDE_NOW",
      1,
      0,
      DrtRequestContext.ACCESS_SHIFTING,
      List.of(new PassengerFareType("REGULAR", 1)),
      true,
      "es",
      requestId,
      areaTimezone,
      items(n)
    );
  }

  private static ShotlArrivalEstimateResponse single(ShotlService s, String requestId) {
    return single(s, requestId, null);
  }

  private static ShotlArrivalEstimateResponse single(
    ShotlService s,
    String requestId,
    String areaTimezone
  ) {
    return s.arrivalTimes(
      "app-1",
      "area-1",
      "user-1",
      "RIDE_NOW",
      new WgsCoordinate(41.38, 2.17),
      new WgsCoordinate(41.40, 2.18),
      1,
      0,
      AT,
      DrtRequestContext.DIRECT_SHIFTING,
      List.of(),
      true,
      "es",
      requestId,
      areaTimezone
    );
  }

  @Test
  void sendsOneCallAndMapsTheResultsBackByKey() throws IOException {
    var body =
      "{\"success\":true,\"data\":{\"results\":[" +
      "{\"key\":\"2\",\"success\":true,\"data\":" +
      estimate("e2") +
      "}," +
      "{\"key\":\"0\",\"success\":true,\"data\":" +
      estimate("e0") +
      "}," +
      "{\"key\":\"1\",\"success\":false,\"reason\":{\"code\":\"overbooking\",\"message\":\"full\"}}]}}";
    var service = start(200, body);

    var answers = batch(service, 3);

    assertEquals(1, batchCalls.get());
    assertEquals(0, singleCalls.get());
    assertEquals(3, answers.size());
    assertEquals("e0", answers.get(0).id());
    assertNull(answers.get(1), "a rejected leg has no estimate");
    assertEquals("e2", answers.get(2).id());
    var sent = lastBatch.get();
    assertEquals("area-1", sent.get("area_id").asText());
    assertTrue(sent.get("pickup_shift").asBoolean());
    assertEquals("REGULAR", sent.get("passenger_fare_type").get(0).get("type").asText());
    assertEquals(3, sent.get("items").size());
    assertEquals("1", sent.get("items").get(1).get("key").asText());
    assertEquals(AT.getEpochSecond(), sent.get("items").get(1).get("desired_pickup_time").asLong());
  }

  @Test
  void asksAnAccessTimedToItsTrainByItsDropoffTime() throws IOException {
    var service = start(200, "{\"success\":true,\"data\":{\"results\":[]}}");
    var from = new WgsCoordinate(41.38, 2.17);
    var to = new WgsCoordinate(41.40, 2.18);

    service.arrivalTimesBatch(
      "app-1",
      "area-1",
      "user-1",
      "RIDE_NOW",
      1,
      0,
      DrtRequestContext.LEG_DECORATING,
      List.of(),
      true,
      "es",
      null,
      null,
      List.of(DrtEstimateItem.byDropoff(from, to, AT), new DrtEstimateItem(from, to, AT))
    );

    var items = lastBatch.get().get("items");
    assertEquals(AT.getEpochSecond(), items.get(0).get("desired_dropoff_time").asLong());
    assertFalse(items.get(0).has("desired_pickup_time"), "never both times on one item");
    assertEquals(AT.getEpochSecond(), items.get(1).get("desired_pickup_time").asLong());
    assertFalse(items.get(1).has("desired_dropoff_time"));
  }

  @Test
  void fallsBackToSingleCallsWhenRidesHasNoBatchRoute() throws IOException {
    var service = start(404, "{\"error\":\"not found\"}");

    var answers = batch(service, 3);
    var again = batch(service, 2);

    assertEquals(1, batchCalls.get(), "a second batch goes leg by leg without asking again");
    assertEquals(5, singleCalls.get());
    assertEquals(3, answers.size());
    assertNotNull(answers.get(0));
    assertEquals(2, again.size());
    assertEquals(List.of("quote-1"), batchRequestIds);
    assertEquals(5, singleRequestIds.size());
    singleRequestIds.forEach(id -> assertEquals("quote-1", id, "leg by leg keeps the id"));
    assertEquals(List.of("area-1=Europe/Madrid"), batchAreaTimezones);
    assertEquals(5, singleAreaTimezones.size());
    singleAreaTimezones.forEach(zone ->
      assertEquals("area-1=Europe/Madrid", zone, "leg by leg keeps the zone")
    );
  }

  @Test
  void sendsTheAreaTimezoneOnTheBatchCall() throws IOException {
    var service = start(200, "{\"success\":true,\"data\":{\"results\":[]}}");

    batch(service, 2, "quote-1", "America/Argentina/Buenos_Aires");

    assertEquals(List.of("area-1=America/Argentina/Buenos_Aires"), batchAreaTimezones);
  }

  @Test
  void sendsNoAreaTimezoneOnTheBatchCallWithoutOne() throws IOException {
    var service = start(200, "{\"success\":true,\"data\":{\"results\":[]}}");

    batch(service, 2, "quote-1", null);

    assertEquals(List.of("null"), batchAreaTimezones, "no X-Area-Timezone header");
  }

  @Test
  void sendsTheAreaTimezoneOnASingleCallAndNoneWithoutOne() throws IOException {
    var service = start(200, "{}");

    assertNotNull(single(service, "quote-2", "Europe/Rome"));
    assertNotNull(single(service, "quote-2", null));

    assertEquals(List.of("area-1=Europe/Rome", "null"), singleAreaTimezones);
  }

  @Test
  void theAreaTimezoneHeaderNeedsAnAreaAndAValidZone() {
    assertEquals(
      "area-1=Europe/Madrid",
      ShotlService.headers("app-1", "es", null, "area-1", "Europe/Madrid").get("X-Area-Timezone")
    );
    assertNull(
      ShotlService.headers("app-1", "es", null, null, "Europe/Madrid").get("X-Area-Timezone")
    );
    assertNull(
      ShotlService.headers("app-1", "es", null, "a=b", "Europe/Madrid").get("X-Area-Timezone")
    );
    assertNull(
      ShotlService.headers("app-1", "es", null, "area-1", "+01:00").get("X-Area-Timezone")
    );
    assertEquals(3, ShotlService.headers("app-1", "es", null, "area-1", null).size());
  }

  @Test
  void sendsTheRequestIdOnTheBatchCall() throws IOException {
    var service = start(200, "{\"success\":true,\"data\":{\"results\":[]}}");

    batch(service, 2, "quote-1:a_b.c-d");

    assertEquals(List.of("quote-1:a_b.c-d"), batchRequestIds);
  }

  @Test
  void sendsNoRequestIdOnTheBatchCallWithoutOne() throws IOException {
    var service = start(200, "{\"success\":true,\"data\":{\"results\":[]}}");

    batch(service, 2, null);

    assertEquals(List.of("null"), batchRequestIds, "no X-Request-Id header");
  }

  @Test
  void sendsTheRequestIdOnASingleCallAndNoneWithoutOne() throws IOException {
    var service = start(200, "{}");

    assertNotNull(single(service, "quote-2"));
    assertNotNull(single(service, null));

    assertEquals(List.of("quote-2", "null"), singleRequestIds);
  }

  /** F7: a batch answering 500 is a technical failure, and every leg of it has no estimate. */
  @Test
  void aFailedBatchIsATechnicalFailureWithEveryLegEmpty() throws IOException {
    var service = start(500, "{\"error\":\"boom\"}");

    var failed = assertThrows(DrtEstimateFailedException.class, () -> batch(service, 3));

    assertEquals(1, batchCalls.get());
    assertEquals(0, singleCalls.get(), "no retry leg by leg");
    assertEquals(DrtEstimateFailure.technical(), failed.failure());
    assertEquals(3, failed.partial().size());
    failed.partial().forEach(a -> assertNull(a));
  }

  /**
   * F7: rides answers an unknown user with a 404 and its code: the request is refused with that
   * code, and batches stay on.
   */
  @Test
  void anUnknownUserRefusesTheRequestWithRidesCodeAndKeepsBatchesOn() throws IOException {
    var service = start(
      404,
      "{\"error\":{\"message\":\"user not found\",\"code\":\"resource-not-found\"}}"
    );

    var failed = assertThrows(DrtEstimateFailedException.class, () -> batch(service, 3));
    assertThrows(DrtEstimateFailedException.class, () -> batch(service, 2));

    assertEquals(2, batchCalls.get(), "an unknown user does not switch batches off");
    assertEquals(0, singleCalls.get());
    assertEquals(new DrtEstimateFailure(true, "resource-not-found"), failed.failure());
    failed.partial().forEach(a -> assertNull(a));
  }

  /** F7: a whole batch refused with a reason (HTTP 200) is a refusal of the request. */
  @Test
  void aBatchRefusedWithAReasonRefusesTheRequest() throws IOException {
    var service = start(
      200,
      "{\"success\":false,\"reason\":{\"code\":\"area-not-providing-service\",\"message\":\"x\"}}"
    );

    var failed = assertThrows(DrtEstimateFailedException.class, () -> batch(service, 2));

    assertEquals(new DrtEstimateFailure(true, "area-not-providing-service"), failed.failure());
  }

  /** F7: one refused item in a 200 batch is no failure: that leg just has no estimate. */
  @Test
  void oneRefusedItemIsNoFailure() throws IOException {
    var service = start(
      200,
      "{\"success\":true,\"data\":{\"results\":[" +
      "{\"key\":\"0\",\"success\":false,\"reason\":{\"code\":\"no-online-vehicles-available\"}}," +
      "{\"key\":\"1\",\"success\":true,\"data\":" +
      estimate("e1") +
      "}]}}"
    );

    var answers = batch(service, 2);

    assertNull(answers.get(0));
    assertEquals("e1", answers.get(1).id());
  }

  /** F7 on the single route: a 4xx refuses the request, a refused leg is null, a 5xx technical. */
  @Test
  void aSingleCallTellsARefusedRequestFromARefusedLegAndATechnicalFailure() throws IOException {
    var service = start(200, "{}");

    singleStatus = 404;
    singleBody = "{\"error\":{\"code\":\"user-not-found\",\"message\":\"x\",\"tag\":\"t\"}}";
    var refused = assertThrows(DrtEstimateFailedException.class, () -> single(service, null));
    assertEquals(new DrtEstimateFailure(true, "user-not-found"), refused.failure());

    singleStatus = 200;
    singleBody = "{\"success\":false,\"reason\":{\"code\":\"desired-ride-out-of-hours\"}}";
    assertNull(single(service, null), "a refused leg is no failure");

    singleStatus = 503;
    singleBody = "unavailable";
    var technical = assertThrows(DrtEstimateFailedException.class, () -> single(service, null));
    assertEquals(DrtEstimateFailure.technical(), technical.failure());

    singleStatus = 400;
    singleBody = "not json";
    var unreadable = assertThrows(DrtEstimateFailedException.class, () -> single(service, null));
    assertEquals(DrtEstimateFailure.technical(), unreadable.failure(), "no code to report");
  }

  @Test
  void readsRidesReasonCodeFromTheBodyOfAFailedCall() {
    assertEquals(
      "resource-not-found",
      ShotlService.reasonCodeOf(
        new RuntimeException(
          "HTTP request failed with status code 404: {\"error\":{\"code\":\"resource-not-found\"}}"
        )
      )
    );
    assertEquals(
      "bad-request",
      ShotlService.reasonCodeOf(
        new RuntimeException("with status code 400: {\"reason\":{\"code\":\"bad-request\"}}")
      )
    );
    assertNull(ShotlService.reasonCodeOf(new RuntimeException("with status code 400: <html>")));
    assertNull(ShotlService.reasonCodeOf(new RuntimeException("connection refused")));
  }

  @Test
  void tellsAMissingRouteFromRidesOwnNotFound() {
    assertTrue(
      ShotlService.routeMissing(
        new RuntimeException("HTTP request failed with status code 404: {\"error\":\"not found\"}")
      )
    );
    assertTrue(ShotlService.routeMissing(new RuntimeException("with status code 405: x")));
    assertFalse(
      ShotlService.routeMissing(
        new RuntimeException("with status code 404: {\"error\":{\"code\":\"resource-not-found\"}}")
      )
    );
    assertFalse(ShotlService.routeMissing(new RuntimeException("with status code 500: x")));
  }

  @Test
  void readsTheStatusOfAFailedCallFromItsMessage() {
    assertEquals(
      404,
      ShotlService.statusOf(new RuntimeException("HTTP request failed with status code 404: x"))
    );
    assertEquals(0, ShotlService.statusOf(new RuntimeException("connection refused")));
  }
}
