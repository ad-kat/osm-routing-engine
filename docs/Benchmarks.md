# Benchmarks

This document describes how the OSM Graph Routing Engine was benchmarked, what the measurements mean, and the correctness checks used alongside the performance tests.

The README keeps the headline benchmark results. This file contains the full methodology and reproduction steps.

## Goals

The benchmark answers three questions:

1. How much work does A* avoid compared with Dijkstra on real city road networks?
2. Does that reduction translate into lower routing time?
3. Do both algorithms still return the same optimal travel-time cost?

The third question matters as much as the first two. A faster route is not useful if it is invalid or no longer optimal.

## Datasets

Two OpenStreetMap extracts are used.

| | London | Manhattan |
|---|---|---|
| Source | OpenStreetMap via the Overpass API | OpenStreetMap via the Overpass API |
| Area | Central London, 51.48 to 51.54 N, -0.20 to -0.10 E | New York County boundary, 40.68 to 40.88 N, -74.05 to -73.91 E |
| Extract date | 2026-08-03 | 2026-12-19 |
| File size | 242 MB | 38 MB |
| Raw OSM nodes in file | 739,470 | 180,256 |
| Routable graph | 64,844 nodes, 113,656 directed edges | 51,848 nodes, 73,725 directed edges |
| Turn restrictions applied | 270 | 229 |

The raw file sizes are not directly comparable.

London is a bounding-box download that includes every object in the requested area along with edit metadata. Manhattan comes from an area query that requests roads, their nodes, and turn restrictions without the same metadata.

The routable graph is the more useful comparison. Manhattan has roughly 80% as many routable nodes as London.

## Why these two cities?

London gives the router an irregular street network with one-way streets, turn restrictions, and a river with relatively limited crossings.

Manhattan creates a different routing problem. Its street layout is denser and more regular, with many one-way streets plus bridge and tunnel connections.

The Manhattan dataset intentionally excludes Brooklyn and the other boroughs. The current parser stores raw OSM nodes in memory during its first pass, so expanding to a much larger New York extract would increase startup memory substantially. That larger dataset has not been tested.

## Graph loading

| | London | Manhattan |
|---|---|---|
| Load time, parse and build | about 8 to 12 s | about 2.5 s |
| Heap used by the graph | about 25 MB | about 19 MB |

Heap is measured after a forced garbage collection, so these values should be treated as approximate.

Load time varies between runs. London is slower mainly because the first parsing pass reads every raw node in the 242 MB XML file before the routable graph is built.

## Dijkstra vs A*

### Methodology

For each city and each travel profile:

- generate 100 random origin and destination pairs
- require each pair to be at least 2 km apart
- use fixed random seed `42`
- run Dijkstra and A* on the exact same pairs
- perform a JIT warm-up before measurement
- record runtime and nodes explored
- compare returned travel-time cost for correctness

This produces 600 route comparisons in total:

```text
2 cities × 3 profiles × 100 route pairs
```

### Measurement details

- **Pairs are graph nodes.** Origins and destinations are random nodes of the loaded graph, so the timings measure the search only. Coordinate snapping is not included.
- **Only routable pairs count.** A pair that Dijkstra cannot connect (for example an isolated island of roads) is skipped and replaced, so every reported pair has a route.
- **Timing.** Each search is timed with `System.nanoTime` around the engine call. The engines' own `compute_time_ms` field has only whole-millisecond resolution, which is too coarse for searches that take a few milliseconds.
- **Warm-up.** The first five pairs of each profile run through both algorithms before timing starts, so the JIT compiler has seen the hot paths.
- **Nodes explored** counts the nodes each algorithm actually expands. Stale priority-queue entries that are skipped are not counted, for both algorithms.
- **Cost comparison.** Two costs agree when they differ by less than a millionth of a second.
- **Single run.** Each configuration is run once. There are no repeated trials, confidence intervals or percentile figures.
- **Environment.** The measurements were taken on a laptop under WSL2 with ordinary background load, not on a quiet dedicated machine. This is one reason absolute timings vary between runs.

### Results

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

Across these runs, A* explores about **2.1x to 4.3x fewer nodes** and runs about **1.3x to 2.8x faster** than Dijkstra.

The improvement is smallest for driving.

The driving heuristic divides straight-line distance by a maximum speed of 120 km/h. That keeps the heuristic admissible, but it is conservative for city driving because most roads are much slower. As a result, the heuristic does not guide the search as strongly as it does for walking and cycling.

A tighter admissible heuristic, such as a safe per-city maximum speed, would be a reasonable experiment for future work.

## Correctness check

The benchmark also checks that Dijkstra and A* return the same travel-time cost for every route pair.

