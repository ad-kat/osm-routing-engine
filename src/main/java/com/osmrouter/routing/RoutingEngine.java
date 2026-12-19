package com.osmrouter.routing;

import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.Edge;
import com.osmrouter.model.Node;
import com.osmrouter.model.RouteResult;

import java.util.*;

/**
 * Pluggable routing engine interface — allows Dijkstra and A* to be
 * swapped at runtime (Strategy pattern), mirroring how production
 * routing platforms expose multiple algorithm backends.
 */
public interface RoutingEngine {
    Optional<RouteResult> route(RoadGraph graph, long sourceId, long targetId, TravelProfile profile);
    String name();
}

// ===================================================================
// Dijkstra implementation — O((V + E) log V) via binary heap
// ===================================================================

class DijkstraEngine implements RoutingEngine {

    @Override
    public String name() { return "Dijkstra"; }

    @Override
    public Optional<RouteResult> route(RoadGraph graph, long sourceId, long targetId, TravelProfile profile) {
        long startTime = System.currentTimeMillis();

        Map<Long, Double> dist   = new HashMap<>();
        Map<Long, Long>   prev   = new HashMap<>();
        PriorityQueue<long[]> pq = new PriorityQueue<>(Comparator.comparingDouble(a -> Double.longBitsToDouble(a[2])));

        dist.put(sourceId, 0.0);
        pq.offer(new long[]{-1L, sourceId, 0L});
        int explored = 0;

        while (!pq.isEmpty()) {
            long[] curr   = pq.poll();
            long prevId   = curr[0];
            long nodeId   = curr[1];
            double cost   = Double.longBitsToDouble(curr[2]);

            if (cost > dist.getOrDefault(nodeId, Double.MAX_VALUE)) continue;
            explored++;
            if (nodeId == targetId) break;

            for (Edge e : graph.getEdges(nodeId)) {
                if (!profile.allows(e.highwayType())) continue;
                if (graph.isRestricted(prevId, nodeId, e.toId())) continue;
                double newCost = cost + e.weightMetres() / profile.speedMs(e.highwayType());
                if (newCost < dist.getOrDefault(e.toId(), Double.MAX_VALUE)) {
                    dist.put(e.toId(), newCost);
                    prev.put(e.toId(), nodeId);
                    pq.offer(new long[]{nodeId, e.toId(), Double.doubleToLongBits(newCost)});
                }
            }
        }

        if (!dist.containsKey(targetId)) return Optional.empty();
        List<Node> path = reconstructPath(graph, prev, sourceId, targetId);
        long ms = System.currentTimeMillis() - startTime;
        return Optional.of(new RouteResult(path, pathDistance(path), dist.get(targetId), name(), ms, explored));
    }

    static double pathDistance(List<Node> path) {
        double d = 0;
        for (int i = 0; i < path.size() - 1; i++) d += path.get(i).distanceTo(path.get(i + 1));
        return d;
    }

    static List<Node> reconstructPath(RoadGraph graph, Map<Long, Long> prev, long source, long target) {
        LinkedList<Node> path = new LinkedList<>();
        long curr = target;
        while (curr != source) {
            path.addFirst(graph.getNode(curr));
            Long p = prev.get(curr);
            if (p == null) return Collections.emptyList();
            curr = p;
        }
        path.addFirst(graph.getNode(source));
        return path;
    }
}

// ===================================================================
// A* implementation — Dijkstra + Haversine heuristic
// Explores significantly fewer nodes on large graphs
// ===================================================================

class AStarEngine implements RoutingEngine {

    @Override
    public String name() { return "A*"; }

    /** Multiplier applied to the cost of edges already used by an earlier alternative route. */
    static final double ALTERNATIVE_PENALTY = 5.0;

    @Override
    public Optional<RouteResult> route(RoadGraph graph, long sourceId, long targetId, TravelProfile profile) {
        return route(graph, sourceId, targetId, profile, Set.of());
    }

