# API Reference

This document contains the detailed HTTP API reference for the OSM Graph Routing Engine.

The server exposes routing results as GeoJSON and also serves the bundled Leaflet demo page.

Notes that apply to every endpoint:

- The server listens on port **8080**. The port is currently fixed in `Main`.
- All data endpoints answer `GET`. Most of them reject other methods with `405`.
- Responses are JSON (`application/json`) with an `Access-Control-Allow-Origin: *` header, so a page served from another origin can call the API. The exception is `GET /`, which returns HTML.
- Coordinates are decimal degrees (WGS84). In URLs, latitude comes before longitude in parameter names such as `originLat`, but GeoJSON geometry lists **longitude first**, as the GeoJSON standard requires.
- There is no authentication and no rate limiting.

## Endpoints

```text
GET /route                 fastest route with street-by-street directions
GET /route/waypoints       multi-stop routing (A to B to C)
GET /route/alternatives    up to N distinct routes, roads penalized between runs
GET /isochrone             area reachable within X minutes
GET /                      interactive Leaflet demo map
GET /cities                loaded cities (id, size, bounding box)
GET /bounds                bounding box of one city
GET /health                node and edge count
GET /metrics               route counter and average compute time
```

## `/route`

Computes a time-optimal route between two coordinates.

```bash
curl "http://localhost:8080/route?originLat=51.5055&originLon=-0.0754\
&destLat=51.5073&destLon=-0.1657&algorithm=astar&profile=driving"
```

Abridged example response (the coordinate list and directions are shortened):

```json
{
  "type": "Feature",
  "geometry": {
    "type": "LineString",
    "coordinates": [[-0.096726, 51.505067], ["..."]]
  },
  "properties": {
    "distance_km": 7.892,
    "estimated_time": "9 min 4 sec",
    "algorithm": "A*",
    "compute_time_ms": 140,
    "nodes_explored": 58307,
    "path_nodes": 578,
    "directions": [
      "Follow Southwark Street for 585 m",
      "Follow Fleet Street for 470 m",
      "...",
      "Arrive at destination"
    ]
  }
}
```

### Parameters

| Parameter | Required | Values | Description |
|---|---|---|---|
| `originLat` | yes | -90 to 90 | route origin |
| `originLon` | yes | -180 to 180 | route origin |
| `destLat` | yes | -90 to 90 | route destination |
| `destLon` | yes | -180 to 180 | route destination |
| `algorithm` | no | `astar`, `dijkstra` | defaults to `astar`. Any other value falls back to Dijkstra |
| `profile` | no | `driving`, `walking`, `cycling` | defaults to `driving`. Unknown values fall back to driving |
| `city` | no | loaded city ID | defaults to the first loaded city |

The coordinate parameters are not enforced as missing: an omitted coordinate is read as `0`, so the request still runs, using (0, 0) as that point. Always send all four.

### Response properties

| Property | Meaning |
|---|---|
| `distance_km` | length of the route along the road graph |
| `estimated_time` | travel time from the profile's fixed speed table, not live traffic |
| `algorithm` | `A*` or `Dijkstra` |
| `compute_time_ms` | time spent in the search, in whole milliseconds |
| `nodes_explored` | graph nodes the search expanded. This is the number that differs most between Dijkstra and A* |
| `path_nodes` | number of graph nodes on the returned path |
| `directions` | one line per run of road with the same name, such as `Follow Fleet Street for 470 m`, ending with `Arrive at destination` |

The directions are street-by-street, not full turn-by-turn. They list road names and distances, but do not say "turn left" or "turn right". Unnamed roads appear as `road`.

### Snapping

Each coordinate is snapped to the nearest graph node, however far away that node is. A point well outside the loaded map is not rejected. It is routed from the nearest edge of the data.

Snapping ignores the travel profile. If the nearest node sits only on roads the chosen profile cannot use, such as a motorway slip road with `profile=walking`, the search finds no route and the request returns `404`, even when a usable road is close by. Trying another profile, or moving the point slightly, usually fixes it.

## `/route/waypoints`

Computes a multi-stop route.

```bash
curl "http://localhost:8080/route/waypoints?\
waypoints=51.490,-0.180;51.510,-0.160;51.531,-0.138\
&algorithm=astar&profile=driving"
```

| Parameter | Required | Values | Description |
|---|---|---|---|
| `waypoints` | yes | `lat,lon;lat,lon;...` | at least two points, separated by semicolons |
| `algorithm` | no | `astar`, `dijkstra` | defaults to `astar` |
| `profile` | no | `driving`, `walking`, `cycling` | defaults to `driving` |
| `city` | no | loaded city ID | defaults to the first loaded city |

The engine routes A to B, then B to C, and so on, in the order provided, and joins the legs into one path. The response has the same shape as `/route`. `distance_km`, `estimated_time` and `nodes_explored` are totals over all legs.

Returns `400` for fewer than two points or unparsable coordinates, and `404` if any leg has no route.

## `/route/alternatives`

Returns up to `count` routes as a GeoJSON `FeatureCollection`. The first feature is the fastest route.

```bash
curl "http://localhost:8080/route/alternatives?\
originLat=51.490&originLon=-0.180\
&destLat=51.531&destLon=-0.138\
&count=3&profile=driving"
```

| Parameter | Required | Values | Description |
|---|---|---|---|
| `originLat`, `originLon`, `destLat`, `destLon` | yes | coordinates | as for `/route` |
| `count` | no | whole number | defaults to `3` |
| `profile` | no | `driving`, `walking`, `cycling` | defaults to `driving` |
| `city` | no | loaded city ID | defaults to the first loaded city |

There is no `algorithm` parameter here. Alternatives always use A*.

