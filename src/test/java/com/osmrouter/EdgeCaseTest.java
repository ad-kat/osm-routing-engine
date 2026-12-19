package com.osmrouter;

import com.osmrouter.api.RoutingApiServer;
import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.Edge;
import com.osmrouter.model.Node;
import com.osmrouter.model.RouteResult;
import com.osmrouter.routing.RouterService;
import com.osmrouter.routing.TravelProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Edge cases: disconnected roads, turn restrictions, profile road filters,
 * and invalid input at the HTTP layer.
 */
class EdgeCaseTest {

    private static final double STEP = 0.0009; // ~100 m of latitude

    private RoadGraph graph;
    private RouterService router;
    private RoutingApiServer server;
    private int port;

    /**
     * Two disconnected islands plus a restricted junction:
     *
     *   Island 1:   1 --- 2 --- 3          (straight, along lat)
     *                     |
     *                     4 --- 5 ---+
     *                                |
     *                      3 ........+      (detour 2-4-5-3 around the direct 2-3 edge)
     *
     *   Island 2:   10 --- 11  (far away, no link to island 1)
     */
    @BeforeEach
    void setUp() throws Exception {
        graph = new RoadGraph();
        graph.addNode(new Node(1, 0 * STEP, 0));
        graph.addNode(new Node(2, 1 * STEP, 0));
        graph.addNode(new Node(3, 2 * STEP, 0));
        graph.addNode(new Node(4, 1 * STEP, STEP));
        graph.addNode(new Node(5, 2 * STEP, STEP));
        graph.addNode(new Node(10, 1.0, 1.0));
        graph.addNode(new Node(11, 1.0 + STEP, 1.0));

        graph.addBidirectionalEdge(1, 2, "Main St", "primary");
        graph.addBidirectionalEdge(2, 3, "Main St", "primary");
        graph.addBidirectionalEdge(2, 4, "Side St", "residential");
        graph.addBidirectionalEdge(4, 5, "Side St", "residential");
        graph.addBidirectionalEdge(5, 3, "Side St", "residential");
        graph.addBidirectionalEdge(10, 11, "Island Rd", "primary");

        router = new RouterService(graph);

        try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
        server = new RoutingApiServer(router, port);
        server.start();
    }

    @AfterEach
    void tearDown() { server.stop(); }

    // ---------------------------------------------------------------
    // Disconnected roads
    // ---------------------------------------------------------------

    @Test
    @DisplayName("No route between disconnected islands (both algorithms)")
    void disconnectedComponents() {
        for (String algo : new String[]{"dijkstra", "astar"}) {
            Optional<RouteResult> r = router.route(0.0, 0.0, 1.0, 1.0, algo);
            assertTrue(r.isEmpty(), algo + " must report no route across disconnected islands");
        }
    }

    @Test
    @DisplayName("Routing works within each island")
    void routeWithinIsland() {
        assertTrue(router.route(1.0, 1.0, 1.0 + STEP, 1.0, "astar").isPresent());
        assertTrue(router.route(0.0, 0.0, 2 * STEP, 0.0, "astar").isPresent());
    }

    // ---------------------------------------------------------------
    // Turn restrictions
    // ---------------------------------------------------------------

    @Test
    @DisplayName("no_turn restriction forces the detour (both algorithms)")
    void turnRestrictionForcesDetour() {
        // Unrestricted: 1 -> 2 -> 3 is the shortest path.
        for (String algo : new String[]{"dijkstra", "astar"}) {
            RouteResult plain = router.route(0.0, 0.0, 2 * STEP, 0.0, algo).orElseThrow();
            assertEquals(3, plain.path().size(), algo + ": direct path is 1-2-3");
        }

        // Forbid the turn 1 -> 2 -> 3. The only other way to node 3 is 1-2-4-5-3.
        graph.addRestriction(1, 2, 3);
        for (String algo : new String[]{"dijkstra", "astar"}) {
            RouteResult detour = router.route(0.0, 0.0, 2 * STEP, 0.0, algo).orElseThrow();
            assertEquals(5, detour.path().size(), algo + ": restricted turn must be avoided");
            assertEquals(4L, detour.path().get(2).id(), algo + ": detour goes through node 4");
        }
    }

    @Test
    @DisplayName("Restriction only applies to the stated approach direction")
    void turnRestrictionIsDirectional() {
        graph.addRestriction(1, 2, 3);
        // Arriving at node 2 from node 4 is not covered by the restriction.
        RouteResult r = router.route(1 * STEP, STEP, 2 * STEP, 0.0, "dijkstra").orElseThrow();
        assertFalse(r.path().isEmpty());
        assertEquals(3L, r.path().get(r.path().size() - 1).id());
    }

