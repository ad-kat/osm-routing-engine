package com.osmrouter.routing;

import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.Node;
import com.osmrouter.model.RouteResult;
import com.osmrouter.parser.OsmParser;

import java.util.*;

/**
 * Reproducible Dijkstra vs A* comparison on identical origin/destination pairs.
 *
 * Usage: java --enable-preview -cp out/classes com.osmrouter.routing.Benchmark map.osm [pairs] [seed]
 *
 * Pairs are drawn from graph nodes with a fixed seed, so every run uses the same
 * queries. Pairs closer than MIN_PAIR_METRES are skipped so trivial hops do not
 * dominate the averages. Wall time is measured with System.nanoTime around the
 * engine call after a warm-up pass.
 */
public class Benchmark {

    private static final double MIN_PAIR_METRES = 2_000;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: Benchmark <map.osm> [pairs=100] [seed=42]");
            System.exit(1);
        }
        int pairs = args.length > 1 ? Integer.parseInt(args[1]) : 100;
        long seed = args.length > 2 ? Long.parseLong(args[2]) : 42L;

        Runtime rt = Runtime.getRuntime();
        System.gc();
        long memBefore = rt.totalMemory() - rt.freeMemory();
        long t0 = System.nanoTime();
        RoadGraph graph = new OsmParser().parse(args[0]);
        double loadSec = (System.nanoTime() - t0) / 1e9;
        System.gc();
        long memAfter = rt.totalMemory() - rt.freeMemory();

        System.out.printf("%n== Graph ==%n");
        System.out.printf("Nodes: %,d  Edges: %,d%n", graph.nodeCount(), graph.edgeCount());
        System.out.printf("Load time: %.1f s   Heap used by graph: ~%d MB%n",
                loadSec, Math.max(0, memAfter - memBefore) / (1024 * 1024));

        List<Node> nodes = new ArrayList<>(graph.allNodes());
        nodes.sort(Comparator.comparingLong(Node::id)); // deterministic order
        Random rnd = new Random(seed);

        RoutingEngine dijkstra = RoutingEngineFactory.get("dijkstra");
        RoutingEngine astar    = RoutingEngineFactory.get("astar");

        for (TravelProfile profile : TravelProfile.values()) {
            // Build a fixed list of routable pairs for this profile.
            List<long[]> queries = new ArrayList<>();
            int attempts = 0;
            while (queries.size() < pairs && attempts++ < pairs * 50) {
                Node a = nodes.get(rnd.nextInt(nodes.size()));
                Node b = nodes.get(rnd.nextInt(nodes.size()));
                if (a.distanceTo(b) < MIN_PAIR_METRES) continue;
                if (dijkstra.route(graph, a.id(), b.id(), profile).isEmpty()) continue; // disconnected
                queries.add(new long[]{a.id(), b.id()});
            }

            // Warm-up (JIT) on the first few pairs.
            for (int i = 0; i < Math.min(5, queries.size()); i++) {
                dijkstra.route(graph, queries.get(i)[0], queries.get(i)[1], profile);
                astar.route(graph, queries.get(i)[0], queries.get(i)[1], profile);
            }

            double dMs = 0, aMs = 0, dExp = 0, aExp = 0, km = 0;
            int mismatches = 0;
            for (long[] q : queries) {
                long s = System.nanoTime();
                RouteResult d = dijkstra.route(graph, q[0], q[1], profile).orElseThrow();
                dMs += (System.nanoTime() - s) / 1e6;
                s = System.nanoTime();
                RouteResult a = astar.route(graph, q[0], q[1], profile).orElseThrow();
                aMs += (System.nanoTime() - s) / 1e6;
                dExp += d.nodesExplored();
                aExp += a.nodesExplored();
                km += d.totalDistanceKm();
                if (Math.abs(d.estimatedTimeSeconds() - a.estimatedTimeSeconds()) > 1e-6) mismatches++;
            }
            int n = queries.size();
            if (n == 0) { System.out.printf("%n%s: no routable pairs found%n", profile); continue; }
            System.out.printf("%n== %s, %d pairs (seed %d, >= %.0f m apart) ==%n", profile, n, seed, MIN_PAIR_METRES);
            System.out.printf("| Algorithm | Avg runtime | Avg nodes explored | Avg route | Cost mismatches |%n");
            System.out.printf("|---|---|---|---|---|%n");
            System.out.printf("| Dijkstra | %.1f ms | %,.0f | %.2f km | - |%n", dMs / n, dExp / n, km / n);
            System.out.printf("| A*       | %.1f ms | %,.0f | %.2f km | %d |%n", aMs / n, aExp / n, km / n, mismatches);
            System.out.printf("A* speedup: %.2fx runtime, %.2fx fewer nodes explored%n", dMs / aMs, dExp / aExp);
        }
    }
}