    /**
     * A* with optional edge penalties, used to generate alternative routes.
     *
     * Directed edges named in {@code penalizedEdges} (as "fromId,toId") cost {@link #ALTERNATIVE_PENALTY} times
     * more during the search, which steers it away from earlier routes. The returned travel time is always the
     * real time of the chosen path, not the penalised search cost.
     */
    Optional<RouteResult> route(RoadGraph graph, long sourceId, long targetId, TravelProfile profile,
                                Set<String> penalizedEdges) {
        long startTime = System.currentTimeMillis();
        Node target = graph.getNode(targetId);
        if (target == null) return Optional.empty();

        Map<Long, Double> gScore = new HashMap<>();   // search cost, including penalties
        Map<Long, Double> real   = new HashMap<>();   // real travel time along the same best path
        Map<Long, Long>   prev   = new HashMap<>();
        PriorityQueue<long[]> open = new PriorityQueue<>(Comparator.comparingDouble(a -> Double.longBitsToDouble(a[2])));

        gScore.put(sourceId, 0.0);
        real.put(sourceId, 0.0);
        double h0 = heuristic(graph.getNode(sourceId), target, profile);
        open.offer(new long[]{-1L, sourceId, Double.doubleToLongBits(h0), Double.doubleToLongBits(0.0)});
        int explored = 0;

        while (!open.isEmpty()) {
            long[] curr   = open.poll();
            long prevId   = curr[0];
            long nodeId   = curr[1];
            double gCurr  = Double.longBitsToDouble(curr[3]);

            // Skip stale queue entries (a cheaper route to this node was found after this one was queued).
            // Expanding a stale entry would pair the node's best cost with an outdated predecessor, which
            // lets the turn-restriction check pass for the wrong approach direction.
            if (gCurr > gScore.getOrDefault(nodeId, Double.MAX_VALUE)) continue;
            explored++;
            if (nodeId == targetId) break;

            for (Edge e : graph.getEdges(nodeId)) {
                if (!profile.allows(e.highwayType())) continue;
                if (graph.isRestricted(prevId, nodeId, e.toId())) continue;
                double edgeSeconds = e.weightMetres() / profile.speedMs(e.highwayType());
                double searchCost  = penalizedEdges.contains(nodeId + "," + e.toId()) ? edgeSeconds * ALTERNATIVE_PENALTY : edgeSeconds;
                double tentativeG  = gCurr + searchCost;
                if (tentativeG < gScore.getOrDefault(e.toId(), Double.MAX_VALUE)) {
                    gScore.put(e.toId(), tentativeG);
                    real.put(e.toId(), real.get(nodeId) + edgeSeconds);
                    prev.put(e.toId(), nodeId);
                    Node neighbour = graph.getNode(e.toId());
                    double h = (neighbour != null) ? heuristic(neighbour, target, profile) : 0;
                    open.offer(new long[]{nodeId, e.toId(), Double.doubleToLongBits(tentativeG + h), Double.doubleToLongBits(tentativeG)});
                }
            }
        }

        if (!gScore.containsKey(targetId)) return Optional.empty();
        List<Node> path = DijkstraEngine.reconstructPath(graph, prev, sourceId, targetId);
        long ms = System.currentTimeMillis() - startTime;
        return Optional.of(new RouteResult(path, DijkstraEngine.pathDistance(path), real.get(targetId), name(), ms, explored));
    }

    /** Admissible heuristic: min travel time = straight-line dist / max possible speed */
    private double heuristic(Node a, Node b, TravelProfile profile) {
        return a.distanceTo(b) / profile.maxSpeedMs();
    }
}

// ===================================================================
// Factory — select algorithm by name
// ===================================================================

/**
 * Factory for routing algorithm selection.
 * Mirrors production routing platforms that expose multiple algorithm
 * backends (shortest path, fastest path, eco-routing, etc.)
 */
class RoutingEngineFactory {
    public static RoutingEngine get(String algorithm) {
        return switch (algorithm.toLowerCase()) {
            case "astar", "a*" -> new AStarEngine();
            default            -> new DijkstraEngine();
        };
    }
}
