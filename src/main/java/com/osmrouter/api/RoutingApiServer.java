package com.osmrouter.api;


import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.RouteResult;
import com.osmrouter.routing.RouterService;
import com.osmrouter.routing.TravelProfile;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;



import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * Minimal REST API server. Endpoints:
 *
 *   GET /route, /route/waypoints, /route/alternatives  → GeoJSON routes
 *   GET /isochrone                                     → GeoJSON polygon
 *   GET /cities                                        → loaded cities with their bounding boxes
 *   GET /bounds                                        → bounding box of one city
 *   GET /health, /metrics                              → status and counters
 *   GET /                                              → bundled Leaflet demo page
 *
 * The server can host several cities. Every data endpoint takes an optional
 * `city` parameter (a city id from /cities); without it, the first city is used.
 *
 * Uses the JDK's built-in com.sun.net.httpserver — no external
 * framework dependency needed, keeping the binary lean.
 */
public class RoutingApiServer {

    private final Map<String, RouterService> cities;
    private final String defaultCity;
    private final int port;
    private HttpServer server;

    /** Single-city server (the city id is "default"). */
    public RoutingApiServer(RouterService routerService, int port) {
        this(Map.of("default", routerService), port);
    }

    /** Multi-city server. The first entry (in iteration order) is the default city. */
    public RoutingApiServer(Map<String, RouterService> cities, int port) {
        if (cities.isEmpty()) throw new IllegalArgumentException("At least one city is required");
        this.cities = new LinkedHashMap<>(cities);
        this.defaultCity = this.cities.keySet().iterator().next();
        this.port = port;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/route/alternatives", this::handleAlternatives);
        server.createContext("/route/waypoints",    this::handleWaypoints);
        server.createContext("/route",              this::handleRoute);
        server.createContext("/isochrone",          this::handleIsochrone);
        server.createContext("/health",             this::handleHealth);
        server.createContext("/cities",             this::handleCities);
        server.createContext("/bounds",             this::handleBounds);
        server.createContext("/metrics",            this::handleMetrics);
        server.createContext("/",                   this::handleStatic);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor()); // Java 21 virtual threads
        server.start();
        System.out.printf("Routing API server started on http://localhost:%d%n", port);
        System.out.printf("Example: http://localhost:%d/route?originLat=51.5074&originLon=-0.1278&destLat=51.5033&destLon=-0.1195&algorithm=astar&profile=driving%n", port);
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    // ---------------------------------------------------------------
    // Handlers
    // ---------------------------------------------------------------

    private void handleRoute(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        RouterService rs = resolve(ex);
        if (rs == null) return;
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI());
            double originLat = Double.parseDouble(params.getOrDefault("originLat", "0"));
            double originLon = Double.parseDouble(params.getOrDefault("originLon", "0"));
            double destLat   = Double.parseDouble(params.getOrDefault("destLat",   "0"));
            double destLon   = Double.parseDouble(params.getOrDefault("destLon",   "0"));
            if (Math.abs(originLat) > 90 || Math.abs(destLat) > 90 ||
                Math.abs(originLon) > 180 || Math.abs(destLon) > 180)
                throw new NumberFormatException("Coordinates out of range");
            String algorithm = params.getOrDefault("algorithm", "astar");
            TravelProfile profile = TravelProfile.from(params.getOrDefault("profile", "driving"));

