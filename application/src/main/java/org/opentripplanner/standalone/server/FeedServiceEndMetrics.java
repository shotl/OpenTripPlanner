package org.opentripplanner.standalone.server;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.opentripplanner.model.calendar.CalendarService;
import org.opentripplanner.utils.time.ServiceDateUtils;

/**
 * When each feed's service ends in the graph, and when the graph's ends (spec intermodal-fixes
 * F11), on the actuator's Prometheus endpoint, so an alert can fire before a feed runs out:
 * <ul>
 *   <li>{@code otp_drt_feed_service_end_seconds{feed}}: the end of the feed's last service day;</li>
 *   <li>{@code otp_drt_graph_service_end_seconds}: the end of the graph's last service day.</li>
 * </ul>
 * A service day ends at the start of the next one in the graph's time zone, as OTP's own
 * transit service period does. The dates are those the graph holds: a feed is cut to the build's
 * {@code transitServiceEnd} window.
 */
public class FeedServiceEndMetrics implements MeterBinder {

  public static final String FEED_GAUGE = "otp_drt_feed_service_end_seconds";
  public static final String GRAPH_GAUGE = "otp_drt_graph_service_end_seconds";

  private final Map<String, LocalDate> lastServiceDateByFeed;
  private final ZoneId timeZone;

  public FeedServiceEndMetrics(CalendarService calendarService, ZoneId timeZone) {
    this.lastServiceDateByFeed = lastServiceDateByFeed(calendarService);
    this.timeZone = timeZone;
  }

  /** The last date with service of each feed, by feed id. */
  public static Map<String, LocalDate> lastServiceDateByFeed(CalendarService calendarService) {
    var lastByFeed = new TreeMap<String, LocalDate>();
    for (var serviceId : calendarService.getServiceIds()) {
      for (var date : calendarService.getServiceDatesForServiceId(serviceId)) {
        lastByFeed.merge(serviceId.getFeedId(), date, (a, b) -> a.isAfter(b) ? a : b);
      }
    }
    return lastByFeed;
  }

  /** The end of a service day: the start of the next one, in epoch seconds. */
  public static long endOfServiceDaySeconds(LocalDate serviceDate, ZoneId timeZone) {
    return ServiceDateUtils.asStartOfService(serviceDate.plusDays(1), timeZone).toEpochSecond();
  }

  /** The last service date of the graph: the latest of its feeds. */
  public Optional<LocalDate> graphLastServiceDate() {
    return lastServiceDateByFeed.values().stream().max(LocalDate::compareTo);
  }

  public Map<String, LocalDate> lastServiceDateByFeed() {
    return lastServiceDateByFeed;
  }

  @Override
  public void bindTo(MeterRegistry registry) {
    lastServiceDateByFeed.forEach((feed, date) -> {
      long end = endOfServiceDaySeconds(date, timeZone);
      Gauge.builder(FEED_GAUGE, () -> end)
        .description("End of the feed's last service day in the graph, in epoch seconds")
        .tag("feed", feed)
        .register(registry);
    });
    graphLastServiceDate()
      .ifPresent(date -> {
        long end = endOfServiceDaySeconds(date, timeZone);
        Gauge.builder(GRAPH_GAUGE, () -> end)
          .description("End of the graph's last service day, in epoch seconds")
          .register(registry);
      });
  }
}
