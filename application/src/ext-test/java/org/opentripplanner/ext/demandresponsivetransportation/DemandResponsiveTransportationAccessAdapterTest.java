package org.opentripplanner.ext.demandresponsivetransportation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.opentripplanner.raptor.api.model.RaptorCostConverter;
import org.opentripplanner.raptor.rangeraptor.lifecycle.LifeCycleEventPublisher;
import org.opentripplanner.raptor.rangeraptor.lifecycle.LifeCycleSubscriptions;
import org.opentripplanner.raptor.rangeraptor.transit.SlackProviderAdapter;
import org.opentripplanner.raptor.spi.DefaultSlackProvider;
import org.opentripplanner.routing.algorithm.raptoradapter.transit.DefaultAccessEgress;
import org.opentripplanner.street.search.state.TestStateBuilder;

/**
 * The DRT access runs from the door to the platform, counted once, and Raptor's transfer slack
 * after it is compensated (F1, F18).
 */
class DemandResponsiveTransportationAccessAdapterTest {

  /** 08:15:00 as seconds of the day. */
  private static final int T = 8 * 3600 + 15 * 60;

  private static DemandResponsiveTransportationAccessAdapter adapter(
    long walkToPickup,
    long waiting,
    long ride,
    long walkFromDropoff,
    int margin,
    int transferSlack
  ) {
    var state = TestStateBuilder.ofDriving().streetEdge().streetEdge().build();
    return new DemandResponsiveTransportationAccessAdapter(
      new DefaultAccessEgress(0, state),
      Duration.ofSeconds(walkToPickup + waiting),
      Duration.ofSeconds(ride),
      walkToPickup,
      walkFromDropoff,
      waiting,
      margin,
      transferSlack,
      1.0,
      2.0,
      1.0,
      null
    );
  }

  /** Trip A1: walk 506 s to the pickup, no wait, ride 609 s, walk 34 s to the platform. */
  @Test
  void thePickupDelayIsCountedOnceAndThereIsNoDepartureShift() {
    int margin = 60;
    var access = adapter(506, 0, 609, 34, margin, 0);

    assertEquals(T, access.earliestDepartureTime(T), "no departure shift");
    assertEquals(T, access.latestArrivalTime(T));
    assertFalse(access.hasOpeningHours());
    assertEquals(1149 + margin, access.durationInSeconds());
    assertEquals(1149 + margin, access.doorToPlatformSeconds());
  }

  @Test
  void aThirtyMinuteWaitIsInTheDurationOnce() {
    var access = adapter(60, 1800, 600, 30, 0, 0);

    assertEquals(T, access.earliestDepartureTime(T));
    assertEquals(60 + 1800 + 600 + 30, access.durationInSeconds());
  }

  @Test
  void theDurationGivenToRaptorIsTheDoorToPlatformDurationMinusTheTransferSlack() {
    var access = adapter(506, 0, 609, 34, 0, 120);

    assertEquals(1149, access.doorToPlatformSeconds());
    assertEquals(1149 - 120, access.durationInSeconds());
  }

  @Test
  void theCompensationNeverGoesBelowZero() {
    assertEquals(0, adapter(10, 0, 20, 0, 0, 120).durationInSeconds());
    assertEquals(0, DemandResponsiveTransportationAccessAdapter.raptorDurationSeconds(30, 120));
    assertEquals(30, DemandResponsiveTransportationAccessAdapter.raptorDurationSeconds(30, -5));
  }

  /**
   * Raptor costs the time from the access arrival to the boarding as wait; the seconds taken off
   * the duration fall in that time, so they are taken off the cost too: the path costs the same
   * as without the compensation (review finding: no transfer slack counted twice).
   */
  @Test
  void theCompensatedSecondsAreTakenOffTheCostToo() {
    int real = adapter(506, 0, 609, 34, 0, 0).c1();

    assertEquals(
      real - RaptorCostConverter.toRaptorCost(120),
      adapter(506, 0, 609, 34, 0, 120).c1()
    );
    assertEquals(
      real - RaptorCostConverter.toRaptorCost(240),
      DemandResponsiveTransportationAccessAdapter.raptorCost(real, 1149, 120, 2.0),
      "at the request's wait reluctance"
    );
    assertEquals(
      0,
      DemandResponsiveTransportationAccessAdapter.raptorCost(
        RaptorCostConverter.toRaptorCost(20),
        30,
        120,
        1.0
      ),
      "only the seconds really taken off, never below zero"
    );
  }

  @Test
  void theSiblingStopKeepsTheCompensation() {
    var sibling = adapter(506, 0, 609, 34, 0, 120).forSiblingStop(7, 45);

    assertEquals(7, sibling.stop());
    assertEquals(1149 + 45 - 120, sibling.durationInSeconds());
    assertEquals(T, sibling.earliestDepartureTime(T));
  }

  /**
   * Pins the compensation against Raptor itself (trip A2's case): with a transfer slack of 120 s,
   * no board slack and a margin of 0, the train that leaves 50 s after the passenger reaches the
   * platform is boardable, and one that leaves 1 s before is not. Raptor puts an access with
   * rides in the round of its rides and adds the transfer slack to every boarding from round 2;
   * if upstream changes either, this test fails.
   */
  @Test
  void raptorBoardsTheTrainFiftySecondsAfterThePlatformArrival() {
    int transferSlack = 120;
    var access = adapter(0, 0, 600, 30, 0, transferSlack);

    var subscriptions = new LifeCycleSubscriptions();
    var slackProvider = SlackProviderAdapter.forwardSlackProvider(
      new DefaultSlackProvider(transferSlack, 0, 0),
      subscriptions
    );
    var publisher = new LifeCycleEventPublisher(subscriptions);
    assertTrue(access.hasRides());
    publisher.prepareForNextRound(access.numberOfRides() + 1);

    int atPlatform = T + access.doorToPlatformSeconds();
    int earliestBoarding = T + access.durationInSeconds() + slackProvider.boardSlack(0);

    assertEquals(atPlatform, earliestBoarding, "Raptor asks for nothing on top of the margin");
    int trainIn50s = atPlatform + 50;
    assertTrue(earliestBoarding <= trainIn50s);
    assertFalse(earliestBoarding <= atPlatform - 1);
  }
}
