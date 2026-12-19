<div align="center">


# OSM Graph Routing Engine

[![Java 21](https://img.shields.io/badge/Java-21-orange?logo=openjdk)](https://openjdk.org/projects/jdk/21/)
[![Maven](https://img.shields.io/badge/Build-Maven-red?logo=apachemaven)](https://maven.apache.org/)
[![Docker](https://img.shields.io/badge/Docker-ready-blue?logo=docker)](https://www.docker.com/)
[![Tests](https://img.shields.io/github/actions/workflow/status/ad-kat/osm-routing-engine/build.yml?label=tests)](https://github.com/ad-kat/osm-routing-engine/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green)](LICENSE)

</div>

![Demo: routing in London and Manhattan, switching profile and algorithm, three alternative routes, an isochrone, and the city switcher](docs/demo.gif)

A Java 21 routing engine built directly on OpenStreetMap data. It parses raw OSM XML into an in-memory road graph, runs Dijkstra or A*, respects one-way roads and supported turn restrictions, and exposes driving, walking, and cycling routes through a GeoJSON REST API.

The engine is tested on real London and Manhattan road networks with up to **64,844 routable nodes, 113,656 directed edges, and 270 turn restrictions**.

The bundled Leaflet interface supports point-to-point routing, Dijkstra vs A* comparison, three alternative routes, isochrones, multiple travel profiles, and switching between London and Manhattan.

---

## What problem does this solve?

OpenStreetMap gives you raw geographic data, not a ready-to-query routing graph.

To answer a seemingly simple question like "what is the fastest route from A to B?", a router has to:

- parse OSM nodes, ways, and relations
- identify which ways are routable
- model road direction and travel profiles
- snap arbitrary coordinates to graph nodes
- respect one-way streets and turn restrictions
- search the graph efficiently
- convert the result into directions and GeoJSON

This project implements that pipeline from the raw OSM XML through the final REST response.

It also provides a controlled way to compare Dijkstra and A* on the same real road networks and verify that performance improvements do not change route correctness.

This is intentionally a city-scale routing engine rather than a replacement for production systems such as Valhalla, OSRM, or GraphHopper.

---

## Engineering decisions

### Stream OSM data instead of loading the XML tree

The parser uses **StAX** rather than DOM.

OSM extracts can be hundreds of megabytes or larger, so loading the entire XML document into memory would add unnecessary overhead. StAX processes one element at a time.

The parser makes three passes:

1. nodes
2. ways
3. relations

The third pass reads supported OSM turn restrictions.

### Store roads as a directed graph

The routable network is represented as a directed adjacency list:

```text
Map<Long, List<Edge>>
```

Two-way streets create edges in both directions. `oneway=yes` creates only the permitted direction.

This keeps the graph straightforward to inspect and search, although the object-heavy `HashMap` representation is intended for city-scale datasets rather than entire countries.

### Optimize travel time, not physical distance

My first version optimized shortest distance.

That produced unrealistic driving routes because a car could be sent through slower residential streets simply to save a small amount of distance.

The routing cost is now:

```text
edge cost = metres / speed(roadType)
```

Each travel profile has its own road filters and speeds:

| Profile | Motorway | Primary | Residential | Living street |
|---|---|---|---|---|
| driving | 120 km/h | 60 km/h | 30 km/h | 10 km/h |
| walking | blocked | 5 km/h | 5 km/h | 5 km/h |
| cycling | blocked | 15 km/h | 15 km/h | 15 km/h |

### Keep the A* heuristic admissible

A* uses:

```text
h(n) = haversine(n, target) / maxSpeed(profile)
```

Using the maximum possible speed gives an optimistic estimate of the remaining travel time, so the heuristic never overestimates and A* retains its optimal-path guarantee.

The tradeoff is that the driving heuristic is conservative. Dividing by 120 km/h gives relatively weak guidance on city streets, which is reflected in the benchmarks below.

### Use a spatial grid for coordinate snapping

API users provide latitude and longitude, not graph node IDs.

Scanning all 64,844 London graph nodes for every request would be wasteful, so the engine partitions the map into `0.01` degree spatial cells.

Nearest-node lookup searches the surrounding 3x3 cells first and only falls back to a full scan when necessary.

### Check turn restrictions during search

OpenStreetMap represents restrictions such as `no_left_turn` and `no_u_turn` as relations.

The parser converts supported restrictions into:

```text
(fromNode, viaNode, toNode)
```

Both Dijkstra and A* validate these restrictions while expanding the graph.

This caught a real correctness problem during benchmarking. A stale A* priority-queue entry could use an outdated predecessor and evaluate a turn restriction from the wrong approach direction. On Manhattan, that caused A* to take an illegal turn on 4 of 300 benchmark routes.

The bug is fixed and covered by:

```text
astarIgnoresStaleEntriesWhenCheckingRestrictions
```

More detailed implementation tradeoffs are documented in [docs/Design-notes.md](docs/Design-notes.md).

---

## Benchmarks

### Why London, and why Manhattan only

The engine keeps the whole graph in memory in `HashMap`s. London's 242 MB of XML (about 740k raw nodes) loaded fine, but a city 5 to 10 times larger would need several GB of heap. London is big enough to be a realistic road network, with one-way streets, turn restrictions and a river with limited crossings, and small enough to load in seconds on a laptop.

The engine itself is not tied to London. It loads any OSM XML extract. For a second city I chose Manhattan, a dense one-way grid with bridge and tunnel crossings, which stresses the router differently from London's irregular streets.

**Design decision: Manhattan only, no Brooklyn.** I deliberately limited the New York dataset to Manhattan and left out Brooklyn and the other boroughs. Adding them would make the graph considerably larger, so it would need more memory, and the parser's first pass loads every raw OSM node into a `HashMap`, so the loading code may struggle on a much bigger file. I have not tried it. Manhattan alone is already a recognisable, dense network and keeps both datasets at a comparable size.

### Datasets

| | London | Manhattan |
|---|---|---|
| Source | OpenStreetMap via the Overpass API | OpenStreetMap via the Overpass API |
| Area | Central London, 51.48 to 51.54 N, -0.20 to -0.10 E | All of Manhattan (the New York County boundary), 40.68 to 40.88 N, -74.05 to -73.91 E, with the extent reaching slightly past Manhattan Island itself |
| Extract date | 2026-08-03 | 2026-12-19 |
| File size | 242 MB | 38 MB |
| Raw OSM nodes in file | 739,470 | 180,256 |
| Routable graph | 64,844 nodes, 113,656 directed edges | 51,848 nodes, 73,725 directed edges |
| Turn restrictions applied | 270 | 229 |

File size and raw node count are not comparable between the two. The London file is a bounding-box download with every object and its edit metadata. The Manhattan file comes from an area query that returns only roads, their nodes and turn restrictions, with no metadata.

The graph rows are the fair comparison. Manhattan's graph is about 80% of London's node count.

### Graph loading

| | London | Manhattan |
|---|---|---|
| Load time (parse and build) | about 8 to 12 s | about 2.5 s |
| Heap used by the graph | about 25 MB | about 19 MB |

Heap is measured after a forced GC, so treat it as approximate. Load time varied between runs on this machine.

For London, the first pass over the XML, which reads every raw OSM node, dominates the loading time.

### Dijkstra vs A*

100 random origin/destination pairs per profile and city, at least 2 km apart, fixed seed `42`, identical pairs for both algorithms, after a JIT warm-up.

| City | Profile | Algorithm | Avg runtime | Avg nodes explored | Avg route |
|---|---|---|---|---|---|
| London | Driving | Dijkstra | 33.1 ms | 35,196 | 5.39 km |
| London | Driving | A* | 22.1 ms | 17,076 | 5.39 km |
| London | Walking | Dijkstra | 25.0 ms | 31,435 | 5.45 km |
| London | Walking | A* | 11.7 ms | 9,614 | 5.45 km |
| London | Cycling | Dijkstra | 31.9 ms | 37,363 | 5.32 km |
| London | Cycling | A* | 11.2 ms | 8,634 | 5.32 km |
| Manhattan | Driving | Dijkstra | 19.6 ms | 26,793 | 10.25 km |
| Manhattan | Driving | A* | 15.2 ms | 12,765 | 10.25 km |
| Manhattan | Walking | Dijkstra | 14.1 ms | 21,876 | 8.64 km |
| Manhattan | Walking | A* | 8.2 ms | 7,000 | 8.64 km |
| Manhattan | Cycling | Dijkstra | 15.5 ms | 25,109 | 9.38 km |
| Manhattan | Cycling | A* | 8.9 ms | 8,260 | 9.38 km |

A* explores **2.1x to 4.3x fewer nodes** than Dijkstra and is **1.3x to 2.8x faster**.

Its advantage is smallest for driving, probably because the driving heuristic divides by the 120 km/h motorway speed, far above what city streets usually allow, so it guides the search weakly.

A tighter heuristic, for example a safe per-city maximum speed, is a natural next step. I have not tested that.

Absolute milliseconds are noisy. Running the same London benchmark twice gave Dijkstra driving times of about 20 ms and about 33 ms on the same machine, so compare the ratios between algorithms rather than the raw times.

**Correctness check.** The benchmark also compares the travel-time cost of the two algorithms on every pair, and all 600 pairs agree.

This check found a real bug. On Manhattan, A* returned a cheaper route than Dijkstra on 4 of 300 pairs because it took a turn that OSM forbids. A* was expanding stale priority-queue entries with an outdated predecessor, which let the turn-restriction check pass for the wrong approach direction.

It is fixed, and the regression test `astarIgnoresStaleEntriesWhenCheckingRestrictions` fails without the fix.

Reproduce it:

```bash
./build.sh build
java --enable-preview -cp out/classes com.osmrouter.routing.Benchmark london.osm 100 42
java --enable-preview -cp out/classes com.osmrouter.routing.Benchmark manhattan.osm 100 42
```

Download the London extract:

```bash
wget -O london.osm "https://overpass-api.de/api/map?bbox=-0.20,51.48,-0.10,51.54"
```

Manhattan uses an area query for roads, their nodes, and turn restrictions inside the New York County boundary:

```bash
cat > manhattan.ql <<'QL'
[out:xml][timeout:900];
area["boundary"="administrative"]["admin_level"="6"]["name"="New York County"]->.m;
(
  way["highway"](area.m);
  rel["type"="restriction"](area.m);
);
(._; >;);
out;
QL

curl --data-urlencode "data@manhattan.ql" -o manhattan.osm "https://overpass-api.de/api/interpreter"
```

The public Overpass server is sometimes at capacity and returns HTTP 502. If that happens, retry later.

Hardware: WSL2 on Linux 6.6, OpenJDK 21.

### Single route example

Tower Bridge to Hyde Park on the London graph, requested one after another against a freshly started server:

| Mode | Algorithm | Distance | Time | Compute | Nodes explored |
|---|---|---|---|---|---|
| Driving | A* | 7.89 km | 9 min 4 sec | 268 ms on the first request, 140 ms on a repeat | 58,307 |
| Driving | Dijkstra | 7.89 km | 9 min 4 sec | 135 ms | 62,436 |
| Walking | A* | 8.05 km | 95 min 48 sec | 87 ms | 30,267 |

The first request is slower because the JVM has not yet compiled the search code, which is why these times are higher than the benchmark averages. This route crosses most of the map, so A* still expands about 90% of the graph against about 96% for Dijkstra. The walking profile skips motorway and trunk edges while it expands each node, so the search never explores roads that profile cannot use.

For the benchmark methodology, reproduction notes, correctness checks, and measurement caveats, see [docs/Benchmarks.md](docs/Benchmarks.md).

---

## API

The server exposes nine endpoints for routing, waypoints, alternative routes, isochrones, city metadata, health, and metrics.

```text
GET /route
GET /route/waypoints
GET /route/alternatives
GET /isochrone
GET /
GET /cities
GET /bounds
GET /health
GET /metrics
```

Example:

```bash
curl "http://localhost:8080/route?originLat=51.5055&originLon=-0.0754\
&destLat=51.5073&destLon=-0.1657&algorithm=astar&profile=driving"
```

The routing endpoints return GeoJSON.

Full endpoint documentation, request parameters, examples, and response formats are in [docs/API.md](docs/API.md).

---

## Quick Start

### Docker

```bash
docker build -t osm-router .
docker run --rm -p 8080:8080 osm-router
```

With no map file, the server starts on a synthetic 15x15 grid, so no download is required.

Open <http://localhost:8080/>.

For real data, download an extract and mount it:

```bash
wget -O london.osm "https://overpass-api.de/api/map?bbox=-0.20,51.48,-0.10,51.54"
docker run --rm -p 8080:8080 -v "$(pwd)/london.osm:/map.osm" osm-router /map.osm
```

### Build from source

Requires Java 21 and Maven.

```bash
mvn package
java --enable-preview -jar target/osm-routing-engine-1.0.0.jar london.osm --serve
```

Or use the included build script:

```bash
./build.sh serve london.osm
./build.sh serve london.osm manhattan.osm
```

Omit the map files to use the synthetic grid.

---

## Tests

```bash
mvn test            # JUnit 5, 31 tests
./build.sh test     # no dependencies
```

Coverage includes: graph construction and nearest-node lookup, Dijkstra and A* correctness on a known graph, disconnected components, turn restrictions (including that they only apply to the stated approach direction), profile road filters, Dijkstra/A* cost agreement for every profile, a regression test for an A* turn-restriction bug, alternative routes reporting their real travel time, HTTP behaviour for invalid or out-of-range coordinates, hosting several cities on one server, unsupported methods and missing waypoints.

---

## Limitations

- Any coordinate is snapped to the nearest graph node, however far away. A click well outside the loaded map is routed from the nearest edge of the data instead of being rejected.
- Snapping ignores the travel profile. A point whose nearest node is on a road the profile cannot use (a motorway slip road when walking) gets no route, even if a usable road is nearby.
- Directions are street-by-street (`Follow Fleet Street for 470 m`). They list road names and distances but contain no turn instructions such as "turn left".
- Isochrones do not apply turn restrictions.
- Only `no_*` turn restrictions with a single via **node** are applied. `only_*` restrictions and via-way restrictions are ignored.
- Turn restrictions are handled with the node as the search state, not the edge. When a restriction applies, the engine can miss a legal route that reaches a junction from a more expensive direction. Exact handling needs an edge-based graph.
- `oneway=yes` is honoured. `oneway=-1`, reversible lanes and implicit one-way roads (such as roundabouts) are not handled specially.
- Travel times come from fixed speed tables per road type, not from `maxspeed` tags or traffic. Real-world ETAs will differ.
- The graph lives in `HashMap`s in memory. This is simple and fast enough for a city, but a whole country would need a compact array layout.
- Each query runs a fresh search. There is no preprocessing such as contraction hierarchies, so very long routes on large graphs would be slow.
- The isochrone is a convex hull, so it overstates reach around rivers, parks and other gaps.
- Only road types are routed (motorway down to service roads). Footways, paths, pedestrian areas, cycleways and steps are not in the graph, so walking and cycling routes follow roads and will not cut through parks.
- Walking and cycling use one fixed speed each and ignore surface, slope and cycle-lane data.
- The API has no authentication or rate limiting. It is a demo server.

---

## Acknowledgements

This project was built as a learning and portfolio project in Java. I designed it with design ideas from other routing projects, namely [Valhalla](https://github.com/valhalla/valhalla) and the [OpenStreetMap wiki list of online routers](https://wiki.openstreetmap.org/wiki/Routing/online_routers). 

I made the project's design and implementation decisions myself. I also used Claude by Anthropic as an AI coding assistant while working on parts of the UI, benchmark workflow, and video editing for the demo GIF.

## Data and licence

Map data is &copy; [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, available under the [Open Database Licence (ODbL)](https://opendatacommons.org/licenses/odbl/). The OSM extract is not included in this repository. Download your own, and keep the attribution if you publish routes or maps made from it. The code in this repository is under the MIT licence (see [LICENSE](LICENSE)).