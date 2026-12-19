# Design Notes

This document records the main design decisions behind the OSM Graph Routing Engine, including the problem each decision addresses and the tradeoff it introduces.

## Scope

The project is intentionally a city-scale routing engine rather than a production navigation service.

The goal is to make the full routing pipeline inspectable:

```text
OSM XML
  -> parser
  -> directed road graph
  -> coordinate snapping
  -> route search
  -> turn restrictions
  -> directions
  -> GeoJSON API
```

The implementation favors readability, explicit tradeoffs, and reproducible benchmarks over planet-scale preprocessing.

## StAX instead of DOM

### Problem

OSM XML extracts can be large. Loading the full XML document into memory before processing it would add unnecessary memory pressure.

### Decision

Use Java StAX to process the XML as a stream.

The parser makes three passes:

1. nodes
2. ways
3. relations

The relation pass extracts supported turn restrictions.

### Tradeoff

Streaming keeps the XML itself out of memory, but the multi-pass design means the input file is read several times.

The first pass also stores every raw OSM node (an id and a coordinate pair) in a `HashMap`, because ways refer to nodes by id and a way can appear before or after its nodes in the file. Memory use during loading therefore grows with the number of raw nodes in the file, not with the size of the final road graph. That is the reason the second dataset is Manhattan only, described below.

## Directed adjacency-list graph

### Problem

Road networks are naturally directional. A two-way street can be traversed in either direction, while `oneway=yes` must only be traversed in one.

### Decision

Represent the routable network as a directed adjacency list:

```text
Map<Long, List<Edge>>
```

Two-way roads become two directed edges. One-way roads become one.

### Tradeoff

The representation is easy to inspect and works well at city scale, but Java object and `HashMap` overhead make it less memory-efficient than compact array-based graph layouts.

## Whole graph kept in memory

### Problem

The router needs fast access to adjacency lists during every search.

### Decision

Parse the selected city extracts at startup and keep the routable graph in memory.

### Tradeoff

Queries stay simple and fast, but the design does not scale cleanly to whole-country or planet-sized datasets.

London currently contains:

```text
64,844 routable nodes
113,656 directed edges
```

Manhattan contains:

```text
51,848 routable nodes
73,725 directed edges
```

A future large-scale implementation would likely remap OSM IDs to dense integer IDs and use compact arrays or another cache-friendly graph representation.

## Travel time instead of shortest distance

### Problem

Optimizing only physical distance produced unrealistic driving routes. A car could be sent through slower residential streets simply because the route was slightly shorter in metres.

### Decision

Use travel time as the routing cost:

```text
edge cost = metres / speed(roadType)
```

Each travel profile has its own road filter and speed table.

| Profile | Motorway | Primary | Residential | Living street |
|---|---|---|---|---|
| driving | 120 km/h | 60 km/h | 30 km/h | 10 km/h |
| walking | blocked | 5 km/h | 5 km/h | 5 km/h |
| cycling | blocked | 15 km/h | 15 km/h | 15 km/h |

### Tradeoff

This is more realistic than shortest-distance routing, but the speeds are still static. The engine does not currently model traffic or use the full set of OSM speed metadata.

## A* heuristic uses maximum speed

### Problem

A* needs a lower-bound estimate of remaining travel time. If the heuristic overestimates, A* can lose its optimal-path guarantee.

### Decision

Use:

```text
h(n) = haversine(n, target) / maxSpeed(profile)
```

Dividing by the maximum allowed speed gives an optimistic travel-time estimate and therefore keeps the heuristic admissible.

### Tradeoff

The heuristic is deliberately conservative.

For driving, the maximum speed is 120 km/h, which is much faster than most city streets. That weakens the heuristic and explains why A* gains less over Dijkstra for driving than for walking or cycling.

A safe city-specific maximum speed could make the heuristic tighter without sacrificing correctness.

The effect is visible on long driving routes. On the Tower Bridge to Hyde Park route, A* expands about 90% of the London graph (58,307 of 64,844 nodes) against about 96% for Dijkstra. See the single-route example in [Benchmarks.md](Benchmarks.md).

