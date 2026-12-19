package com.osmrouter.routing;

import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.Edge;
import com.osmrouter.model.Node;
import com.osmrouter.model.RouteResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Alternative routes: penalties steer the search, but reported times and restrictions stay honest. */
class AlternativeRoutesTest {

    private static final double STEP = 0.0009; // ~100 m of latitude
    private static final double WALK = 1.4;    // m/s, walking profile

    /** S(1) -> A(2) -> T(3) is short; S(1) -> B(4) -> T(3) is longer. Explicit weights, all >= straight-line distance. */
    private static RoadGraph twoRouteGraph() {
        RoadGraph g = new RoadGraph();
        g.addNode(new Node(1, 0, 0));
        g.addNode(new Node(2, STEP, 0));
        g.addNode(new Node(3, 2 * STEP, 0));
        g.addNode(new Node(4, STEP, STEP));
        g.addEdge(new Edge(1, 2, 100, "a", "residential"));
        g.addEdge(new Edge(2, 3, 100, "a", "residential"));
        g.addEdge(new Edge(1, 4, 150, "b", "residential"));
        g.addEdge(new Edge(4, 3, 150, "b", "residential"));
        return g;
    }

    @Test
    @DisplayName("Penalising the first edge of the fastest route steers A* to the other route")
    void penaltySteersSearch() {
        RoadGraph g = twoRouteGraph();
        AStarEngine engine = new AStarEngine();

        List<Node> plain = engine.route(g, 1, 3, TravelProfile.WALKING).orElseThrow().path();
        assertEquals(2L, plain.get(1).id(), "unpenalised route goes via node 2");

        List<Node> steered = engine.route(g, 1, 3, TravelProfile.WALKING, Set.of("1,2")).orElseThrow().path();
        assertEquals(4L, steered.get(1).id(), "penalised route goes via node 4");
    }

    @Test
    @DisplayName("A route forced through a penalised edge still reports its real travel time")
    void reportedTimeIsNotThePenalisedCost() {
        RoadGraph g = new RoadGraph();
        g.addNode(new Node(1, 0, 0));
        g.addNode(new Node(2, STEP, 0));
        g.addNode(new Node(3, 2 * STEP, 0));
        g.addEdge(new Edge(1, 2, 100, "a", "residential"));
        g.addEdge(new Edge(2, 3, 100, "a", "residential"));

        RouteResult r = new AStarEngine().route(g, 1, 3, TravelProfile.WALKING, Set.of("1,2", "2,3")).orElseThrow();
        assertEquals(200 / WALK, r.estimatedTimeSeconds(), 1e-6,
                "time must be 200 m at walking speed, not multiplied by the edge penalty");
    }

    @Test
    @DisplayName("Every alternative's time matches its own distance (walking: one speed everywhere)")
    void alternativesReportRealTimes() {
        // Edge weights come from the node coordinates here, so distance and time are consistent by construction.
        RoadGraph g = new RoadGraph();
        g.addNode(new Node(1, 0, 0));
        g.addNode(new Node(2, STEP, 0));
        g.addNode(new Node(3, 2 * STEP, 0));
        g.addNode(new Node(4, STEP, STEP));
        g.addBidirectionalEdge(1, 2, "a", "residential");
        g.addBidirectionalEdge(2, 3, "a", "residential");
        g.addBidirectionalEdge(1, 4, "b", "residential");
        g.addBidirectionalEdge(4, 3, "b", "residential");
        String json = new RouterService(g).alternatives(0, 0, 2 * STEP, 0, 2, TravelProfile.WALKING);

        Matcher dist = Pattern.compile("\"distance_km\":([0-9.]+)").matcher(json);
        Matcher time = Pattern.compile("\"estimated_time\":\"(\\d+) min (\\d+) sec\"").matcher(json);
        int features = 0;
        while (dist.find() && time.find()) {
            features++;
            double metres  = Double.parseDouble(dist.group(1)) * 1000;
            double seconds = Integer.parseInt(time.group(1)) * 60 + Integer.parseInt(time.group(2));
            assertEquals(metres / WALK, seconds, 2.0,
                    "alternative " + features + " reports " + seconds + " s for " + metres + " m");
        }
        assertEquals(2, features, "expected two alternatives");
    }
}