After each route is found, every directed edge on it costs 5 times more during the next search. This pushes the next search toward different roads instead of returning a small variation of the same route.

Each feature has the same properties as `/route`. The `distance_km` and `estimated_time` of every alternative are the **real** length and travel time of that route. The 5x penalty only steers the search and is never added to the reported time.

Things to expect:

- The response can contain fewer than `count` features if no further route is found.
- Alternatives often share the start and end of the fastest route, especially when origin and destination are close together, because those roads have no other way in or out.
- This is a simple diversity heuristic, not a formal k-shortest-paths algorithm.

## `/isochrone`

Returns the area reachable from an origin within a requested number of minutes.

```bash
curl "http://localhost:8080/isochrone?\
lat=51.5080&lon=-0.1281&minutes=15&profile=driving"
```

| Parameter | Required | Values | Description |
|---|---|---|---|
| `lat`, `lon` | yes | coordinates | origin, snapped to the nearest graph node |
| `minutes` | no | whole number, 1 or more | defaults to `15` |
| `profile` | no | `driving`, `walking`, `cycling` | defaults to `driving` |
| `city` | no | loaded city ID | defaults to the first loaded city |

The engine runs Dijkstra outward from the origin and stops at the travel-time limit. It returns a GeoJSON Polygon formed from the convex hull of the reachable nodes, with these properties:

```json
{ "minutes": 15, "reachable_nodes": 63302 }
```

Things to know:

- The convex hull can include areas that cannot really be reached, such as across a river or through a park.
- The isochrone search does not apply turn restrictions.
- The API does not set a maximum for `minutes`. A large value simply reaches every node in the graph. The demo page limits the box to 1 to 120.
- `minutes=0` returns `404` (`Could not compute isochrone`), because fewer than three nodes are reachable.

You can paste the response into [geojson.io](https://geojson.io) to inspect it on a map.

## Multiple cities

One server can load several OSM extracts at the same time.

Every data endpoint accepts an optional `city` parameter:

- `/route`
- `/route/waypoints`
- `/route/alternatives`
- `/isochrone`
- `/bounds`
- `/health`
- `/metrics`

If `city` is omitted, the first loaded city is used. An unknown city returns `404` with `Unknown city. See /cities`.

A city ID is the OSM filename without the `.osm` extension. For example, `london.osm` becomes `london`. If two files would produce the same ID, the second gets a numeric suffix such as `london-2`.

```bash
curl "http://localhost:8080/cities"

curl "http://localhost:8080/route?city=manhattan\
&originLat=40.758&originLon=-73.9855\
&destLat=40.7308&destLon=-73.9973\
&profile=walking"
```

## `/cities`

Returns the cities currently loaded by the server, including their IDs, graph sizes, and bounding boxes.

The bundled map uses this endpoint to build its city selector and to zoom to the selected city.

```bash
curl "http://localhost:8080/cities"
```

```json
{
  "default": "london",
  "cities": [
    { "id": "london", "nodes": 64844, "edges": 113656,
      "minLat": 51.477573, "minLon": -0.215163, "maxLat": 51.543131, "maxLon": -0.094192 },
    { "id": "manhattan", "nodes": 51848, "edges": 73725,
      "minLat": 40.68179, "minLon": -74.047222, "maxLat": 40.879774, "maxLon": -73.906529 }
  ]
}
```

The bounding box is the extent of the routable nodes. It can reach slightly past the area you asked for, because roads that cross the boundary bring their nodes with them.

## `/bounds`

Returns the bounding box and centre point for one city.

```bash
curl "http://localhost:8080/bounds?city=london"
# {"minLat":51.477573,"minLon":-0.215163,"maxLat":51.543131,"maxLon":-0.094192,"centerLat":51.510352,"centerLon":-0.154677}
```

Returns `404` if the graph is empty.

## `/health`

Returns basic server and graph health information for a city.

```bash
curl "http://localhost:8080/health"
# {"status":"ok","nodes":64844,"edges":113656}
```

## `/metrics`

Returns simple counters for a city. The counters live in memory and reset when the server restarts.

```bash
curl "http://localhost:8080/metrics"
# {"nodes":64844,"edges":113656,"total_requests":4,"avg_compute_ms":157.5}
```

`total_requests` counts route computations that **found a route**:

- each successful `/route` request counts once
- each leg of a `/route/waypoints` request counts once, so a three-point request adds two
- `/route/alternatives`, `/isochrone`, failed searches and requests that return an error are not counted

`avg_compute_ms` is the average search time (`compute_time_ms`) over those counted computations.

## Errors

Errors are JSON of the form `{"error":"..."}`.

| Status | When |
|---|---|
| `400` | A coordinate is not a number, or is outside the valid range (`/route` checks the range). Fewer than two waypoints. Unparsable `isochrone` or `alternatives` parameters |
| `404` | No route between the points. Unknown `city`. Isochrone could not be computed. Empty graph on `/bounds`. Unknown path |
| `405` | A method other than `GET` on a data endpoint |
| `500` | Unexpected error while computing a `/route` request |

## Interactive map

`GET /` serves the bundled Leaflet interface.

The page lets you:

- choose an origin (green pin) and a destination (red pin) by clicking the map. A third click starts a new route
- switch between loaded cities. The menu appears when more than one city is loaded, and the map zooms to the selected city
- switch between driving, walking, and cycling
- compare A* with Dijkstra
- request three alternative routes, each in its own colour with a legend
- draw an isochrone for a number of minutes you type (1 to 120)
- hover a route or an isochrone for a tooltip with its distance and time, or an explanation of what the shape means

The page itself is stored at:

```text
src/main/resources/web/index.html
```

and is served directly by the API. It loads the Leaflet library and the map tiles from the internet, so it needs a connection even when the routing server runs locally.