    @Test
    @DisplayName("A* never uses a restricted turn via a stale queue entry (regression)")
    void astarIgnoresStaleEntriesWhenCheckingRestrictions() {
        // Node X is first reached via P1 (cost 600), then more cheaply via P2 (cost 400).
        // The turn P2 -> X -> Y is forbidden. The only legal way to Y that the node-level search
        // can find is the long direct edge S -> Y. A* used to expand the stale X entry (reached
        // via P1) with X's best cost (via P2) and so slipped through the forbidden P2-X-Y turn.
        RoadGraph g = new RoadGraph();
        long S = 1, P1 = 2, P2 = 3, X = 4, Y = 5;
        g.addNode(new Node(S,  0.0000, 0.0000));
        g.addNode(new Node(P1, 0.0001, 0.0000));
        g.addNode(new Node(P2, 0.0000, 0.0001));
        g.addNode(new Node(X,  0.0001, 0.0001));
        g.addNode(new Node(Y,  0.0002, 0.0002));
        // Explicit weights are all larger than the straight-line distances, so the A* heuristic stays admissible.
        g.addEdge(new Edge(S,  P1, 100,  "a", "residential"));
        g.addEdge(new Edge(P1, X,  500,  "b", "residential"));
        g.addEdge(new Edge(S,  P2, 300,  "c", "residential"));
        g.addEdge(new Edge(P2, X,  100,  "d", "residential"));
        g.addEdge(new Edge(X,  Y,  100,  "e", "residential"));
        g.addEdge(new Edge(S,  Y,  5000, "f", "residential"));
        g.addRestriction(P2, X, Y);
        RouterService rs = new RouterService(g);

        RouteResult astar    = rs.route(0.0, 0.0, 0.0002, 0.0002, "astar", TravelProfile.WALKING).orElseThrow();
        RouteResult dijkstra = rs.route(0.0, 0.0, 0.0002, 0.0002, "dijkstra", TravelProfile.WALKING).orElseThrow();

        for (RouteResult r : new RouteResult[]{astar, dijkstra}) {
            for (int i = 2; i < r.path().size(); i++) {
                assertFalse(g.isRestricted(r.path().get(i - 2).id(), r.path().get(i - 1).id(), r.path().get(i).id()),
                        r.algorithm() + " used the forbidden turn P2 -> X -> Y");
            }
        }
        assertEquals(dijkstra.estimatedTimeSeconds(), astar.estimatedTimeSeconds(), 1e-6);
    }

    // ---------------------------------------------------------------
    // Profiles
    // ---------------------------------------------------------------

    @Test
    @DisplayName("Walking and cycling cannot use motorway-only links, driving can")
    void profileRoadFilters() {
        RoadGraph g = new RoadGraph();
        g.addNode(new Node(1, 0, 0));
        g.addNode(new Node(2, STEP, 0));
        g.addBidirectionalEdge(1, 2, "M1", "motorway");
        RouterService rs = new RouterService(g);

        assertTrue(rs.route(0, 0, STEP, 0, "astar", TravelProfile.DRIVING).isPresent());
        assertTrue(rs.route(0, 0, STEP, 0, "astar", TravelProfile.WALKING).isEmpty());
        assertTrue(rs.route(0, 0, STEP, 0, "astar", TravelProfile.CYCLING).isEmpty());
    }

    @Test
    @DisplayName("Dijkstra and A* agree on cost for every profile")
    void algorithmsAgreeOnCost() {
        for (TravelProfile p : TravelProfile.values()) {
            RouteResult d = router.route(0.0, 0.0, 2 * STEP, 0.0, "dijkstra", p).orElseThrow();
            RouteResult a = router.route(0.0, 0.0, 2 * STEP, 0.0, "astar", p).orElseThrow();
            assertEquals(d.estimatedTimeSeconds(), a.estimatedTimeSeconds(), 1e-6, "profile " + p);
        }
    }

    // ---------------------------------------------------------------
    // Invalid input over HTTP
    // ---------------------------------------------------------------

    @Test
    @DisplayName("Out-of-range coordinates return 400")
    void invalidCoordinatesOutOfRange() throws Exception {
        assertEquals(400, status("/route?originLat=999&originLon=0&destLat=0&destLon=0"));
        assertEquals(400, status("/route?originLat=0&originLon=0&destLat=0&destLon=-181"));
    }

    @Test
    @DisplayName("Non-numeric coordinates return 400")
    void invalidCoordinatesNotNumbers() throws Exception {
        assertEquals(400, status("/route?originLat=abc&originLon=0&destLat=0&destLon=0"));
    }

    @Test
    @DisplayName("Disconnected route returns 404 with a JSON error")
    void disconnectedRouteIs404() throws Exception {
        assertEquals(404, status("/route?originLat=0&originLon=0&destLat=1&destLon=1"));
    }

