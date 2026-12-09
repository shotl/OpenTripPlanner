package org.opentripplanner.standalone.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.opentripplanner.model.calendar.CalendarServiceData;
import org.opentripplanner.model.calendar.impl.CalendarServiceImpl;
import org.opentripplanner.transit.model.framework.FeedScopedId;

/** Spec intermodal-fixes F11: each feed's service end, and the graph's. */
class FeedServiceEndMetricsTest {

  private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

  private static FeedServiceEndMetrics metrics() {
    var data = new CalendarServiceData();
    data.putServiceDatesForServiceId(
      new FeedScopedId("rodalies", "weekdays"),
      List.of(LocalDate.of(2026, 12, 30), LocalDate.of(2027, 1, 2))
    );
    data.putServiceDatesForServiceId(
      new FeedScopedId("rodalies", "weekends"),
      List.of(LocalDate.of(2026, 12, 31))
    );
    data.putServiceDatesForServiceId(
      new FeedScopedId("tmb", "all"),
      List.of(LocalDate.of(2027, 3, 31), LocalDate.of(2027, 1, 15))
    );
    return new FeedServiceEndMetrics(new CalendarServiceImpl(data), MADRID);
  }

  @Test
  void eachFeedEndsOnItsLastServiceDate() {
    assertEquals(
      Map.of("rodalies", LocalDate.of(2027, 1, 2), "tmb", LocalDate.of(2027, 3, 31)),
      metrics().lastServiceDateByFeed()
    );
    assertEquals(LocalDate.of(2027, 3, 31), metrics().graphLastServiceDate().orElseThrow());
  }

  @Test
  void aServiceDayEndsAtTheStartOfTheNextInTheGraphsTimeZone() {
    assertEquals(
      ZonedDateTime.of(2027, 1, 3, 0, 0, 0, 0, MADRID).toEpochSecond(),
      FeedServiceEndMetrics.endOfServiceDaySeconds(LocalDate.of(2027, 1, 2), MADRID)
    );
  }

  @Test
  void exposesAGaugePerFeedAndOneForTheGraph() {
    var registry = new SimpleMeterRegistry();

    metrics().bindTo(registry);

    assertEquals(
      FeedServiceEndMetrics.endOfServiceDaySeconds(LocalDate.of(2027, 1, 2), MADRID),
      registry.get(FeedServiceEndMetrics.FEED_GAUGE).tag("feed", "rodalies").gauge().value()
    );
    assertEquals(
      FeedServiceEndMetrics.endOfServiceDaySeconds(LocalDate.of(2027, 3, 31), MADRID),
      registry.get(FeedServiceEndMetrics.FEED_GAUGE).tag("feed", "tmb").gauge().value()
    );
    assertEquals(
      FeedServiceEndMetrics.endOfServiceDaySeconds(LocalDate.of(2027, 3, 31), MADRID),
      registry.get(FeedServiceEndMetrics.GRAPH_GAUGE).gauge().value()
    );
  }

  @Test
  void aGraphWithoutServiceExposesNothing() {
    var registry = new SimpleMeterRegistry();

    new FeedServiceEndMetrics(new CalendarServiceImpl(new CalendarServiceData()), MADRID).bindTo(
      registry
    );

    assertTrue(registry.getMeters().isEmpty());
  }
}
