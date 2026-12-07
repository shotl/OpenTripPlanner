# Design of the DRT (Demand Responsive Transportation) Mode

This OpenTripPlanner fork extends the standard routing engine with a **Demand Responsive Transportation (DRT)** mode, integrated with the **Shotl** ride-sharing service. DRT acts as a first/last-mile solution: users can request on-demand shared vehicles to reach transit stops (access), leave transit stops (egress), or travel door-to-door (direct).

---

## Table of Contents

1. [High-Level Architecture](#1-high-level-architecture)
2. [GraphQL Request Format](#2-graphql-request-format)
3. [Phase 1: Street Routing (A*)](#3-phase-1-street-routing-a)
4. [Phase 2: Access Estimate (Pre-Raptor)](#4-phase-2-access-estimate-pre-raptor)
5. [Phase 3: Raptor Transit Routing](#5-phase-3-raptor-transit-routing)
6. [Phase 4: Itinerary Decoration (Post-Raptor)](#6-phase-4-itinerary-decoration-post-raptor)
7. [Phase 5: Direct DRT (Door-to-Door)](#7-phase-5-direct-drt-door-to-door)
8. [Shotl API Integration](#8-shotl-api-integration)
9. [Cost Calculation (Generalized Cost)](#9-cost-calculation-generalized-cost)
10. [Penalties (AccessEgressPenaltyDecorator)](#10-penalties-accessegresspenaltydecorator)
11. [Temporal Overlap Fixing](#11-temporal-overlap-fixing)
12. [Filtering](#12-filtering)
13. [DRT-Eligible Stops and Sibling Expansion](#13-drt-eligible-stops-and-sibling-expansion)
14. [Caching (Per-Request)](#14-caching-per-request)
15. [GraphQL Response](#15-graphql-response)
16. [Configuration](#16-configuration)
17. [Worked Examples](#17-worked-examples)
18. [Key Source Files](#18-key-source-files)
19. [Design improvement opportunities](#19-design-improvement-opportunities)
20. [Performance: Current Optimizations and Improvement Opportunities](#20-performance-current-optimizations-and-improvement-opportunities)
21. [DRT waiting time](#21-drt-waiting-time)
22. [Journey-Availability Pre-Filter](#22-journey-availability-pre-filter)

---

## 1. High-Level Architecture

A DRT request goes through these phases:

```
GraphQL Request (with drt: DRTInput, modes: DRT)
        |
        v
+---------------------------+
| Phase 1: Street Routing   |   A* finds car paths from origin to transit stops
| (A* on street graph)      |   and from transit stops to destination
+---------------------------+
        |
        v
+---------------------------+
| Phase 2: Access Estimate  |   Calls Shotl API for ACCESS legs (leave-at: by
|                           |   pickup; arrive-by: by drop-off, late = dropped)
| (Pre-Raptor)              |   Access duration = walk + wait + ride + walk
|                           |   + margin - transfer slack (no departure shift)
+---------------------------+
        |
        v
+---------------------------+
| Phase 3: Raptor Transit   |   Multi-criteria transit search
| Routing (McRAPTOR)        |   Uses the estimated access durations + DRT costs
+---------------------------+
        |
        v
+---------------------------+
| Phase 4: Decoration       |   One batch: each ACCESS re-timed to its own first
| (Post-Raptor filter)      |   train (by latest drop-off), each EGRESS estimated;
|                           |   walk/DRT/walk legs; a missed connection, a late
|                           |   drop-off or a late arrive-by end removes it
+---------------------------+
        |
        v
+---------------------------+
| Filter Chain              |   Cost-based filtering, Pareto, sorting
| (Standard OTP filters)    |   minTransitDuration (3 min), walk comparison
+---------------------------+
        |
        v
GraphQL Response (with drtEstimate on legs, and routingErrors: DRT_ESTIMATE_FAILED
when the provider failed the request)
```

For **direct DRT** (Phase 5: door-to-door without transit), the flow is simpler:

```
Direct Street Router (A*) -> shiftDirectDrtItineraries() -> Filter Chain -> Response
```

---

## 2. GraphQL Request Format

### Query Structure

```graphql
query {
  planConnection(
    origin: { location: { coordinate: { latitude: 41.385, longitude: 2.173 } } }
    destination: { location: { coordinate: { latitude: 41.390, longitude: 2.165 } } }
    dateTime: { earliestDeparture: "2025-03-15T09:00:00+02:00" }
    modes: {
      direct: [DRT]             # Door-to-door DRT (optional)
      transit: {
        access: [DRT]           # DRT to reach transit
        egress: [DRT]           # DRT from transit to destination
        transit: [{ mode: BUS }, { mode: RAIL }]
      }
    }
    drt: {
      areaId: "area-123"
      userId: "user-456"
      paxAppId: "app-id"
      rideType: "ON_DEMAND"
      passengers: { regular: 1, wheelchair: 0 }
      passengerFareType: [
        { type: "REGULAR", count: 1 }
      ]
      egressReluctance: 1.0     # Cost multiplier for DRT egress (default 1.0)
      accessBufferSeconds: 60   # Shotl -> transit margin (default 0)
      accessEgress: {           # optional per-request reach limits, capped by the server's
        maxWalkDuration: "PT10M"
        maxDrtDuration: "PT30M"
        maxDrtStopCount: 200
      }
    }
    itineraryFilter: {          # optional; absent keeps router-config / OTP defaults
      minTransitDuration: "PT3M"                                  # 0 = off
      transitCostLimit: { constant: "PT15M", factor: 1.5, intervalRelaxFactor: 0.4 }
      transitVsDirectCostLimit: { constant: "PT1M", factor: 1.3 }
    }
  ) {
    edges {
      node {
        legs {
          mode
          startTime
          endTime
          generalizedCost
          drtEstimate {
            id
            code
            estimatedPickupTime
            estimatedDropoffTime
            scheduledPickupPlace { location { latitude longitude } name }
            scheduledDropoffPlace { location { latitude longitude } name }
            vehicleId
            passengers { regular wheelchair }
          }
        }
      }
    }
  }
}
```

### DRT Input Fields

| Field | Type | Required | Default | Purpose |
|-------|------|----------|---------|---------|
| `areaId` | String | Not enforced | - | Shotl service area identifier |
| `userId` | String | Not enforced | - | User identifier for Shotl |
| `paxAppId` | String | Not enforced | - | Passenger app ID (sent as HTTP header) |
| `rideType` | String | Not enforced | - | Ride type (e.g., "ON_DEMAND") |
| `passengers` | Object | **Yes** (`regular: Int!`, `wheelchair: Int!`) | none | Passenger counts. A `drt` input without it, or without either count, is a GraphQL validation error (both APIs); no count is defaulted |
| `passengerFareType` | List | No | null | Fare type breakdown for pricing |
| `egressReluctance` | Float | No | 1.0 | Multiplier to inflate CAR egress cost before Raptor |
| `requestId` | String | No | null | Caller's request id (1..128 of `[A-Za-z0-9._:-]`, else ignored), sent as `X-Request-Id` on every rides and areas call |
| `areaTimezone` | String | No | null | IANA zone of the area (`Europe/Madrid`; a region id of at most 64 of `[A-Za-z0-9/_+-]` that `ZoneId.of` knows, offsets and unknown zones ignored), sent as `X-Area-Timezone: <areaId>=<zone>` on every rides and areas call |
| `accessBufferSeconds` | Int | No | 0 | The Shotl -> transit margin, the only one: an access connection holds when drop-off + walk to the platform + margin <= departure (no hidden RAPTOR slack, §4) |
| `egressBufferSeconds` | Int | No | 0 | Seconds added after the transit arrival before the requested DRT pickup (egress legs) |
| `accessEgress` | `DRTAccessEgressInput` | No | server config | Per-request reach limits, below |
| `finalLegs` | Boolean | No | - | **Deprecated, ignored.** Final legs (§6) are always built; accepted so older callers are not refused |

`DRTAccessEgressInput` (spec intermodal-fixes §4.10), mapped by `DrtAccessEgressMapper` in both
GTFS queries (`planConnection`, `plan`) and Transmodel:

| Field | Type | Maps onto | Allowed |
|-------|------|-----------|---------|
| `maxWalkDuration` | Duration | `accessEgress.maxDuration` for `WALK` (also the walk-only access/egress of a DRT search) | 0 .. the server's limit for `WALK` |
| `maxDrtDuration` | Duration | `accessEgress.maxDuration` for `DEMAND_RESPONSIVE_TRANSPORTATION` | 0 .. the server's limit for DRT |
| `maxDrtStopCount` | Int | `accessEgress.maxStopCount` for `DEMAND_RESPONSIVE_TRANSPORTATION` | 1 .. the server's limit for DRT |

**The cap.** OTP's own rule for per-request access/egress limits applies (as for Transmodel's
`maxAccessEgressDurationForMode`): a request can lower the server's limit, never raise it. The
server's limit is `routingDefaults.accessEgress.maxDurationForMode` / `maxStopCountForMode` for the
mode, else `maxDuration` / `maxStopCount`, else OTP's defaults (45 min, 500 stops). A value above
it, a negative duration or a stop count below 1 is **rejected** with an error (not clamped). The
limits per environment are in §16.

The schema declares every field optional and `RouteRequestMapper.setDrtInput()` does not validate
the identifiers: `areaId`, `userId`, `paxAppId` and `rideType` are passed to the Shotl API as given.
The Transmodel `DRTInput` has no `passengerFareType`, `accessBufferSeconds`, `egressBufferSeconds`
or `finalLegs`; it has `accessEgress`.

### Itinerary filter inputs (`planConnection.itineraryFilter`)

Optional, and absent keeps router-config or OTP's default (spec intermodal-fixes §5.1):

| Field | Type | Maps onto |
|-------|------|-----------|
| `minTransitDuration` | Duration | `itineraryFilters.minTransitDuration`; `0` turns the filter off (§12) |
| `transitCostLimit` | `PlanCostLimitInput` | `transitGeneralizedCostLimit` (`constant + factor * x`, and `intervalRelaxFactor`, absent keeps the configured one) |
| `transitVsDirectCostLimit` | `PlanCostLimitInput` | `removeTransitWithHigherCostThanBestOnStreetOnly` (off by default in OTP); `intervalRelaxFactor` is not used |

`PlanCostLimitInput { constant: Duration!, factor: Float!, intervalRelaxFactor: Float }`.

### Mode Combinations

DRT can be used in three positions:

| Position | GraphQL Field | Effect |
|----------|--------------|--------|
| **Access** | `modes.transit.access: [DRT]` | DRT vehicle takes user from origin to a transit stop |
| **Egress** | `modes.transit.egress: [DRT]` | DRT vehicle takes user from a transit stop to destination |
| **Direct** | `modes.direct: [DRT]` | DRT vehicle takes user door-to-door (no transit) |

All three can be combined in a single request. When access or egress DRT is used, walk-only alternatives are also computed as fallback.

---

## 3. Phase 1: Street Routing (A*)

### What Happens

The A* street router finds car-drivable paths from the origin to reachable transit stops (access) and from transit stops to the destination (egress). DRT maps to `TraverseMode.CAR` internally:

```java
// StateData.java
case CAR, CAR_TO_PARK, CAR_PICKUP, CAR_HAILING,
     DEMAND_RESPONSIVE_TRANSPORTATION -> TraverseMode.CAR;
```

### Cost During Street Routing

Each street edge cost is computed as:

```
weight = (distance / carSpeed) * carReluctance
```

Where `carSpeed` comes from OSM speed limits on each edge (not a global value), and `carReluctance` defaults to **1.0**.

**Important**: These A*-based costs are **temporary estimates**. They will be replaced by real Shotl API data in later phases. The A* routing is only used to determine which transit stops are reachable by car and to get the path geometry.

### Access vs Egress: Different Reluctances During A* Street Search

The A* street search runs **twice** — once for access (origin to stops) and once for egress (stops to destination). For DRT, these two searches use **different car reluctance values**, and this asymmetry is deliberate:

| A* Search | Car Reluctance Used | Source | Purpose |
|-----------|-------------------|--------|---------|
| **Access** (origin → stops) | `carReluctance` = **1.0** (default) | `CarPreferences.reluctance` | Standard car cost; will be replaced by real Shotl data during access shifting |
| **Egress** (stops → destination) | `egressReluctance` = **1.0** (default, configurable per request) | `DemandResponsiveExtData.egressReluctance()` | Inflates egress car cost to compensate for the gap between A* estimate and real DRT time |

#### Why Egress Needs a Separate Reluctance

The core problem is a **timing asymmetry** between access and egress:

- **Access legs** are shifted **before Raptor** (Phase 2). The A* car cost is replaced with real Shotl data, so Raptor sees accurate costs. The A* car reluctance doesn't matter much — it's overwritten.
- **Egress legs** are decorated **after Raptor** (Phase 4). During Raptor, egress legs still carry the stale A* car cost. Raptor uses this stale cost to decide which itineraries survive Pareto filtering. Only after Raptor finishes does `DecorateWithDRT` replace the egress car cost with real Shotl data.

This creates a problem: the A* car cost for egress is almost always **too optimistic** compared to real DRT times, because:
1. A* uses OSM speed limits (e.g., 50 km/h), but DRT vehicles make detours for shared rides
2. A* doesn't account for DRT pickup delay (waiting for the vehicle)
3. A* doesn't account for walking to/from the vehicle pickup/dropoff points

If the stale egress cost is too low, Raptor may:
- Favor DRT-egress itineraries over pure-transit alternatives during Pareto filtering
- Prune transit-only itineraries that would actually be better once real DRT costs are applied
- Result in worse itineraries surviving to the decoration phase

#### How `egressReluctance` Solves This

The `egressReluctance` parameter (set per request via `drt.egressReluctance` in GraphQL) **replaces** the car reluctance specifically for the egress A* search:

```java
// TransitRouter.fetchAccessEgresses() — only for egress + DRT mode:
if (type.isEgress() && mode == DEMAND_RESPONSIVE_TRANSPORTATION) {
    double egressReluctance = accessRequest.demandResponsiveExtData().egressReluctance();
    accessRequest.withPreferences(p -> p.withCar(c -> c.withReluctance(egressReluctance)));
}
```

This inflates the egress car cost that Raptor sees, making it closer to what the real DRT cost will be after decoration.

#### Worked Example: Why This Matters

```
Scenario: egressReluctance = 1.0 (default, no inflation)

  A* egress from Station to Home: 300s car time
  A* egress cost = 300 * 1.0 = 300 cost-seconds

  Raptor sees this cheap egress and builds:
    Itinerary A: Bus 10 (15 min) + car egress 300 cost  -> total c1 = 1200
    Itinerary B: Bus 22 (25 min) + walk egress 200 cost -> total c1 = 1700
    -> Itinerary A dominates B on both time and cost -> B is pruned

  After decoration, real DRT egress cost = 850 cost-seconds (shared ride + wait)
    Itinerary A actual: Bus 10 + DRT egress 850 cost -> total c1 = 1750
    Itinerary B would have been: Bus 22 + walk 200 cost -> total c1 = 1700
    -> B was actually better, but it was already pruned by Raptor!

Scenario: egressReluctance = 2.5

  A* egress cost = 300 * 2.5 = 750 cost-seconds (closer to real DRT cost)

  Raptor now sees:
    Itinerary A: Bus 10 + car egress 750 cost  -> total c1 = 1650
    Itinerary B: Bus 22 + walk egress 200 cost -> total c1 = 1700
    -> Neither dominates the other on all criteria -> BOTH survive

  After decoration:
    Itinerary A: Bus 10 + DRT 850 cost -> total c1 = 1750
    Itinerary B: Bus 22 + walk 200 cost -> total c1 = 1700
    -> Both available to user, correctly ranked by real costs
```

#### How to Tune `egressReluctance`

| Value | Effect | When to Use |
|-------|--------|-------------|
| **1.0** (default) | No inflation; A* car cost used as-is | When DRT times are similar to car times (short distances, no shared rides) |
| **1.5 - 2.0** | Moderate inflation | Typical shared-ride DRT where vehicles make detours |
| **2.5 - 3.0** | Heavy inflation | DRT with long pickup waits or significant routing detours |
| **> 3.0** | Very aggressive inflation | May cause DRT egress to be pruned too aggressively by Raptor |

Setting it too high means Raptor assigns so much cost to DRT egress that most DRT+transit itineraries are pruned before decoration can show they're actually competitive. Setting it too low means Raptor keeps too many DRT itineraries that turn out to be inferior after decoration — wasting Shotl API calls and potentially pruning better walk-based alternatives.

The ideal value depends on the specific DRT deployment: how much DRT vehicles deviate from direct car routes, average pickup delays, and average walking distances to/from pickup points.

### DRT-Eligible Stops Filtering

Not all transit stops are available for DRT access/egress. Only stops listed in `drt_stops.txt` (a custom file inside each GTFS feed) are eligible. The filtering happens after A* finds reachable stops:

```
A* finds: [Stop_A, Stop_B, Stop_C, Stop_D, Stop_E]
drt_stops.txt contains: [Stop_A, Stop_C, Stop_E]
Result after filtering: [Stop_A, Stop_C, Stop_E]
```

Walk-accessible stops are added separately and are NOT filtered by DRT eligibility. This means the router always considers walk+transit as a fallback.

The eligible stops then go through the journey-availability pre-filter (§22).

### Dual Origin/Destination Linking (CAR + WALK)

The walk fallback search reuses the same temporary origin/destination vertex as the car search
(`TemporaryVerticesContainer` is shared). For DRT mode the primary linking is CAR-only, so
`StreetIndex.createVertexFromCoordinate()` performs a **second WALK linking** on the same
temporary vertex. Without it, an origin/destination that snaps to a car-only street edge (e.g. a
carriageway with `foot=no`) would silently lose ALL walk+transit alternatives — Raptor would only
receive the DRT accesses, producing degenerate itineraries (DRT to a far stop + long waits for
sparse service).

Diagnostics:
- `StreetIndex` logs `[DRT] Origin/Destination at (lat,lon) linked: carEdges=N, walkEdges=M`
  (WARN if either count is 0).
- `TransitRouter` logs the walk fallback result per phase:
  `[DRT] ACCESS phase: N entries fed to Raptor = X DRT + Y walk fallback`, and WARNs when the
  WALK fallback finds 0 stops.

---

## 4. Phase 2: Access Estimate (Pre-Raptor)

### Why an Estimate Is Needed

The A* router assumes the car trip starts instantly. In reality, the DRT vehicle needs time to arrive. Before RAPTOR, the access shifter asks the Shotl API for each DRT access (one batch) at the requested time, so RAPTOR boards only trains the passenger can reach and sees the real DRT cost.

### The Estimate (spec intermodal-fixes F1, F18)

```
1. User requests departure at 10:00
2. A* finds: car path from origin to Stop_X (estimated 5 min drive)
3. Access Shifter calls Shotl API:
   "Pick up at origin, drop off at Stop_X, desired pickup 10:00"
4. Shotl responds:
   "Expected pickup: 10:12, expected dropoff: 10:20,
    walk to pickup: 90s, walk from dropoff: 30s,
    ride duration: 480s"
5. Wait at the pickup point = 10:12 - (10:00 + 90s) = 10.5 min
6. Door to platform = 90s walk + 630s wait + 480s ride + 30s walk + margin (accessBufferSeconds)
7. The access starts at the requested time (no departure shift) and its duration is
   door-to-platform minus the transfer slack (never below 0)
8. Raptor boards trains departing from 10:21 + margin
```

The pickup delay is counted **once**, inside the duration (the wait). Before this change it was
counted twice: as a departure shift and again as the wait inside the duration (F1).

**Transfer slack compensation (F18).** RAPTOR counts a flex/DRT access as one ride, so it adds
`transfer.slack` (2 min by default) to the board slack of the first train. The adapter subtracts
the request's transfer slack from its duration, so RAPTOR adds back exactly what was taken: a
connection holds when drop-off + walk + `accessBufferSeconds` <= departure, and nothing else.
The DRT access still counts as a ride for `maxTransfers` and the transfer count, as upstream
flex does. RAPTOR costs the time from the access arrival to the boarding as wait
(`transfer.waitReluctance`); the seconds taken off the duration fall in that time, so the adapter
takes them off its cost too (`raptorCost`): the path's cost is the real one, with no slack counted
twice. `DemandResponsiveTransportationAccessAdapterTest` pins this against RAPTOR's
`SlackProviderAdapter`.

### What the Access Adapter Stores

`DemandResponsiveTransportationAccessAdapter` wraps the original access with:

- `pickupDelay` (Duration): the pickup delay, for logging only
- `drtDurationSeconds`: actual ride time from Shotl
- `walkToPickupSeconds`: walking to the vehicle pickup point
- `walkFromDropoffSeconds`: walking from the vehicle dropoff to the transit stop
- `waitingSeconds`: `max(0, pickup delay - walkToPickupSeconds)`, the wait at the pickup point
- `accessBufferSeconds`: the request's `drt.accessBufferSeconds`
- `transferSlackSeconds`: the request's transfer slack, subtracted from the RAPTOR duration
- `doorToPlatformSeconds()`: walk + wait + ride + walk + margin, before the slack compensation
- `shotlResponse`: the full Shotl API response (reused later in decoration)
- `transferWaitReluctance`: the request's transfer wait reluctance
- Generalized cost from the real parts, minus the compensated seconds at the transfer wait reluctance (RAPTOR adds them back as wait)

### Arrive-By Mode

In "arrive by" searches (`request.arriveBy() == true`) each station is asked by its **latest drop-off**, the requested arrival time (`desired_dropoff_time`, one batch). That is a safe upper bound: every train RAPTOR can choose departs before it. A station the provider answers with a later drop-off, or refuses, is dropped, so RAPTOR chooses only among stations the provider can serve. A station it serves gets walk to the pickup + ride + walk to the platform + `accessBufferSeconds` as its duration, with no wait (the passenger leaves in time for the pickup). The decoration (§6) then asks each chosen access again by its own train's latest drop-off. Egress decoration runs in all modes.

Before this (verification of 2026-12-07, bug 1) arrive-by skipped the estimate and RAPTOR chose stations on the car street time alone. When the provider could not serve the station fastest by car in time, the decoration removed every DRT itinerary and the stations it could serve had never been candidates: Vallvidrera · Biblioteca → Plaça de Catalunya, arrive by 08:09, gave 32 itineraries via Vall d'Hebron, all removed, and a walk.

---

## 5. Phase 3: Raptor Transit Routing

### How DRT Costs Enter Raptor

Raptor receives the access/egress paths as fixed-cost entries. For DRT access paths, the cost has already been recomputed by the Access Adapter using real Shotl data:

```
walkCost   = (walkToPickup + walkFromDropoff) * walkReluctance
waitCost   = (waitingSeconds + accessBufferSeconds) * 1.0
drtCost    = drtDuration * carReluctance
raptorCost = RaptorCostConverter.toRaptorCost(walkCost + waitCost + drtCost)   // in centi-seconds
```

This means Raptor sees accurate DRT costs when comparing multi-modal itineraries.

### Pareto Optimality (Three-Criteria Filtering)

Raptor uses **McRAPTOR** with three criteria:

| Criterion | Meaning | Preference |
|-----------|---------|------------|
| Arrival time | When you reach the destination | Earlier is better |
| Pareto round | Proxy for number of transfers | Fewer is better |
| Generalized cost (c1) | Weighted combination of time, penalties, waiting | Lower is better |

An itinerary survives only if no other itinerary beats it on **all three** criteria simultaneously. DRT access and egress carry no access/egress penalty (§10), so a DRT itinerary competes on these three criteria with its own duration and cost.

### Egress Reluctance Adjustment

When the egress mode is DRT, the car reluctance for egress routing can be inflated by `egressReluctance` (default 1.0). This compensates for the fact that real DRT travel times (obtained post-Raptor during decoration) are typically longer than the A* car estimate. Without this, DRT egress paths might unfairly outcompete transit-only alternatives during Raptor, only to become worse after decoration.

```
Example with egressReluctance = 1.5:
  A* car egress cost = 300s * 1.0 (carReluctance) = 300 cost-seconds
  Inflated for Raptor = 300 * 1.5 = 450 cost-seconds
  This makes Raptor less aggressive about choosing DRT egress
```

---

## 6. Phase 4: Itinerary Decoration (Post-Raptor)

### DecorateWithDRT Filter

After Raptor produces itineraries, the `DecorateWithDRT` filter runs as the **first filter** in the chain (before any cost-based filters). It replaces stale A* car times and costs with real DRT data, so every later filter sees the real itinerary.

### What It Does

The filter works in three steps:

Itineraries with no DRT leg and no car leg (walk, transit with walk access) are returned as RAPTOR built them.

1. **Collect** one request per distinct key over the DRT legs of all itineraries not flagged for deletion:
   - **Access** (the leg before the first transit leg, a car `StreetLeg` or a `DRTLeg` from the pre-RAPTOR estimate): asked by its **latest drop-off** = first transit departure − `accessBufferSeconds` − the walk from the drop-off to the platform, key `(origin, first transit stop, latest drop-off)`. Each itinerary's access is timed to **its own first train** (F2, F4), in leave-at and arrive-by.
   - **Egress** (a car leg after the last transit leg): asked at `leg.getStartTime()` plus `egressBufferSeconds`, from the last transit stop to the destination.
   - **Other** car legs: asked at `request.dateTime()`.
2. **Fetch** every distinct estimate in **one batch** (`desired_dropoff_time` for access items, `desired_pickup_time` for the others, §8).
3. **Apply** the estimates to each itinerary, without further I/O:
   - **Access:** the re-timed estimate serves when its drop-off is not later than asked, its own walk to the platform plus the margin still makes the train (the walk in the ask was a guess), and, in leave-at, the passenger does not leave (pickup − walk to pickup) before the requested time. Otherwise the before-RAPTOR estimate (leave-at: pickup at the requested time; arrive-by: drop-off by the requested time) is kept if it still connects; else the itinerary is removed (`no-drt-available`).
   - **Egress / other:** no estimate removes the itinerary.
   - Fix temporal overlaps (§11), add the cost delta (new DRT cost − old car leg cost − the cost of the street walks next to it, which the final legs replace by the provider's walks, so each walk is counted once; for a before-RAPTOR access, whose walks were already the provider's: its old cost and wait before the pickup), then build the **final legs** (below).
   - **Arrive-by:** an itinerary that ends after the requested time is removed with the tag `drt-arrives-late` (F3), before ranking and cropping.

**The walk to the platform** is not known before the estimate. It is the before-RAPTOR estimate's `dropoff_walking_seconds` for the same station, else the street walk between the car leg and the first transit leg. When the re-timed answer does not serve the itinerary, the before-RAPTOR estimate (leave-at: pickup at the requested time; arrive-by: drop-off by the requested time) is kept if it connects with the real times and, in arrive-by, still ends by the requested time; otherwise the itinerary is removed rather than offering a missed train.

```
Example - arrive by 09:00, train at 08:41, margin 60 s, walk to the platform 120 s:
  asked:  drop-off by 08:41 - 60 s - 120 s = 08:38
  answer: pickup 08:15, drop-off 08:37 -> walk 08:37-08:39, margin, train 08:41 -> KEPT
  answer: drop-off 08:39                -> later than asked -> REMOVED
```

```
Example - leave at 07:30, the same DRT access and trains at 07:51, 08:01, 08:11:
  three items in one batch, drop-off by 07:51 - margin - walk, 08:01 - ..., 08:11 - ...
  -> three DRT rides, each timed to its train (before: three copies of the 07:30 ride and a wait)
```

### Accepted approximation (F4)

RAPTOR still ranks every departure with the access duration estimated at the requested time
(leave-at), or by drop-off at the requested arrival (arrive-by): an itinerary whose re-timed ride is shorter or
longer than that is ranked before the decoration with the requested-time duration. The decoration
then fixes its times and cost, and OTP's filters work on the real ones. The time between the
requested time and leaving for a later train is not counted as waiting (as for a later
transit-only departure). OTP's `OutsideSearchWindowFilter` treats every itinerary the same way.

### Final legs (always)

Every itinerary gets the legs it books, built from the provider's estimate (`DrtFinalLegs`, at the end of `DecorateWithDRT`). `drt.finalLegs` is deprecated and ignored (spec intermodal-fixes §4.13):

- estimates are asked from the passenger's point and the transit stop (access: origin → the stop it boards; egress: the stop it alights at → destination), so `pickup_walking_seconds` / `dropoff_walking_seconds` cover the whole walk;
- every DRT leg becomes **walk → DRT → walk**: the DRT leg (still `CAR` with `drtEstimate`) runs from the scheduled pickup place to the scheduled dropoff place at the vehicle's times, with the provider's names; each walk keeps its real duration (left out only when zero) and replaces the street walks around the car leg;
- connections are checked with the real times and no slack: an access must reach the stop `accessBufferSeconds` before it departs, an egress passenger must reach the pickup `egressBufferSeconds` before the vehicle; otherwise the itinerary is removed.

The old leg shape and its 2 min egress tolerance (`isTemporallyInfeasible`) are gone.

### Estimate failures (F7)

Three outcomes are told apart:

| Outcome | Example | Effect |
|---------|---------|--------|
| a leg refused | one item of a 200 batch with `success: false` (no vehicle at that time), or a 200 single answer with `success: false` | that leg has no DRT; no error |
| the request refused | a 4xx (rides answers an unknown user with 404 `resource-not-found`), or a whole batch with `success: false` and a reason | routing error `DRT_ESTIMATE_FAILED`, description = rides' reason code |
| technical | 5xx, timeout, connection, unreadable answer, a 4xx without a code | `DRT_ESTIMATE_FAILED`, description `technical` |

`CachingDemandResponsiveTransportationService` throws `DrtEstimateFailedException` (with the
answers a batch still got), `PerRequestDemandResponsiveTransportationService` records it (a
refusal wins over a technical failure) and answers the legs null, and `RoutingWorker` adds the
routing error after the filter chain. Itineraries that need no estimate (walk, transit with walk
access) are still returned with the error. `RoutingError.description` carries the code; the
legacy message of the code is `SYSTEM_ERROR`.

---

## 7. Phase 5: Direct DRT (Door-to-Door)

### How It Works

When the direct mode is DRT (`modes.direct: [DRT]`), the router also produces door-to-door itineraries (no transit involved):

1. **Direct street router** runs A* with CAR mode from origin to destination
2. **Before the filter chain**, `shiftDirectDrtItineraries()` processes each direct itinerary:
   - For each car leg, calls the Shotl API with `DrtRequestContext.DIRECT_SHIFTING`, in both modes **from the itinerary's origin to its destination**, as the access re-timing asks (§6, F2). The provider's walks are then the whole walks the final legs show:
     - **leave-at**: by pickup at the requested time. The passenger leaves in time for the pickup (pickup − walk) and no wait is charged: OTP charges no wait before a transit itinerary's first departure, and the access re-timing (F4) charges none either;
     - **arrive-by**: by **latest drop-off** (`desired_dropoff_time`) = the requested arrival minus the walk from the drop-off to the destination. The walk comes from the same source as the access re-timing: the estimate's own walk, else OTP's street walk. No estimate exists before this ask, so it is OTP's street walk after the car leg. The passenger leaves in time for the pickup (no wait), and the legs before the ride move with it.
   - An answer without a pickup or drop-off time is no answer: that direct itinerary is discarded (no times are invented) and the rest of the search goes on
   - Creates a DRTLeg with real times and computed generalized cost
   - Calculates cost delta (new DRT cost - the A* car leg and the street walks next to it, which the provider's walks replace) and updates itinerary cost
   - Fixes temporal overlaps in the timeline
3. **Walk search** also runs to provide a walk-only baseline
4. **The real-answer check (F3)** in `DecorateWithDRT` keeps or drops the arrive-by direct trip. The final legs (§6) take the walk from the provider, so the trip ends at drop-off + `dropoff_walking_seconds`. If that is after the requested time, the trip is removed with `drt-arrives-late`. This happens when the drop-off is later than asked, or when the provider's own walk is longer than OTP's street walk was. A trip that is offered arrives by the requested time.

```
Example (arrive-by 19:00, OTP: walk 1 min, car 18:40-18:58, walk 2 min):
  asked: latest drop-off 18:58 (19:00 - 2 min street walk)
  answer: pickup 18:43 (walk 90 s), drop-off 18:57, walk from drop-off 30 s
  -> leave 18:41:30, arrive 18:57:30: kept
  answer: drop-off 18:58, walk from drop-off 240 s -> arrive 19:02: removed (drt-arrives-late)
```

### Why Direct Shift Happens Before Filtering

Direct DRT itineraries are shifted before the filter chain (not inside it) because cost-based filters like `RemoveTransitIfWalkingIsBetter` need to see accurate DRT costs. If the stale A* car cost were used, the DRT itinerary might appear cheaper than it actually is.

### Walk-Only Competition

Walk-only itineraries are **not** removed when DRT is the direct mode. This was an intentional change: walk should compete naturally with DRT. For short distances, walking may arrive sooner than waiting for a DRT vehicle.

```
Example:
  Origin to destination: 400m
  Walk: 5 min, cost = 600 (300s * 2.0 walkReluctance), arrives 5 min after the requested time
  DRT: the vehicle comes 8 min after the requested time; the passenger leaves 90 s before it,
       walks 90 s, rides 2 min: arrives 10 min after the requested time,
       cost = 300 (90s * 2.0 walk + 120s * 1.0 ride, formula in §9; no wait is charged)
  -> Walk arrives first, DRT costs less
  -> Which of the two is returned is decided by the filter chain (§12)
```

---

## 8. Shotl API Integration

### Endpoint

```
POST {baseUrl}/v3/drt/time-estimations
```

The base URL is configured in `router-config.json` (e.g., `http://rides-api.shotl.svc.cluster.local/`).

### Request

```json
{
  "area_id": "area-123",
  "user_id": "user-456",
  "ride_type": "ON_DEMAND",
  "desired_pickup_location": { "latitude": 41.385, "longitude": 2.173 },
  "desired_dropoff_location": { "latitude": 41.390, "longitude": 2.165 },
  "passengers": { "regular": 1, "wheelchair": 0 },
  "desired_pickup_time": 1706965200,
  "pickup_shift": true,
  "passenger_fare_type": [
    { "type": "REGULAR", "count": 1 }
  ]
}
```

Headers:
- `Content-Type: application/json`
- `Shotl-Passenger-App-Id: {paxAppId}`
- `Accept-Language: {acceptLanguage}` (the language tag of the request locale; `en-US` when there is none)

HTTP timeout: **60 seconds**.

### Response (Success)

```json
{
  "success": true,
  "data": {
    "id": "ride-789",
    "user_id": "user-456",
    "type": "ON_DEMAND",
    "status": "ESTIMATED",
    "code": "ABC123",
    "desired_pickup_location": { "latitude": 41.385, "longitude": 2.173 },
    "desired_dropoff_location": { "latitude": 41.390, "longitude": 2.165 },
    "scheduled_pickup_place": {
      "location": { "latitude": 41.3855, "longitude": 2.1730 },
      "name": "Main Street Stop"
    },
    "scheduled_dropoff_place": {
      "location": { "latitude": 41.3905, "longitude": 2.1648 },
      "name": "Park Avenue"
    },
    "desired_pickup_time": 1706965200,
    "desired_dropoff_time": null,
    "user_expected_pickup_time": 1706965500,
    "user_expected_dropoff_time": 1706966100,
    "petition_time": 1706964000,
    "passengers": { "regular": 1, "wheelchair": 0 },
    "vehicle_id": "vehicle-001",
    "shotl_duration_seconds": 480,
    "pickup_walking_seconds": 90,
    "dropoff_walking_seconds": 30
  }
}
```

### Key Response Fields and How They Are Used

| Field | Usage in OTP |
|-------|-------------|
| `user_expected_pickup_time` | Vehicle pickup time. Access and direct legs: DRTLeg start time (minus pickup walking). Egress legs: end of the wait inside the leg (§9) |
| `user_expected_dropoff_time` | DRTLeg end time (plus dropoff walking) |
| `pickup_walking_seconds` | Walk time from origin/station to vehicle pickup point |
| `dropoff_walking_seconds` | Walk time from vehicle dropoff to destination/station |
| `shotl_duration_seconds` | Used as fallback if expected times are inconsistent |
| `scheduled_pickup_place` | Exposed in GraphQL response for UI display |
| `scheduled_dropoff_place` | Exposed in GraphQL response for UI display |
| `vehicle_id` | Exposed in GraphQL response |
| `id`, `code`, `status` | Exposed in GraphQL response |

### Response (Rejection)

```json
{
  "success": false,
  "reason": {
    "code": "OUT_OF_SERVICE_HOURS",
    "message": "Service is not available at this time",
    "display_message": "The DRT service is closed",
    "details": {}
  }
}
```

When Shotl returns `success: false`, a `ShotlBusinessRejectionException` is thrown, caught by the service layer, and the itinerary is flagged for deletion (no DRT available for that leg).

Access shifting and leg decoration ask for their legs in batches (`POST {baseUrl}/v3/drt/time-estimations/batch`, see 20.4.5); a rejected item is treated exactly like a single rejection: that leg has no DRT. An access timed to its train (§6) is an item with `desired_dropoff_time` (epoch seconds) instead of `desired_pickup_time`; rides takes exactly one of the two per item. A failed request (4xx, a whole batch refused, 5xx, timeout) is reported as `DRT_ESTIMATE_FAILED` (§6, "Estimate failures").

### When the API Is Called (4 Contexts)

| Context | When | Purpose |
|---------|------|---------|
| `ACCESS_SHIFTING` | Pre-Raptor, for access legs (leave-at by pickup, arrive-by by drop-off) | Access duration and cost for RAPTOR (§4) |
| `EGRESS_SHIFTING` | Pre-Raptor, for egress legs | (Currently unused; egress handled in decoration) |
| `LEG_DECORATING` | Post-Raptor, in DecorateWithDRT filter | Re-time accesses to their trains, estimate egresses (§6) |
| `DIRECT_SHIFTING` | After direct street routing | Replace direct car legs with real DRT data, origin to destination: by pickup at the requested time (leave-at), by latest drop-off (arrive-by, §7) |

### Request id, area time zone and journey availability

- `drt.requestId` (read from the raw `drt` argument in `RouteRequestMapper`, kept in
  `DemandResponsiveExtData.requestId()`) goes out as `X-Request-Id` on the rides estimate calls
  (single and batch, and leg by leg when rides has no batch route) and on the areas
  `POST /journey-availability` call. Without it no header is sent.
- `drt.areaTimezone` takes the same path (raw argument, `DemandResponsiveExtData.areaTimezone()`,
  validated by `validAreaTimezone`: a region id `ZoneId.of` knows whose id is its own name, so
  `+01:00`, `Z` and `GMT+1` are dropped) and goes out on the same calls as
  `X-Area-Timezone: <areaId>=<zone>` (`DemandResponsiveExtData.areaTimezoneHeader`). No header
  without a zone, or without an `areaId` of 1..128 of `[A-Za-z0-9._:-]`.
- With `server.traceParameters` (see Configuration) the inbound `X-Request-Id` header is the
  `correlationId` log key (`%X{correlationId}` in `logback.xml`) and is echoed on the response.
  `DrtLogContext` copies the caller's MDC to the DRT I/O pool and to the parallel-routing threads.
- When access and egress are both DRT, `TransitRouter` runs both street searches, makes **one**
  journey-availability call with the access journeys then the egress journeys, splits the answers
  back by position (`JourneyAvailabilityFilter.filter(Map, ...)`), then shifts each phase. A failed
  call or an answer of the wrong size leaves both phases unfiltered (fail-open). With one DRT phase
  the phase calls on its own, as before.

---

## 9. Cost Calculation (Generalized Cost)

### DRT Leg Cost Formula

```
cost = (walkToPickup + walkFromDropoff) * walkReluctance
     + waitingSeconds * waitReluctance
     + drtDuration * carReluctance
```

Where:
- `walkToPickup` = `pickup_walking_seconds` from Shotl (walk from origin to vehicle pickup)
- `walkFromDropoff` = `dropoff_walking_seconds` from Shotl (walk from vehicle dropoff to destination/stop)
- `waitingSeconds` = `max(0, user_expected_pickup_time - (setOff + pickup_walking_seconds))` — time the user waits at the pickup point for the vehicle. Only egress legs have one: `setOff` is when the passenger leaves the transit stop (the start of the street walk the final legs replace by the provider's walk). Access and direct legs have none
- `drtDuration` = `user_expected_dropoff_time - user_expected_pickup_time` (actual ride time)
- `walkReluctance` = **2.0** (default)
- `waitReluctance` = **1.0** (same as transit wait)
- `carReluctance` = **1.0** (default)

### DRT Leg Duration

The DRT leg duration includes all four phases:

```
duration = walkToPickup + waitingSeconds + drtDuration + walkFromDropoff
```

### Worked Example

Shotl returns: pickup_walking = 120s, dropoff_walking = 60s, ride = 600s, waiting = 240s

```
walkCost    = (120 + 60) * 2.0 = 360 cost-seconds
waitCost    = 240 * 1.0 = 240 cost-seconds
drtCost     = 600 * 1.0 = 600 cost-seconds
totalCost   = 360 + 240 + 600 = 1200 cost-seconds
totalDuration = 120 + 240 + 600 + 60 = 1020 seconds
```

Compare with original A* car estimate for same path: 350 cost-seconds (based on OSM speeds, no waiting).

Cost delta = 1200 - 350 - the cost of the street walks next to the car leg (the final legs replace them by the provider's walks, which the 1200 counts) added to itinerary's total cost.

### Why Different Reluctances for Walk vs Ride vs Wait

- Walking is slower and more physically demanding -> higher reluctance (2.0) makes the planner prefer alternatives where walking is minimized
- DRT ride is comfortable but takes real time -> lower reluctance (1.0) treats ride time at face value
- Waiting at the pickup point is idle time -> reluctance (1.0) same as transit waiting, penalizes long waits proportionally
- This means: a 60-second walk "costs" as much as a 120-second ride or a 120-second wait in generalized cost

### DRTLeg Time Boundaries

The DRTLeg includes walking time in its start/end times:

```
DRTLeg.endTime   = user_expected_dropoff_time + dropoff_walking_seconds

Access and direct legs (three-argument constructor, no waiting inside the leg):
DRTLeg.startTime = user_expected_pickup_time - pickup_walking_seconds

Egress legs (four-argument constructor, waiting inside the leg):
DRTLeg.startTime = legStartTime = the start time of the car leg it replaces
```

This means the leg represents the full door-to-vehicle-to-door experience, not just the ride portion.

---

## 10. Penalties (AccessEgressPenaltyDecorator)

### Pre-Raptor Penalties

Before Raptor runs, `AccessEgressPenaltyDecorator` adds artificial penalties to non-walk access/egress to prevent car-based modes from unfairly dominating:

| Street Mode | Time Penalty | Cost Factor |
|-------------|-------------|-------------|
| WALK | none | 0.0 |
| BIKE | none | 0.0 |
| CAR_TO_PARK | 20m + 2.0t | 1.5 |
| CAR_PICKUP | 20m + 2.0t | 1.5 |
| **DRT** | **none** | **0.0** |
| FLEXIBLE | 10m + 1.3t | 1.3 |

Formula: `timePenalty = constant + coefficient * duration`, then `costPenalty = timePenalty * costFactor`

DRT is excluded from the car penalty: `AccessEgressPreferences.createDefaultCarPenalty()` skips `StreetMode.DEMAND_RESPONSIVE_TRANSPORTATION` (and `CAR`), and the `router-config.json` files under `config/` set no access/egress penalty. A DRT access or egress therefore enters Raptor with its own duration and cost: the Shotl-based values for access (§4, §5), the A* car cost scaled by `egressReluctance` for egress (§3).

### Example: 5-minute CAR_PICKUP egress compared with DRT

```
CAR_PICKUP egress, 5 minutes:
timePenalty = 20min + 2.0 * 5min = 30 minutes (1800 seconds)
costPenalty = 1800 * 1.5 = 2700 cost-seconds added to c1

DRT egress, 5 minutes:
timePenalty = 0
costPenalty = 0

2-minute walk egress:
timePenalty = 0
costPenalty = 0
```

The CAR_PICKUP egress appears 30 minutes "longer" and 2700 cost-seconds more expensive to Raptor. The DRT egress gets no such handicap: it competes with walk-based alternatives on arrival time, round and generalized cost as they are.

### When DRT Survives vs Gets Pruned

| Scenario | Result |
|----------|--------|
| Frequent transit, stops near destination (100m walk) | DRT pruned - walk dominates on cost |
| Sparse transit, long walk to destination (1.4km) | DRT offered - arrives 30+ min earlier |
| Evening/night with limited service | DRT offered - no competitive walk+transit option |
| No transit available at all | DRT always offered |

---

## 11. Temporal Overlap Fixing

### Why It's Needed

After DRT decoration replaces car leg times with real Shotl times, the timeline may have inconsistencies:
- **Overlaps**: a DRT leg starts before the previous leg ends (impossible)
- **Gaps**: a leg starts after the previous leg ends (waiting time)

### Rules

```
For DRT legs:
  - Fix OVERLAPS: shift the DRT leg forward so it starts when the previous leg ends
  - PRESERVE GAPS: gaps represent real waiting time for the DRT vehicle
    (this waiting time is already penalized in the generalized cost)

For non-DRT, non-transit legs (walks):
  - Fix BOTH overlaps AND gaps
  - Walks should connect seamlessly - no stale gaps from pre-decoration times
```

### Example

```
Before fixing:
  Transit leg:  17:00 - 17:25
  Walk leg:     17:22 - 17:27  (OVERLAP: starts before transit ends)
  DRT leg:      17:35 - 17:50  (GAP: 8 min wait for DRT vehicle)

After fixing:
  Transit leg:  17:00 - 17:25  (unchanged)
  Walk leg:     17:25 - 17:30  (shifted forward to close overlap)
  DRT leg:      17:35 - 17:50  (GAP PRESERVED - 5 min waiting)
```

The 5-minute gap before the DRT leg is intentional: it's the real waiting time for the DRT vehicle to arrive, and it's accounted for in the itinerary's total duration and cost.

---

## 12. Filtering

### Filter Chain Order

DRT-relevant filters execute in this order:

```
1. DecorateWithDRT          <- FIRST: replaces car legs with DRT data
2. Group-by filters          <- Cluster similar itineraries
3. Transit cost filters      <- Remove dominated transit itineraries
4. Non-transit cost filters  <- Remove dominated non-transit itineraries
5. RemoveTransitIfStreetOnlyIsBetter  <- Compare transit vs walk/DRT
6. RemoveShortTransitItinerariesFilter <- Remove itineraries with too little transit
7. Paging / deduplication    <- Limit results
8. Final sort                <- Order by generalized cost
```

### RemoveShortTransitItinerariesFilter (minTransitDuration)

This custom filter removes an itinerary when **any** of its transit legs is shorter than the threshold (the per-leg rule, Abel, 09d0b067cf, 2026-04-17). It prevents itineraries with token transit usage (e.g., one bus stop) that exist only because DRT access/egress makes them technically feasible.

```
Config: minTransitDuration = 3m (router-config.json, all four environments)
Per request: planConnection.itineraryFilter.minTransitDuration (0 = off), spec intermodal-fixes F6

Example:
  Itinerary A: DRT (10min) + Bus (2min) + DRT (8min)         -> REMOVED (a 2 min leg)
  Itinerary B: DRT (10min) + Bus (12min) + Walk (5min)       -> KEPT
  Itinerary C: Walk + Metro (2min) + Metro (15min)           -> REMOVED (a 2 min leg)
```

### Per-request cost filters

`planConnection.itineraryFilter.transitCostLimit` sets OTP's `transitGeneralizedCostLimit` and
`transitVsDirectCostLimit` sets `removeTransitWithHigherCostThanBestOnStreetOnly`, which compares
transit with the best street-only itinerary (walking all the way, or OTP's direct DRT ride when DRT
is in `modes.direct`). Both are absent by default: the configuration or OTP's default applies.

### Walk-Only Competition for Direct DRT

Walk-only itineraries are NOT artificially removed when direct DRT is used. They compete naturally on cost and time. This was changed in commit f53cb0c592 - previously, walk-only results were removed (like they are for FLEXIBLE mode), but for DRT this was wrong because walking may genuinely be better for short distances.

---

## 13. DRT-Eligible Stops and Sibling Expansion

### drt_stops.txt

Each GTFS feed can include a `drt_stops.txt` file listing stops where DRT vehicles can pick up or drop off passengers:

```csv
stop_id
STOP_001
STOP_002
STOP_003
```

During graph build, `DrtStopsModule` reads this file and stores the eligible stops in the `TimetableRepository`. At routing time, only these stops are considered for DRT access/egress (walk-accessible stops are added separately as fallback).

### Sibling Stop Expansion

When a DRT-eligible stop belongs to a parent station (e.g., a platform within a train station), the DRT access/egress is automatically expanded to all sibling stops:

```
DRT-eligible stop: Platform_1 (parent: Central_Station)
Siblings: Platform_1, Platform_2, Platform_3

Instead of calling Shotl API 3 times, OTP:
1. Calls Shotl for DRT origin -> Platform_1
2. Creates copies for Platform_2 and Platform_3 with added walk transfer time
```

This reduces API calls while ensuring all platforms in a station are reachable.

### Build-Time Validation

The DRT street search never drives into a stop: like a car pick-up it drives to a street, the
passenger leaves the vehicle and walks to the stop (access), or walks from the stop to where the
vehicle waits (egress). Stations and most bus stops are linked to footways, platforms or
sidewalks, so whether the stop's own link allows cars says nothing about DRT.

During graph build, `DrtStopsModule.validateDrivableStreetLinks()` measures, for every
DRT-eligible stop, the walk on this graph's streets to the nearest **car point** — a street
vertex a car can both drive into and out of (`DrtStopCarReach`, a Dijkstra over walkable edges
that never passes through another stop), in both directions (car point → stop for access, stop →
car point for egress):

- one INFO summary: stops within 50 m, within 150 m, farther (up to 500 m), with no car point
  within 500 m (never served by DRT), and without a street vertex;
- one WARN line per stop farther than 150 m, with both walks and the car point's coordinates (where
  the vehicle would stop: place the virtual stop by that road, or fix the stop's linking in OSM);
- one WARN line per stop with no car point within 500 m or no street vertex.

Barcelona (2026-10-19, local graph): of 159 FGC/Rodalies DRT stops, 101 are within 50 m, 50
within 150 m and 8 at 152–181 m; none unreachable. A TMB test set added La Sagrera `3:1.930`
(L9/L10), linked to an isolated path (the walk reaches 3 points) although a road is 4 m away:
DRT can never serve it until its linking/OSM is fixed. When a stop is unreachable, the warning
says how many street points the walk reached (few = isolated path).

---

## 14. Caching (Per-Request)

### PerRequestDemandResponsiveTransportationService

Each HTTP request gets its own cache (`ConcurrentHashMap`). This prevents duplicate Shotl API calls within a single routing request (e.g., same stop queried for access and then again for decoration).

### Cache Key

The cache key (`DrtEstimateRequest`) rounds coordinates and time to increase hit rate:

```
Coordinates: rounded to ~10m precision (4 decimal places)
Pickup time: rounded to 5-minute intervals
Dropoff time (an access timed to its train): exact to the second, so each train keeps its own ride
```

A call that failed the request (§6, "Estimate failures") is cached as no estimate for the rest of
the request, and its failure is kept for the routing error.

### Cache Lifetime

The cache lives only for the duration of one HTTP request (`@HttpRequestScoped`). There is no cross-request caching - each new routing request starts fresh.

---

## 15. GraphQL Response

### DRTEstimate Type

When a leg is a DRTLeg, the `drtEstimate` field is populated:

```json
{
  "legs": [
    {
      "mode": "CAR",
      "startTime": "2025-03-15T09:10:30+02:00",
      "endTime": "2025-03-15T09:22:00+02:00",
      "generalizedCost": 960,
      "drtEstimate": {
        "id": "ride-789",
        "code": "ABC123",
        "estimatedPickupTime": "2025-03-15T09:12:00+02:00",
        "estimatedDropoffTime": "2025-03-15T09:21:30+02:00",
        "scheduledPickupPlace": {
          "location": { "latitude": 41.3855, "longitude": 2.1730 },
          "name": "Main Street Stop"
        },
        "scheduledDropoffPlace": {
          "location": { "latitude": 41.3905, "longitude": 2.1648 },
          "name": "Park Avenue"
        },
        "vehicleId": "vehicle-001",
        "passengers": { "regular": 1, "wheelchair": 0 }
      }
    },
    {
      "mode": "BUS",
      "startTime": "2025-03-15T09:25:00+02:00",
      "endTime": "2025-03-15T09:45:00+02:00"
    }
  ]
}
```

Note: the leg `mode` remains `"CAR"` even for DRT legs. The presence of `drtEstimate` distinguishes it from regular car legs.

### Walking and Waiting Fields

Besides the fields in the example, the GTFS API (`schema.graphqls`) exposes:

| Field | Type | Meaning |
|-------|------|---------|
| `DRTEstimate.pickupWalkingSeconds` | Int | Seconds the user walks from origin/station to the vehicle pickup point |
| `DRTEstimate.dropoffWalkingSeconds` | Int | Seconds the user walks from the vehicle dropoff point to the destination/station |
| `DRTEstimate.waitingSeconds` | Int | Seconds the user waits at the pickup point for the vehicle (§21) |
| `Itinerary.drtWaitingTime` | Long | Sum of `waitingSeconds` over the DRT legs of the itinerary, in seconds; not part of `waitingTime` |

Of these, the Transmodel API has `DRTEstimate.waitingSeconds` only.

### Timestamps

- `estimatedPickupTime` and `estimatedDropoffTime` are ISO-8601 with timezone (using the transit model timezone)
- `desiredPickupTime` and `desiredDropoffTime` are Unix epoch seconds (Long)

---

## 16. Configuration

### router-config.json

```json
{
  "demandResponsiveTransportationServices": [
    {
      "type": "shotl-demand-responsive-transportation",
      "enabled": true,
      "estimationsURL": "http://rides-api.shotl.svc.cluster.local/",
      "areasURL": "http://areas-api.shotl.svc.cluster.local/",
      "providerName": "Shotl"
    }
  ],
  "routingDefaults": {
    "itineraryFilters": {
      "minTransitDuration": "3m"
    }
  }
}
```

**Access/egress limits per environment** (the cap of `drt.accessEgress`, §2):

| Environment config | WALK max duration | DRT max duration | DRT max stop count |
|--------------------|-------------------|------------------|--------------------|
| `config/local`, `config/docker-local` | 10 min (`maxDurationForMode.WALK`) | 30 min (`maxDurationForMode.DEMAND_RESPONSIVE_TRANSPORTATION`) | 500 (`maxStopCountForMode`) |
| `config/staging`, `config/production` | 45 min (OTP default) | 45 min (OTP default) | 500 (OTP default) |

**Feed service end (F11).** The GTFS graph-build step logs each feed's last service date from
`calendar`/`calendar_dates`, and the last date the graph keeps within `transitServiceEnd`. The
server exposes on the actuator's Prometheus endpoint (`FeedServiceEndMetrics`):

- `otp_drt_feed_service_end_seconds{feed}`: the end of the feed's last service day in the graph;
- `otp_drt_graph_service_end_seconds`: the end of the graph's last service day;

both in epoch seconds, a service day ending at the start of the next one in the graph's time zone.
No alert reads them yet (an infrastructure follow-up).

`areasURL` is optional. Without it the journey-availability pre-filter (§22) is disabled.

Request tracing (`server.traceParameters`, upstream OTP) is on in every `config/*/router-config.json`:

```json
"server": {
  "traceParameters": [
    { "httpRequestHeader": "X-Request-Id", "httpResponseHeader": "X-Request-Id",
      "logKey": "correlationId", "generateIdIfMissing": false }
  ]
}
```

### HTTP Client Configuration

The Dagger module (`DemandResponsiveTransportationServicesModule`) creates a shared HTTP client with:
- **Max 40 total connections** (increased from default)
- **20 connections per host** (increased from default 5)
- Rationale: DRT API calls happen in parallel during access shifting and leg decoration

### Reluctance Defaults

| Parameter | Default | Effect on DRT |
|-----------|---------|---------------|
| `walkReluctance` | 2.0 | Higher = walk portions of DRT more expensive |
| `carReluctance` | 1.0 | Higher = DRT ride portion more expensive |
| `waitReluctance` | 1.0 | Higher = waiting at transit stops penalized more |

These can be overridden per-request via GraphQL or server-wide in `router-config.json`.

---

## 17. Worked Examples

### Example 1: Access DRT + Transit + Walk Egress

**Scenario**: User at home (suburban area), wants to reach downtown office. Bus stop 2km away.

```
Request: depart at 08:00, accessMode: DRT, egressMode: WALK

Phase 1 - Street Routing:
  A* finds car path: Home -> Bus Stop X (2.1km, 4 min by car)
  Bus Stop X is in drt_stops.txt -> eligible

Phase 2 - Access Estimate (margin 0, transfer slack 120 s):
  Shotl API call: pickup at Home, dropoff at Bus Stop X, desired 08:00
  Response:
    expected_pickup: 08:07
    expected_dropoff: 08:15
    pickup_walking: 60s (walk to nearby pickup point)
    dropoff_walking: 30s (walk from dropoff to bus stop platform)

  Access Adapter:
    wait = 08:07 - (08:00 + 60s) = 360s
    door to platform = 60 + 360 + 480 + 30 = 930s (08:15:30)
    RAPTOR duration = 930 - 120 (slack, added back by RAPTOR) = 810s
    cost = (60 + 30) * 2.0 + 360 * 1.0 + 480 * 1.0 = 1020 cost-seconds

Phase 3 - Raptor:
  Boards buses departing from 08:15:30 (no departure shift, no hidden slack)
  Finds: Bus 42 departing 08:20, arriving downtown 08:45
  Walk from downtown stop to office: 3 min

Phase 4 - Decoration:
  Access re-timed to Bus 42: asked by drop-off 08:20 - 0 - 30s = 08:19:30
  Answer: pickup 08:10, drop-off 08:18 (the passenger leaves at 08:09, after 08:00 -> serves)
  No egress car leg to decorate (walk egress)

Result:
  08:09 -> 08:10 Walk to DRT pickup (60s)
  08:10 -> 08:18 DRT ride
  08:18 -> 08:18:30 Walk from DRT dropoff to bus stop (30s)
  08:20 -> 08:45 Bus 42
  08:45 -> 08:48 Walk to office
```

### Example 2: Transit + DRT Egress (Connection Missed)

**Scenario**: User takes train, needs DRT from station to home. DRT is busy.

```
Phase 3 - Raptor produces:
  Train arrives at station: 17:30
  A* car egress: Station -> Home, estimated 6 min by car

Phase 4 - Decoration:
  Passenger arrives at station: 17:30
  Walk to car pickup point: 2 min -> car leg starts at 17:32
  Shotl API call: pickup at Station, dropoff at Home, desired pickup 17:32 (start of the car leg)
  Response:
    expected_pickup: 17:25 (!!!)
    expected_dropoff: 17:35

  Final legs check (no tolerance):
    Passenger at pickup: 17:32 (+ egressBufferSeconds)
    DRT expected pickup: 17:25 < 17:32 -> the connection is missed

  Result: itinerary flagged for deletion
  Reason: Shotl scheduled the vehicle before the passenger could possibly be there
```

### Example 3: Direct DRT vs Walking (Short Distance)

**Scenario**: 500m trip, user requests direct DRT.

```
Direct Street Router:
  Car path: 500m, 1 min by car
  Walk path: 500m, 6 min walk

Direct DRT Shifting:
  Shotl API: pickup at origin, dropoff at destination
  Response:
    expected_pickup: +10 min (vehicle en route from elsewhere)
    ride duration: 90s
    pickup_walking: 45s
    dropoff_walking: 20s

  The vehicle picks up 600s after the requested departure; the passenger leaves 45s before
  it (555s after the requested departure), so there is no wait and none is charged (§7).
  DRT cost = (45 + 20) * 2.0 + 90 * 1.0 = 220 cost-seconds (formula in §9)
  DRT trip = 45s walk + 90s ride + 20s walk = 155s, arriving 710s (11.8 min) after the
  requested departure

Walk itinerary:
  Walk cost = 360s * 2.0 = 720 cost-seconds
  Walk total time = 6 min

Filter chain comparison:
  Walk: arrives 6 min after the requested departure, 720 cost
  DRT: arrives 11.8 min after it, 220 cost (no access/egress penalty applies, §10)

  Walk arrives first (6 min vs 11.8 min); DRT costs less (220 vs 720)
  Which of the two is returned is decided by the filter chain (§12)
```

### Example 4: Evening DRT Egress (When DRT Shines)

**Scenario**: 21:30, sparse bus service, 1.4km walk from last stop to home.

```
Without DRT:
  Bus 84 -> arrive station 22:00 -> walk 1.4km (19 min) -> home 22:19
  Total: 49 min, long uncomfortable walk at night

With DRT egress:
  Bus 22 -> arrive station 21:40 -> DRT pickup 21:43 -> home 21:51
  DRT details:
    pickup_walking: 45s (walk to nearby pickup point)
    ride: 360s (6 min)
    dropoff_walking: 30s

  DRT cost = (45 + 30) * walkReluctance + waitingSeconds * waitReluctance + 360 * carReluctance
             (formula in §9; waitingSeconds runs from the passenger reaching the pickup point
              to the vehicle pickup)

Pareto comparison:
  Bus 84 + Walk: arrives 22:19, cost includes the long walk at 2.0 reluctance
  Bus 22 + DRT:  arrives 21:51, cost includes the DRT egress; no access/egress penalty (§10)

  DRT arrives 28 min earlier -> not dominated on arrival time
  -> DRT survives Pareto filtering and is offered to user
```

### Example 5: Multiple Siblings at a Train Station

**Scenario**: DRT to a train station with 4 platforms.

```
drt_stops.txt contains: Platform_1 (parent: Central_Station)

Phase 2 - Access Shifting:
  1. Shotl API call: origin -> Platform_1
     Response: pickup delay 5min, ride 8min, walk_to_pickup 60s, walk_from_dropoff 30s

  2. Sibling expansion:
     Platform_2: same DRT estimate + 90s walk transfer (Platform_1 -> Platform_2)
     Platform_3: same DRT estimate + 120s walk transfer
     Platform_4: same DRT estimate + 60s walk transfer

  Result: 4 access entries, only 1 Shotl API call

  Platform_1: duration = 60 + 480 + 30 = 570s
  Platform_2: duration = 60 + 480 + 30 + 90 = 660s (extra walk to sibling)
  Platform_3: duration = 60 + 480 + 30 + 120 = 690s
  Platform_4: duration = 60 + 480 + 30 + 60 = 630s
```

---

## 18. Key Source Files

### DRT Extension Package

| File | Purpose |
|------|---------|
| `ext/demandresponsivetransportation/DecorateWithDRT.java` | Post-Raptor filter: decorates egress/direct car legs with Shotl data |
| `ext/demandresponsivetransportation/DemandResponsiveTransportationAccessShifter.java` | Pre-Raptor: estimates each DRT access (leave-at by pickup, arrive-by by drop-off, late ones dropped) for RAPTOR's duration and cost |
| `ext/demandresponsivetransportation/DemandResponsiveTransportationAccessAdapter.java` | Wraps access/egress with real DRT timing and cost data |
| `ext/demandresponsivetransportation/DemandResponsiveTransportationService.java` | Service interface for DRT providers |
| `ext/demandresponsivetransportation/CachingDemandResponsiveTransportationService.java` | Base class with error handling and logging |
| `ext/demandresponsivetransportation/PerRequestDemandResponsiveTransportationService.java` | Per-HTTP-request cache layer |
| `ext/demandresponsivetransportation/model/DRTLeg.java` | StreetLeg subclass with Shotl estimate and cost computation |
| `ext/demandresponsivetransportation/service/shotl/ShotlService.java` | Shotl HTTP API client |
| `ext/demandresponsivetransportation/service/shotl/ShotlArrivalEstimateResponse.java` | Shotl API response record |
| `ext/demandresponsivetransportation/service/shotl/ShotlTimeEstimateRequest.java` | Shotl API request record |
| `ext/demandresponsivetransportation/service/shotl/ShotlApiResponse.java` | Raw Shotl API response wrapper |
| `ext/demandresponsivetransportation/service/shotl/ShotlBusinessRejectionException.java` | Exception for Shotl business rejections |
| `ext/demandresponsivetransportation/DrtIoExecutor.java` | Shared I/O thread pool (20 threads) for concurrent Shotl API calls |
| `ext/demandresponsivetransportation/DrtLogContext.java` | Carries the caller's log MDC (`correlationId`) to DRT worker threads |
| `ext/demandresponsivetransportation/JourneyAvailabilityFilter.java` | Pre-filters DRT stops with the areas journey-availability call (one call for access + egress) |
| `ext/demandresponsivetransportation/DrtEstimateRequest.java` | Cache key (rounded coords + time) |
| `ext/demandresponsivetransportation/DrtRequestContext.java` | Enum: ACCESS_SHIFTING, EGRESS_SHIFTING, LEG_DECORATING, DIRECT_SHIFTING |
| `ext/demandresponsivetransportation/DrtStopsModule.java` | Graph build: loads drt_stops.txt, reports each stop's car reach |
| `ext/demandresponsivetransportation/DrtStopCarReach.java` | Walk from a DRT stop to the nearest point a vehicle can drive in and out of |
| `ext/demandresponsivetransportation/DrtStopsDataReader.java` | Reads drt_stops.txt from GTFS feeds |
| `ext/demandresponsivetransportation/DemandResponsiveTransportationServiceParameters.java` | Config record: enabled, estimationsURL, providerName, areasURL |
| `ext/demandresponsivetransportation/JourneyAvailabilityFilter.java` | Pre-Raptor filter: drops DRT stops whose journey the provider cannot serve (§22) |
| `ext/demandresponsivetransportation/JourneyAvailabilityService.java` | Service interface for the journey-availability check |
| `ext/demandresponsivetransportation/service/shotlareas/ShotlAreasService.java` | Shotl areas HTTP client (`journey-availability` endpoint) |
| `ext/demandresponsivetransportation/service/shotlareas/JourneyAvailabilityRequest.java` | Journey-availability request record |
| `ext/demandresponsivetransportation/service/shotlareas/JourneyAvailabilityResponse.java` | Journey-availability response record |
| `ext/demandresponsivetransportation/configure/DemandResponsiveTransportationServicesModule.java` | Dagger DI module with HTTP client setup |

### Modified Core OTP Files

| File | DRT-Related Changes |
|------|-------------------|
| `routing/algorithm/RoutingWorker.java` | Direct DRT shifting, temporal overlap fixing |
| `routing/algorithm/filterchain/ItineraryListFilterChainBuilder.java` | DRT decorator as first filter |
| `routing/algorithm/mapping/RouteRequestToFilterChainMapper.java` | Creates DecorateWithDRT filter |
| `routing/algorithm/mapping/RaptorPathToItineraryMapper.java` | Converts access DRT adapter to DRTLeg |
| `routing/algorithm/raptoradapter/router/TransitRouter.java` | DRT stop filtering, journey-availability pre-filter, sibling expansion, egress reluctance |
| `routing/api/request/StreetMode.java` | DEMAND_RESPONSIVE_TRANSPORTATION mode definition |
| `routing/api/request/DemandResponsiveExtData.java` | DRT request parameters |
| `routing/api/request/Passengers.java` | Regular + wheelchair passenger counts |
| `routing/api/request/PassengerFareType.java` | Fare type for pricing |
| `routing/algorithm/filterchain/filters/transit/RemoveShortTransitItinerariesFilter.java` | minTransitDuration filter |

### GraphQL API Files

| File | Purpose |
|------|---------|
| `apis/gtfs/schema.graphqls` | DRTInput, DRTEstimate, DRT modes |
| `apis/gtfs/datafetchers/DRTEstimateImpl.java` | Resolves DRTEstimate fields |
| `apis/gtfs/datafetchers/LegImpl.java` | Exposes drtEstimate on legs |
| `apis/gtfs/mapping/routerequest/RouteRequestMapper.java` | Parses DRT input from GraphQL |
| `apis/gtfs/model/DRTGeoLocation.java` | GraphQL geo model |
| `apis/gtfs/model/DRTScheduledGeoLocation.java` | GraphQL scheduled location model |
| `apis/gtfs/model/DRTPassengers.java` | GraphQL passengers model |
| `apis/transmodel/mapping/TripRequestMapper.java` | Transmodel API DRT input parsing |

### Configuration

| File | Purpose |
|------|---------|
| `standalone/config/routerconfig/DemandResponsiveTransportationServicesConfig.java` | Parses DRT services from router-config.json |
| `standalone/config/routerconfig/services/ShotlConfig.java` | Parses one Shotl service entry: enabled, estimationsURL, providerName, areasURL |
| `config/staging/router-config.json` | Staging environment config (Shotl URL, minTransitDuration) |

---

## 19. Design improvement opportunities

The design improvement opportunities are in
[`DRT_Improvement_Opportunities.md`](DRT_Improvement_Opportunities.md). That file is a backlog,
not a set of working rules: apply none of it unless asked.

---

## 20. Performance: Current Optimizations and Improvement Opportunities

### 20.1 The Core Performance Challenge

Every DRT routing request triggers **multiple HTTP calls to the external Shotl API** — one per transit stop (access shifting), one per car leg per itinerary (decoration), and one per direct car leg. A single user request can produce **20-50+ Shotl API calls**, each with up to 60 seconds timeout. This external dependency dominates the request latency.

### 20.2 Current Optimizations

#### Connection Pooling

The Dagger module creates a shared `OtpHttpClient` (singleton) with increased limits:

```
Max total connections:  40  (default was lower)
Max per-host:           20  (default was 5)
```

This prevents connection pool starvation when many parallel DRT API calls target the same Shotl host. Without this, the default 5-per-host limit would serialize most requests, since all calls go to the same Shotl endpoint.

#### Per-Request Cache with Key Rounding

`PerRequestDemandResponsiveTransportationService` maintains a `ConcurrentHashMap` per HTTP request. The cache key (`DrtEstimateRequest`) applies rounding to increase hit rate:

```
Coordinates: rounded to ~10m precision  (4 decimal places)
Pickup time: rounded to 5-minute intervals  (seconds / 300 * 300)
```

This means two access legs to nearby stops (within 10m) requested within the same 5-minute window share a single API call. Example cache hit scenario:

```
Access to Stop_A at (41.38512, 2.17340), pickup 08:02 -> key: (41.3851, 2.1734, 08:00)
Access to Stop_B at (41.38518, 2.17345), pickup 08:03 -> key: (41.3852, 2.1735, 08:00)
  -> cache MISS (coordinates differ at 4th decimal)

Access to Stop_C at (41.38514, 2.17342), pickup 08:04 -> key: (41.3851, 2.1734, 08:00)
  -> cache HIT (same rounded key as Stop_A)
```

The cache lives only for the duration of one HTTP request — no cross-request caching exists.

#### Sibling Stop Expansion (API Call Avoidance)

When a DRT-eligible stop belongs to a parent station, the DRT estimate is computed once and reused for all sibling stops with only a walk transfer adjustment:

```
Parent station: Central_Station (4 platforms)
DRT-eligible: Platform_1

API calls without optimization: 4 (one per platform)
API calls with sibling expansion: 1 (Platform_1 only)
Savings: 3 API calls (75% reduction per station)
```

This is especially impactful for large stations (e.g., train stations with 8-12 platforms).

#### Dedicated I/O Thread Pool (DrtIoExecutor)

DRT API calls are I/O-bound (threads block waiting for HTTP responses), so `parallelStream()` — which sizes its pool to CPU core count via `ForkJoinPool` — was the wrong tool. On a single-core machine, `parallelStream()` runs everything sequentially, even though the CPU is idle while waiting for responses.

`DrtIoExecutor` provides a shared fixed thread pool of **20 daemon threads** (matching `DRT_MAX_CONN_PER_ROUTE`) using `CompletableFuture.supplyAsync(..., io)`. This ensures concurrent Shotl API calls regardless of CPU core count.

| Phase | Parallelism Strategy | Details |
|-------|---------------------|---------|
| **Top-level routing** | `CompletableFuture.allOf()` | Direct, Flex, and Transit routing run concurrently |
| **Access/egress fetch** | `CompletableFuture.allOf()` | Access and egress computed in parallel |
| **Access shifting** | `CompletableFuture` + `DrtIoExecutor` | All access entries shifted concurrently on I/O pool |
| **Leg decoration** | `CompletableFuture` + `DrtIoExecutor` | Distinct estimate requests across all itineraries fetched concurrently on I/O pool; results applied to the itineraries without I/O |
| **Direct DRT shifting** | `CompletableFuture` + `DrtIoExecutor` | All direct itineraries shifted concurrently on I/O pool |

#### Skip Already-Decorated Legs

`DecorateWithDRT` checks `leg instanceof DRTLeg` and skips the leg, both when it collects the estimate requests (`decorateWithDeduplication()`) and when it applies them (`decorateLegFromEstimates()`). This avoids redundant API calls for access legs that were already converted to DRTLeg during the `RaptorPathToItineraryMapper` phase.

### 20.3 API Call Count Analysis

Understanding the total API calls per request is critical for capacity planning:

```
Typical request: accessMode=DRT, egressMode=DRT, directMode=DRT

Phase 2 - Access Shifting:
  10 DRT-eligible stops found by A* (after drt_stops.txt filtering)
  3 stops in stations with siblings -> 3 API calls (expanded to 8 total entries)
  7 standalone stops -> 7 API calls
  Total: 10 API calls (parallel)

Phase 5 - Direct DRT Shifting:
  1 direct car itinerary with 1 car leg
  Total: 1 API call (direct itineraries are shifted concurrently)

Phase 4 - Leg Decoration:
  Raptor produces 5 itineraries, each with 1 egress car leg
  Access legs already decorated -> skipped
  Total: 5 API calls (parallel)
  Some may hit per-request cache if egress coordinates are similar

Grand total: ~16 API calls per user request
Worst case (many stops, many itineraries): 30-50+ calls
```

### 20.4 Performance Improvement Opportunities

#### 20.4.1 60-Second Timeout Is Too High (High Impact, Low Effort)

**Current**: `API_TIMEOUT = Duration.ofSeconds(60)`. The comment says "kept short", but 60 seconds is extremely long for a user-facing routing request. If Shotl is slow, 10 parallel access shifting calls each blocking 60 seconds means the user waits a full minute before getting any response.

**Suggestion**: Reduce to 10-15 seconds. A DRT estimate that takes longer than 15 seconds to compute is unlikely to be useful to the user. Combine with the circuit breaker from item 19.6 of `DRT_Improvement_Opportunities.md` to fast-fail after repeated timeouts.

```
Impact: Worst-case latency drops from 60s to 10-15s per phase
Risk: Some valid but slow Shotl responses get dropped (fallback: no DRT offered)
```

#### 20.4.2 Direct DRT Shifting Is Sequential — IMPLEMENTED

**Implemented**: `RoutingWorker.shiftDirectDrtItineraries()` now uses `CompletableFuture.supplyAsync()` with the shared `DrtIoExecutor` thread pool to shift all direct itineraries concurrently, instead of the previous sequential `for` loop.

#### 20.4.3 No Cross-Request Caching (Medium Impact, Medium Effort)

**Current**: Each HTTP request starts with an empty cache. Two users requesting similar routes at similar times each generate their own full set of API calls.

**Suggestion**: Add an optional short-lived cross-request cache (e.g., 2-minute TTL, bounded by size) sitting in front of the per-request cache. The per-request cache ensures unique estimation IDs per request; the cross-request cache stores the *timing data* (pickup delay, ride duration, walking seconds) which are reusable across requests.

```
Request 1 (08:01): origin A -> stop X -> Shotl API (cache miss) -> 350ms
Request 2 (08:02): origin A -> stop X -> cross-request cache HIT -> 0ms

Savings: Eliminates redundant calls for popular origin-stop pairs
Risk: Responses may be slightly stale (2 min window)
Mitigation: Use cross-request cache only for timing/cost estimation,
            always call Shotl for the final estimation ID used in booking
```

One concern is that Shotl estimates contain an `id` field that may be used for booking. If the cached `id` is reused for a different user's booking, it could cause issues. The cross-request cache should either strip the `id` field or only cache the timing/duration data, not the full response.

#### 20.4.4 Nested parallelStream() Can Oversubscribe the ForkJoinPool — IMPLEMENTED

**Implemented**: All three `parallelStream()` levels in `DecorateWithDRT` and the `parallelStream()` in `DemandResponsiveTransportationAccessShifter` have been replaced with `CompletableFuture.supplyAsync()` using the shared `DrtIoExecutor` thread pool (20 I/O threads). The innermost `parallelStream()` on legs was replaced with a sequential `stream()` since itineraries typically have only 1-2 car legs. This eliminates the `ForkJoinPool` bottleneck that caused all Shotl API calls to run sequentially on single-core deployments.

#### 20.4.5 Shotl API Batch Endpoint — IMPLEMENTED

**Implemented** (docker-compose `docs/features/intermodal-batch-estimates.md`): access shifting sends every unique access estimate in **one** `POST v3/drt/time-estimations/batch`, and `DecorateWithDRT` sends every unique leg in a second one, so a search makes two calls instead of 16-50. The request carries the shared fields once (`area_id`, `user_id`, `ride_type`, `passengers`, `passenger_fare_type`, `pickup_shift`) and `items[{key, desired_pickup_location, desired_dropoff_location, desired_pickup_time | desired_dropoff_time}]`; the answer is `{success, data: {results: [{key, success, data | reason}]}}`, mapped back by key (a missing key or a rejection is `null`, as a single call would be).

- `DemandResponsiveTransportationService.arrivalTimesBatch` has a default that asks leg by leg on `DrtIoExecutor`, so other providers and the test stub keep working.
- `PerRequestDemandResponsiveTransportationService` answers cached legs itself and sends only its misses, once per rounded key.
- `CachingDemandResponsiveTransportationService`: a 404/405 from rides (no batch route yet) falls back to single calls and tries batches again 10 minutes later; any other batch failure leaves every leg of that phase without an estimate (no retry leg by leg). `OTP_DRT_BATCH_ESTIMATIONS=false` in the environment turns batches off.
- The direct DRT shift stays single (one leg).

#### 20.4.6 Eagerly Filter Unreachable Stops Before API Calls (Low-Medium Impact, Low Effort)

**Current**: After A* finds car-reachable stops and `drt_stops.txt` filtering is applied, all remaining stops get Shotl API calls during access shifting. Some of these stops may be very far away (long car routes found by A*) and unlikely to produce competitive itineraries.

**Suggestion**: Add a pre-filter based on straight-line distance or A* cost before calling Shotl. For example, skip stops where the A* car cost already exceeds a configurable threshold (e.g., 30 minutes by car). These stops are unlikely to produce competitive DRT itineraries, so the API call is wasted.

```
Before: 15 DRT-eligible stops -> 15 API calls
After filter (max 15 min car access): 8 stops -> 8 API calls
Savings: 7 unnecessary API calls avoided
```

#### 20.4.7 INFO-Level Logging on Hot Path (Low Impact, Trivial Effort)

**Current**: The per-call lines in `CachingDemandResponsiveTransportationService.arrivalTimes()` (`API CALL`, `API RESPONSE`) and in `ShotlService` are logged at `DEBUG`. The per-estimate and per-leg lines are logged at `INFO`: in `DemandResponsiveTransportationAccessShifter.shiftTime()`, in `DecorateWithDRT` and in `RoutingWorker.shiftDirectDrtItinerary()`. In production with many concurrent requests, this generates significant log volume.

```java
LOG.info("[DRT] ACCESS shift | from=({},{}) → ({},{}) | ...");        // per access estimate
LOG.info("[DRT] decoration estimate | from=({},{}) → ({},{}) | ..."); // per decoration estimate
LOG.info("[DRT] {} leg decorated | from=({},{}) → ({},{}) | ...");    // per decorated leg
LOG.info("[DRT] direct decoration | from=({},{}) → ({},{}) | ...");   // per direct leg
```

With 20+ API calls per request and 100+ concurrent users, this produces thousands of log lines per second.

**Suggestion**: Move the per-estimate and per-leg lines to `DEBUG` level. Keep `INFO` for summary-level logging (e.g., total calls made, total cache hits, total duration per request). Keep `WARN` for business rejections and errors.

#### 20.4.8 Per-Request Cache Has No Size Bound (Low Impact, Low Effort)

**Current**: The `ConcurrentHashMap` in `PerRequestDemandResponsiveTransportationService` grows unbounded within a request. For normal requests this is fine (16-50 entries), but a pathological request (very large search area, many stops) could create a very large map.

**Suggestion**: In practice this is unlikely to be a real problem since the cache is garbage-collected after each request. But if defensive coding is desired, add a max size check and stop caching after N entries (e.g., 200), falling through to direct API calls.

### 20.5 Performance Summary

| Optimization | Status | API Calls Saved | Latency Impact |
|-------------|--------|-----------------|----------------|
| Connection pooling (40/20) | Implemented | 0 (enables parallelism) | Prevents serialization bottleneck |
| Per-request cache (10m, 5min rounding) | Implemented | ~10-20% per request | Avoids near-duplicate calls |
| Sibling stop expansion | Implemented | 50-75% per multi-platform station | Significant for train stations |
| Dedicated I/O thread pool (DrtIoExecutor) | Implemented | 0 (enables true parallelism) | Concurrent Shotl calls regardless of CPU cores; fixes single-core sequential bottleneck |
| Parallel access shifting | Implemented | 0 (enables parallelism) | Shifts from N*latency to max(latency) |
| Parallel leg decoration | Implemented | 0 (enables parallelism) | Shifts from N*latency to max(latency) |
| Parallel direct DRT shifting | Implemented | 0 (enables parallelism) | Was sequential, now concurrent on I/O pool |
| Sequential legs within itinerary | Implemented | 0 (removes overhead) | Eliminates ForkJoinPool overhead for 1-2 car legs |
| Skip decorated legs | Implemented | ~30-50% of decoration calls | Avoids re-decorating access legs |
| **Reduce timeout to 10-15s** | **Not implemented** | 0 | **Worst case 60s -> 10-15s** |
| **Cross-request cache** | **Not implemented** | **50-80% for popular routes** | **Major reduction for repeat queries** |
| **Batch Shotl API endpoint** | **Not implemented** | **Collapses N calls to 1** | **Eliminates HTTP round-trip overhead** |
| **Pre-filter distant stops** | **Not implemented** | **20-50% of access calls** | **Fewer wasted API calls** |
| Move logging to DEBUG | Implemented for the API call and response lines; per-estimate and per-leg lines are `INFO` | 0 | Reduces I/O contention under load |

---

## 21. DRT waiting time

Waiting at the pickup point is part of a DRT leg's duration and cost (§9):
`DRTLeg.waitingSeconds = max(0, vehiclePickup - (legStart + walkToPickup))`, exposed as
`DRTEstimate.waitingSeconds` in both GraphQL APIs. Tests: `model/DRTLegWaitingTimeTest.java`.

- **Egress legs** are built with an explicit `legStartTime` (the 4-arg `DRTLeg`
  constructor), so the wait is inside the leg. The cost counts it from when the passenger sets
  off from the transit stop (the start of the street walk the final legs replace by the
  provider's walk), so every second after the arrival is charged once.
- **Access and direct legs** use the 3-arg constructor, which back-computes the start time with
  zero waiting (direct: the passenger leaves in time for the pickup, no wait is charged, §7). Gaps before an access `DRTLeg` can therefore still exist, which is why
  `fixTemporalOverlaps` (§11) keeps its gap-preserving logic.
- **Before RAPTOR** the access adapter counts the wait at the pickup once, inside its duration
  (§4, F1). **After RAPTOR** an access timed to its train has no wait at the pickup: the passenger
  leaves pickup − walk before; the time between the requested time and leaving is not a wait (§6,
  accepted approximation). An access that keeps its before-RAPTOR estimate keeps that wait in its
  cost.

---

## 22. Journey-Availability Pre-Filter

### What It Does

For DRT access and egress, `JourneyAvailabilityFilter` asks the Shotl areas service which journeys
the provider can serve, and drops the stops whose journey is not available. It makes one batch
HTTP call per access or egress search. A dropped stop gets no Shotl rides call in access shifting
and no DRT access or egress path in Raptor.

### When It Runs

In `TransitRouter.fetchAccessEgresses()`, for the DRT mode only, right after the `drt_stops.txt`
filter (§3) and before access shifting (§4). One journey is checked per stop:

- Access: start of the car path (near the origin) -> stop coordinate
- Egress: stop coordinate -> start of the car path (near the destination; the egress search runs
  from the destination)

The call carries `drt.areaId` and `request.dateTime()` as the desired time. The filter is skipped,
and every stop kept, when no `areasURL` is configured or when the request has no `drt` data or no
`areaId`.

### Fail-Open

Every stop is kept when the call fails or returns no journeys, or when the response does not have
one entry per journey sent. A stop without a path state is kept without being checked.

### Endpoint, Classes and Configuration

`POST {areasURL}/journey-availability`, with a 10-second timeout. The request
(`JourneyAvailabilityRequest`) has `area_id`, `desired_time` (epoch seconds) and `journeys`, each
with `pickup_latitude`, `pickup_longitude`, `dropoff_latitude` and `dropoff_longitude`. The
response (`JourneyAvailabilityResponse`) has `journeys` in the same order, each with an
`available` flag.

- `JourneyAvailabilityFilter` and the `JourneyAvailabilityService` interface, in the extension
  package
- `service/shotlareas/ShotlAreasService`, the HTTP client
- `DemandResponsiveTransportationServicesModule.journeyAvailabilityService()` creates the client
  from the `areasURL` of the first configured service (§16)
- Tests: `JourneyAvailabilityFilterTest`, `service/shotlareas/JourneyAvailabilitySerializationTest`
