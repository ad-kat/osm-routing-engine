package com.osmrouter;

import com.osmrouter.api.RoutingApiServer;
import com.osmrouter.graph.RoadGraph;
import com.osmrouter.model.Node;
import com.osmrouter.parser.OsmParser;
import com.osmrouter.parser.SyntheticOsmGenerator;
import com.osmrouter.routing.RouterService;

import java.nio.file.Path;
import java.util.*;

/**
 * Entry point for the OSM Routing Engine.
 *
 * Usage:
 *   java -jar osm-router.jar                          # synthetic grid network, demo routes only
 *   java -jar osm-router.jar london.osm               # load one real OSM extract, demo routes only
 *   java -jar osm-router.jar london.osm --serve       # ... and start the REST API on port 8080
 *   java -jar osm-router.jar london.osm manhattan.osm --serve   # one server, several cities
 *
 * Each .osm file becomes a city whose id is the file name without the extension
 * (london.osm -> "london"). The first file is the default city.
 */
public class Main {

    public static void main(String[] args) throws Exception {
        System.out.println("╔══════════════════════════════════════════╗");
        System.out.println("║        OSM Graph Routing Engine          ║");
        System.out.println("║   Dijkstra & A* on OpenStreetMap data    ║");
        System.out.println("╚══════════════════════════════════════════╝\n");

        List<String> osmFiles = new ArrayList<>();
        boolean serveApi = false;
        for (String arg : args) {
            if (arg.endsWith(".osm")) osmFiles.add(arg);
            if (arg.equals("--serve")) serveApi = true;
        }

        // Generate synthetic data if no real OSM file provided
        if (osmFiles.isEmpty()) {
            String synthetic = "/tmp/synthetic.osm";
            System.out.println("No OSM file provided — generating synthetic 15x15 grid network...");
            System.out.println("(Pass a real .osm file as argument for real-world routing)\n");
            SyntheticOsmGenerator.generate(synthetic, 15, 15, 51.490, -0.180, 0.003);
            osmFiles.add(synthetic);
        }

        // Parse each OSM file into its own graph
        Map<String, RouterService> cities = new LinkedHashMap<>();
        for (String file : osmFiles) {
            RoadGraph graph = new OsmParser().parse(file);
            String id = cityId(file, cities.keySet());
            System.out.printf("%nCity '%s' loaded: %,d nodes, %,d edges%n%n", id, graph.nodeCount(), graph.edgeCount());
            cities.put(id, new RouterService(graph));
        }

        // Demo: three routes on the first city, between seeded random nodes of the loaded graph
        Map.Entry<String, RouterService> first = cities.entrySet().iterator().next();
        System.out.printf("── Demo Routes (%s) ─────────────────────────────────%n", first.getKey());
        List<Node> nodes = new ArrayList<>(first.getValue().getGraph().allNodes());
        nodes.sort(Comparator.comparingLong(Node::id));
        Random rnd = new Random(7);
        String[] labels = {"Cross-city", "Short hop", "Medium trip"};
        double[] minMetres = {3000, 300, 1500};
        for (int i = 0; i < labels.length; i++) {
            Node[] pair = pickPair(nodes, rnd, minMetres[i], minMetres[i] * (i == 1 ? 3 : 1e9));
            if (pair == null) continue;
            System.out.printf("%n[Route %d] %s%n", i + 1, labels[i]);
            first.getValue().benchmark(pair[0].lat(), pair[0].lon(), pair[1].lat(), pair[1].lon());
        }

        System.out.println("─────────────────────────────────────────────────────");
        System.out.println("\nKey insight: A* explores fewer nodes than Dijkstra");
        System.out.println("because its Haversine heuristic guides search toward");
        System.out.println("the destination — critical for large production maps.");

        // Optionally start REST API
        if (serveApi) {
            RoutingApiServer apiServer = new RoutingApiServer(cities, 8080);
            apiServer.start();
            System.out.println("\nAPI server running. Press Ctrl+C to stop.");
            Runtime.getRuntime().addShutdownHook(new Thread(apiServer::stop));
            Thread.currentThread().join();
        }
    }

    /** City id = lower-cased file name without ".osm", made unique if two files share a name. */
    private static String cityId(String file, Set<String> taken) {
        String base = Path.of(file).getFileName().toString().replaceFirst("\\.osm$", "").toLowerCase();
        String id = base;
        for (int n = 2; taken.contains(id); n++) id = base + "-" + n;
        return id;
    }

    /** Two random nodes whose straight-line distance is within [minM, maxM], or null if none found. */
    private static Node[] pickPair(List<Node> nodes, Random rnd, double minM, double maxM) {
        for (int tries = 0; tries < 10_000; tries++) {
            Node a = nodes.get(rnd.nextInt(nodes.size()));
            Node b = nodes.get(rnd.nextInt(nodes.size()));
            double d = a.distanceTo(b);
            if (d >= minM && d <= maxM) return new Node[]{a, b};
        }
        return null;
    }
}