All 600 current benchmark pairs agree.

This validation caught a real bug during development.

On Manhattan, A* originally returned a cheaper route than Dijkstra on 4 of the 300 tested pairs. Investigation showed that A* was taking a turn forbidden by an OSM turn restriction.

The cause was a stale priority-queue entry. A node could be expanded with an outdated predecessor, which made the turn-restriction check evaluate the wrong approach direction.

The bug was fixed and is now covered by the regression test:

```text
astarIgnoresStaleEntriesWhenCheckingRestrictions
```

The regression test fails if the old behavior is restored.

This is why the benchmark checks optimal-cost agreement rather than measuring runtime alone.

One limit of this check: both algorithms search with the node as their state, as described under turn restrictions in the [design notes](Design-notes.md). Agreement therefore shows that A* matches Dijkstra under that model. It does not prove that either one finds the true optimum when a turn restriction applies.

The alternative-routes search shares the same A* implementation, so it is covered by the same regression test.

## Runtime variability

Absolute millisecond values are noisy.

For example, two runs of the same London benchmark produced Dijkstra driving averages of roughly 20 ms and 33 ms on the same machine.

The relative comparison between algorithms is therefore more useful than treating a single raw timing as a stable latency figure.

For more rigorous microbenchmarking, a future version could use JMH and report distributions such as p50, p95, and p99 instead of only means.

## Reproducing the benchmark

Build the project:

```bash
./build.sh build
```

Run London:

```bash
java --enable-preview -cp out/classes com.osmrouter.routing.Benchmark london.osm 100 42
```

Run Manhattan:

```bash
java --enable-preview -cp out/classes com.osmrouter.routing.Benchmark manhattan.osm 100 42
```

The reported results used a 2 GB heap. For the exact commands:

```bash
java --enable-preview -Xmx2g -cp out/classes com.osmrouter.routing.Benchmark london.osm 100 42
java --enable-preview -Xmx2g -cp out/classes com.osmrouter.routing.Benchmark manhattan.osm 100 42
```

Hardware and software used for the reported results:

```text
CPU    Intel Core i7-10750H, 2.60 GHz (12 threads)
RAM    about 15.5 GB visible to WSL
OS     Windows with WSL2, Linux kernel 6.6
JDK    OpenJDK 21 (run with --enable-preview)
```

The arguments after the map file are the number of pairs per profile (default 100) and the random seed (default 42).

## Downloading the datasets

### London

London uses an Overpass bounding-box download:

```bash
wget -O london.osm "https://overpass-api.de/api/map?bbox=-0.20,51.48,-0.10,51.54"
```

### Manhattan

Manhattan uses an area query over the New York County boundary:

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

The public Overpass server sometimes returns HTTP 502 when it is at capacity. If that happens, retry later.

## Single route example

Tower Bridge to Hyde Park on the London graph, requested one after another against a freshly started server, driving A* first:

| Mode | Algorithm | Distance | Time | Compute | Nodes explored |
|---|---|---|---|---|---|
| Driving | A* | 7.89 km | 9 min 4 sec | 268 ms on the first request, 140 ms on a repeat | 58,307 |
| Driving | Dijkstra | 7.89 km | 9 min 4 sec | 135 ms | 62,436 |
| Walking | A* | 8.05 km | 95 min 48 sec | 87 ms | 30,267 |

The 15-minute driving isochrone from Westminster (51.508, -0.1281) reaches 63,302 of the 64,844 nodes, so it covers almost the whole extract.

Two things stand out:

- The first request after startup is slower because the JVM has not yet compiled the search code. That is why these single-request times are higher than the benchmark averages.
- This route crosses most of the map. A* still expands about 90% of the graph (58,307 of 64,844 nodes) against about 96% for Dijkstra, so it saves little. The driving heuristic divides by 120 km/h, which is far above what central London allows, so on a long driving route it does not narrow the search much. The 100-pair averages above show a clearer gap because they include many shorter routes.

The walking profile skips motorway and trunk edges while it expands each node, so the search never explores roads that profile cannot use.

## What the benchmark does not claim

These numbers are meant to compare implementations inside this project.

They are not intended as:

- a comparison with OSRM, GraphHopper, Valhalla, Google Maps, or other routing engines
- production latency guarantees
- country-scale performance measurements
- traffic-aware ETA measurements
- measurements of alternative routes, waypoint routes or isochrones. Only point-to-point searches are benchmarked
- HTTP throughput, concurrent load or memory use while the map is loading. Only the heap held by the finished graph is measured

The current graph representation and search strategy are designed for city-scale experiments and readable implementation rather than planet-scale routing.