## Spatial grid for nearest-node lookup

### Problem

API requests use latitude and longitude rather than graph node IDs.

A linear scan across every graph node for every request would make coordinate snapping unnecessarily expensive.

### Decision

Partition space into a uniform grid using `0.01` degree cells, roughly 1 km at this scale.

To snap a coordinate, search the surrounding 3x3 cells first.

### Tradeoff

The lookup is normally O(k) in the number of nodes in nearby cells rather than O(N) across the full graph.

The grid is intentionally simple. An R-tree or another adaptive spatial structure would handle uneven node density more elegantly.

If the neighbouring cells are empty, the implementation falls back to a linear scan.

There is no maximum snapping distance. A coordinate far outside the loaded map snaps to the nearest node, however distant, instead of being rejected. That keeps the code simple, but it means a click in the wrong city is routed from the edge of the data rather than returning an error. A distance cut-off would be a small, sensible addition.

## Turn restrictions

### Problem

Shortest-path search over road geometry alone can produce illegal routes.

OpenStreetMap represents restrictions such as `no_left_turn` and `no_u_turn` through relations.

### Decision

During the third XML pass, read supported `type=restriction` relations and store them as:

```text
(fromNode, viaNode, toNode)
```

Both Dijkstra and A* check the restriction while expanding edges. The alternative-routes search uses the same A* implementation, so it applies restrictions too. The isochrone search does not.

### Why this mattered

The benchmark correctness check found a real A* bug on Manhattan.

A stale priority-queue entry could retain an outdated predecessor. That caused the turn-restriction check to evaluate the wrong approach direction and allowed an illegal turn.

The bug was fixed and a regression test was added:

```text
astarIgnoresStaleEntriesWhenCheckingRestrictions
```

### Tradeoff

The current search state is still node-based.

That means the engine cannot represent every path-dependent restriction exactly. A more complete solution would use an edge-based state or include the incoming edge in the search state.

The current parser also supports only `no_*` restrictions with a single via node. `only_*` restrictions and via-way restrictions are not yet supported.

## Dijkstra remains in the project

### Problem

A* is faster for point-to-point routing, so keeping Dijkstra might seem redundant.

### Decision

Keep both algorithms.

Dijkstra serves three purposes:

1. the same outward-search idea powers isochrones (the isochrone has its own search loop in `RouterService`, rather than calling the Dijkstra engine)
2. it provides a correctness reference for A*
3. it makes algorithmic tradeoffs measurable on identical route pairs

The benchmark verifies that Dijkstra and A* return the same travel-time cost on every tested pair.

That invariant already caught a real routing bug.

## Isochrone uses Dijkstra plus a convex hull

### Problem

An isochrone needs all locations reachable within a travel-time budget rather than one path to one destination.

### Decision

Run Dijkstra outward from the origin until the time limit is reached.

Then compute the convex hull of all reachable graph nodes and return that polygon as GeoJSON.

### Tradeoff

The convex hull is dependency-free and easy to compute, but it can overstate reachability around rivers, parks, and other gaps.

A concave hull or proper reachable-area polygon would better represent the shape of the network.

## Alternative routes use edge penalties

### Problem

Running A* repeatedly without changing the graph would return the same fastest route.

### Decision

After finding one route, make every directed edge on it cost 5 times more for the next search, then run A* again. Repeating this produces alternatives that differ more meaningfully from the routes before them.

The penalty only steers the search. The distance and travel time reported for each alternative are those of the route itself, measured with the normal speeds.

The penalised search is the same `AStarEngine` as ordinary routing, called with a set of penalised edges.

### Tradeoff

This is a simple diversity mechanism rather than a formal k-shortest-path algorithm.

It is easy to understand and works for the demo, but it does not provide the same theoretical guarantees as algorithms designed specifically for k-shortest paths. Alternatives often share the roads next to the origin and destination, because those roads are the only way in and out.