            Optional<RouteResult> result = rs.route(originLat, originLon, destLat, destLon, algorithm, profile);
            if (result.isPresent()) {
                sendResponse(ex, 200, result.get().toGeoJson());
            } else {
                sendResponse(ex, 404, "{\"error\":\"No route found between the given coordinates\"}");
            }
        } catch (NumberFormatException e) {
            sendResponse(ex, 400, "{\"error\":\"Invalid coordinate parameters\"}");
        } catch (Exception e) {
            System.err.printf("Route handler error: %s%n", e.getMessage());
            sendResponse(ex, 500, "{\"error\":\"Internal server error\"}");
        }
    }

    /** Lists every loaded city with its size and bounding box, so clients can offer a city switcher. */
    private void handleCities(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
        List<String> items = new ArrayList<>();
        for (Map.Entry<String, RouterService> e : cities.entrySet()) {
            RoadGraph g = e.getValue().getGraph();
            String box = g.bounds().map(v -> String.format(
                    "\"minLat\":%.6f,\"minLon\":%.6f,\"maxLat\":%.6f,\"maxLon\":%.6f",
                    v.minLat(), v.minLon(), v.maxLat(), v.maxLon())).orElse("\"minLat\":null");
            items.add(String.format("{\"id\":\"%s\",\"nodes\":%d,\"edges\":%d,%s}",
                    e.getKey().replace("\"", ""), g.nodeCount(), g.edgeCount(), box));
        }
        sendResponse(ex, 200, "{\"default\":\"" + defaultCity.replace("\"", "") + "\",\"cities\":[" + String.join(",", items) + "]}");
    }

    /** Bounding box of the loaded graph, so clients (like the demo map) can zoom to whichever city is loaded. */
    private void handleBounds(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
        RouterService rs = resolve(ex);
        if (rs == null) return;
        Optional<RoadGraph.Bounds> b = rs.getGraph().bounds();
        if (b.isEmpty()) { sendResponse(ex, 404, "{\"error\":\"Graph is empty\"}"); return; }
        var v = b.get();
        sendResponse(ex, 200, String.format(
            "{\"minLat\":%.6f,\"minLon\":%.6f,\"maxLat\":%.6f,\"maxLon\":%.6f,\"centerLat\":%.6f,\"centerLon\":%.6f}",
            v.minLat(), v.minLon(), v.maxLat(), v.maxLon(),
            (v.minLat() + v.maxLat()) / 2, (v.minLon() + v.maxLon()) / 2));
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        RouterService rs = resolve(ex);
        if (rs == null) return;
        String body = String.format(
                "{\"status\":\"ok\",\"nodes\":%d,\"edges\":%d}",
                rs.getGraph().nodeCount(),
                rs.getGraph().edgeCount()
        );
        sendResponse(ex, 200, body);
    }

    private void handleIsochrone(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
        RouterService rs = resolve(ex);
        if (rs == null) return;
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI());
            double lat = Double.parseDouble(params.getOrDefault("lat", "0"));
            double lon = Double.parseDouble(params.getOrDefault("lon", "0"));
            int minutes = Integer.parseInt(params.getOrDefault("minutes", "15"));
            TravelProfile profile = TravelProfile.from(params.getOrDefault("profile", "driving"));
            Optional<String> result = rs.isochrone(lat, lon, minutes, profile);
            if (result.isPresent()) sendResponse(ex, 200, result.get());
            else sendResponse(ex, 404, "{\"error\":\"Could not compute isochrone\"}");
        } catch (Exception e) {
            sendResponse(ex, 400, "{\"error\":\"Invalid parameters\"}");
        }
    }

    private void handleAlternatives(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
        RouterService rs = resolve(ex);
        if (rs == null) return;
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI());
            double oLat = Double.parseDouble(params.getOrDefault("originLat", "0"));
            double oLon = Double.parseDouble(params.getOrDefault("originLon", "0"));
            double dLat = Double.parseDouble(params.getOrDefault("destLat",   "0"));
            double dLon = Double.parseDouble(params.getOrDefault("destLon",   "0"));
            int count   = Integer.parseInt(params.getOrDefault("count", "3"));
            TravelProfile profile = TravelProfile.from(params.getOrDefault("profile", "driving"));
            sendResponse(ex, 200, rs.alternatives(oLat, oLon, dLat, dLon, count, profile));
        } catch (Exception e) {
            sendResponse(ex, 400, "{\"error\":\"Invalid parameters\"}");
        }
    }

    private void handleWaypoints(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { sendResponse(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
        RouterService rs = resolve(ex);
        if (rs == null) return;
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI());
            String[] pts = params.getOrDefault("waypoints", "").split(";");
            if (pts.length < 2) { sendResponse(ex, 400, "{\"error\":\"Need >=2 waypoints (lat,lon;lat,lon)\"}"); return; }
            double[][] waypoints = new double[pts.length][2];
            for (int i = 0; i < pts.length; i++) {
                String[] ll = pts[i].split(",");
                waypoints[i][0] = Double.parseDouble(ll[0]);
                waypoints[i][1] = Double.parseDouble(ll[1]);
            }
            String algorithm = params.getOrDefault("algorithm", "astar");
            TravelProfile profile = TravelProfile.from(params.getOrDefault("profile", "driving"));
            Optional<RouteResult> result = rs.routeWaypoints(waypoints, algorithm, profile);
            if (result.isPresent()) sendResponse(ex, 200, result.get().toGeoJson());
            else sendResponse(ex, 404, "{\"error\":\"No route found between waypoints\"}");
        } catch (Exception e) {
            sendResponse(ex, 400, "{\"error\":\"Invalid waypoints. Use: ?waypoints=lat,lon;lat,lon\"}");
        }
    }

    /** Serves the bundled Leaflet demo page at / (classpath resource web/index.html). */
    private void handleStatic(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (!"GET".equals(ex.getRequestMethod()) || !(path.equals("/") || path.equals("/index.html"))) {
            sendResponse(ex, 404, "{\"error\":\"Not found\"}");
            return;
        }
        try (java.io.InputStream in = getClass().getResourceAsStream("/web/index.html")) {
            if (in == null) { sendResponse(ex, 404, "{\"error\":\"Demo page not bundled\"}"); return; }
            byte[] bytes = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
        }
    }

    private void handleMetrics(HttpExchange ex) throws IOException {
        RouterService rs = resolve(ex);
        if (rs == null) return;
        long reqs = rs.getRequestCount();
        double avgMs = reqs > 0 ? (double) rs.getTotalComputeMs() / reqs : 0.0;
        String body = String.format(
            "{\"nodes\":%d,\"edges\":%d,\"total_requests\":%d,\"avg_compute_ms\":%.1f}",
            rs.getGraph().nodeCount(), rs.getGraph().edgeCount(), reqs, avgMs);
        sendResponse(ex, 200, body);
    }

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    private void sendResponse(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes();
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** Picks the city named by the `city` query parameter (default: first city). Sends a 404 and returns null if unknown. */
    private RouterService resolve(HttpExchange ex) throws IOException {
        String id = parseQuery(ex.getRequestURI()).get("city");
        if (id == null || id.isBlank()) id = defaultCity;
        RouterService rs = cities.get(id);
        if (rs == null) sendResponse(ex, 404, "{\"error\":\"Unknown city. See /cities\"}");
        return rs;
    }

    private Map<String, String> parseQuery(URI uri) {
        Map<String, String> params = new HashMap<>();
        String query = uri.getQuery();
        if (query == null) return params;
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) params.put(kv[0], kv[1]);
        }
        return params;
    }
}