    @Test
    @DisplayName("Valid route returns 200 GeoJSON")
    void validRouteIs200() throws Exception {
        HttpResponse<String> r = get("/route?originLat=0&originLon=0&destLat=" + (2 * STEP) + "&destLon=0");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"LineString\""));
    }

    @Test
    @DisplayName("Waypoints needs at least two points; POST is rejected")
    void waypointsAndMethods() throws Exception {
        assertEquals(400, status("/route/waypoints?waypoints=0,0"));
        HttpRequest post = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/route"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(405, HttpClient.newHttpClient().send(post, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    @DisplayName("Waypoint routes report the engine name, like single routes do")
    void waypointRouteReportsEngineName() {
        RouteResult r = router.routeWaypoints(new double[][]{{0, 0}, {2 * STEP, 0}}, "astar", TravelProfile.WALKING).orElseThrow();
        assertEquals("A*", r.algorithm());
        assertEquals("Dijkstra", router.routeWaypoints(new double[][]{{0, 0}, {2 * STEP, 0}}, "dijkstra", TravelProfile.WALKING).orElseThrow().algorithm());
    }

    @Test
    @DisplayName("Isochrone with bad parameters returns 400")
    void isochroneBadParams() throws Exception {
        assertEquals(400, status("/isochrone?lat=x&lon=0&minutes=5"));
    }

    @Test
    @DisplayName("/bounds returns the bounding box and centre of the loaded graph")
    void boundsOfLoadedGraph() throws Exception {
        HttpResponse<String> r = get("/bounds");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"minLat\":0.000000"), r.body());
        assertTrue(r.body().contains("\"maxLat\":1.000900"), r.body());
        assertTrue(r.body().contains("\"minLon\":0.000000"), r.body());
        assertTrue(r.body().contains("\"maxLon\":1.000000"), r.body());
        assertTrue(r.body().contains("\"centerLat\":0.500450"), r.body());
    }

    @Test
    @DisplayName("/bounds is 404 for an empty graph and 405 for POST")
    void boundsEmptyGraphAndMethod() throws Exception {
        assertTrue(new RoadGraph().bounds().isEmpty());
        int emptyPort;
        try (ServerSocket sock = new ServerSocket(0)) { emptyPort = sock.getLocalPort(); }
        RoutingApiServer empty = new RoutingApiServer(new RouterService(new RoadGraph()), emptyPort);
        empty.start();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + emptyPort + "/bounds")).GET().build();
            assertEquals(404, HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally { empty.stop(); }
        HttpRequest post = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/bounds"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(405, HttpClient.newHttpClient().send(post, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    // ---------------------------------------------------------------
    // Multiple cities on one server
    // ---------------------------------------------------------------

    @Test
    @DisplayName("One server hosts several cities, selected with the city parameter")
    void multiCityServer() throws Exception {
        RoadGraph far = new RoadGraph();
        far.addNode(new Node(1, 10.0, 20.0));
        far.addNode(new Node(2, 10.0 + STEP, 20.0));
        far.addBidirectionalEdge(1, 2, "Far Rd", "primary");

        Map<String, RouterService> cities = new LinkedHashMap<>();
        cities.put("first", router);
        cities.put("second", new RouterService(far));
        int multiPort;
        try (ServerSocket sock = new ServerSocket(0)) { multiPort = sock.getLocalPort(); }
        RoutingApiServer multi = new RoutingApiServer(cities, multiPort);
        multi.start();
        try {
            String base = "http://localhost:" + multiPort;
            HttpClient c = HttpClient.newHttpClient();
            java.util.function.Function<String, HttpResponse<String>> call = path -> {
                try { return c.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofString()); }
                catch (Exception e) { throw new RuntimeException(e); }
            };

            HttpResponse<String> list = call.apply("/cities");
            assertEquals(200, list.statusCode());
            assertTrue(list.body().contains("\"default\":\"first\""), list.body());
            assertTrue(list.body().contains("\"id\":\"first\"") && list.body().contains("\"id\":\"second\""), list.body());

            // /bounds follows the city parameter; no parameter means the first city
            assertTrue(call.apply("/bounds").body().contains("\"minLat\":0.000000"));
            assertTrue(call.apply("/bounds?city=second").body().contains("\"minLat\":10.000000"));

            // Routing happens on the selected city's graph: only the second city has "Far Rd".
            String q = "&originLat=10&originLon=20&destLat=" + (10 + STEP) + "&destLon=20";
            HttpResponse<String> onSecond = call.apply("/route?city=second" + q);
            assertEquals(200, onSecond.statusCode());
            assertTrue(onSecond.body().contains("Far Rd"), onSecond.body());
            HttpResponse<String> onDefault = call.apply("/route?" + q.substring(1));
            assertFalse(onDefault.body().contains("Far Rd"), "default city must not answer with the second city's roads");

            // Unknown city
            assertEquals(404, call.apply("/route?city=nowhere&originLat=0&originLon=0&destLat=0&destLon=0").statusCode());
            assertEquals(404, call.apply("/bounds?city=nowhere").statusCode());
        } finally { multi.stop(); }
    }

    // ---------------------------------------------------------------

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private int status(String path) throws Exception { return get(path).statusCode(); }
}