### Bugs this section used to hide

Alternatives were originally computed by a separate, copy-pasted A* loop inside `RouterService`. Reviewing the documentation against the code found two problems in that copy:

- It never received the stale-queue-entry fix described under turn restrictions, so it could still take a forbidden turn.
- It reported the penalised search cost as the route's travel time, so alternatives that reused roads from earlier routes looked several minutes slower than they were. In one walking example (Paddington to Covent Garden), the second alternative was reported as 71 min 7 s when its real travel time is 64 min 50 s, and the third as 78 min 34 s instead of 74 min 50 s.

Both are fixed by deleting the copy and sharing one implementation. Tests cover the reported time and the penalty's effect on the search.

## Multiple cities in one server

### Problem

The original engine was tested on London, but the routing code should not depend on a single map.

### Decision

Allow the server to load several OSM files at startup and address them through an optional `city` parameter.

A city ID is the file name without the `.osm` suffix.

For example:

```text
london.osm    -> london
manhattan.osm -> manhattan
```

The graph is not modified after loading, so request threads can read it concurrently without locking.

### Tradeoff

Every loaded graph consumes memory for the life of the process.

This is useful for comparing city networks but is not intended as a large multi-region production architecture.

## Manhattan only, not all of New York City

### Problem

The parser's first pass temporarily loads every raw OSM node into a `HashMap`.

A much larger New York extract would increase memory use substantially.

### Decision

Use Manhattan as the second benchmark city rather than loading Brooklyn and the other boroughs.

Manhattan already gives the router a dense one-way street network plus bridges and tunnels while keeping the graph size reasonably close to London.

### Tradeoff

The project has not been tested on the larger New York City dataset, so no claim is made that the current parser would handle it comfortably.

## No hosted demo

### Problem

The router parses its map at startup and keeps the complete road graph in memory.

That is a poor match for serverless deployment and the small free container tiers considered for hosting.

### Decision

Keep the reproducible local Docker workflow rather than shrinking the dataset just to fit a free hosted demo.

The bundled GIF shows the UI, and the project can be started locally with one Docker command.

### Tradeoff

Reviewers cannot click a public live instance.

A future deployment would make more sense on a persistent container host with enough memory for the full city extracts.

## Street-by-street directions

### Problem

A route needs to be readable, not only drawable.

### Decision

Walk along the path and group consecutive edges that share a road name into one line, such as `Follow Fleet Street for 470 m`, ending with `Arrive at destination`.

### Tradeoff

These are not full turn-by-turn instructions. The engine does not compute turn angles, so it never says "turn left", and it does not know about roundabout exits or lane guidance. Unnamed roads are shown as `road`. Adding turn instructions would mean comparing the bearing of consecutive edges at each junction.

## Built-in HTTP server

### Problem

The routing engine needs an API, but a web framework would be the largest dependency in a project of this size.

### Decision

Use the JDK's own `com.sun.net.httpserver` with a virtual-thread executor. Each request is handled on a cheap virtual thread, and the shared state is the read-only graph plus two `AtomicLong` counters.

### Tradeoff

There is no authentication, rate limiting, request logging or configurable port, and routing is a handful of manual `createContext` calls. Those are reasonable omissions for a local demo and not for a public service.

## Synthetic graph fallback

### Problem

A new user should be able to run the project without first downloading a large OSM file.

### Decision

If no map file is provided, start the server with a synthetic 15x15 grid.

### Tradeoff

The synthetic graph is only a convenience for setup and testing. Performance claims in the project are based on real OSM datasets instead.

## No preprocessing

### Problem

Production routing engines use substantial preprocessing to achieve extremely fast large-scale queries.

### Decision

This project does not use contraction hierarchies or another preprocessing pipeline.

It parses the raw city extract and searches the in-memory graph directly.

### Tradeoff

The implementation stays readable and makes Dijkstra and A* behavior easy to inspect, but query cost grows with graph size.

This is a deliberate city-scale design choice rather than a claim of production-scale routing performance.
