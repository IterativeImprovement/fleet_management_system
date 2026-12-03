package com.siyu.fleet_mgmt_sys.service.graph;

import com.siyu.fleet_mgmt_sys.model.Road;
import com.siyu.fleet_mgmt_sys.model.graph.GraphNode;
import com.siyu.fleet_mgmt_sys.repository.RoadRepository;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPInputStream;

import static com.siyu.fleet_mgmt_sys.util.SpeedBandUtils.toMetresPerSecond;

/**
 * Constructs a persistent graph based on road segment info from LTA API.
 *
 * Order of operations:
 * 1. Create nodes from all road endpoints
 * 2. Create initial forward edges between endpoint nodes, calculating baseline travel times
 * 3. Detect crossings, insert junction nodes, split edges at junctions
 *
 * Roads rarely change, so a prebuilt graph ships with the app (resources/graph/*.tsv.gz, exported
 * from a full build) and is streamed into the database on first start. Building from roads is only
 * the fallback when those files are missing; it needs far more memory than a small server has.
 * Either way the write runs in one transaction, so a crash can never leave nodes without edges.
 *
 * To refresh the bundled graph after roads change: build it locally, then export with
 *   COPY (SELECT id, latitude, longitude FROM graph_nodes ORDER BY id) TO STDOUT
 *   COPY (SELECT from_node_id, to_node_id, link_id, coalesce(road_name,''), length_metres,
 *         current_speed_band FROM graph_edges ORDER BY id) TO STDOUT
 * gzipped into resources/graph/graph_nodes.tsv.gz and graph_edges.tsv.gz.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphBuilderService {

    private static final double SNAP_THRESHOLD_DEGREES = 0.000001;  // filtering out floating point noise
    private static final double GRID_CELL_SIZE = 0.01;              // ~1km cells
    private static final int DEFAULT_SPEED_BAND = 4;                // ~35 km/h fallback
    private static final int BATCH_SIZE = 1000;
    private static final String BUNDLED_NODES = "graph/graph_nodes.tsv.gz";
    private static final String BUNDLED_EDGES = "graph/graph_edges.tsv.gz";

    private static final String INSERT_NODE =
            "INSERT INTO graph_nodes (id, latitude, longitude) VALUES (?, ?, ?)";
    private static final String INSERT_EDGE =
            "INSERT INTO graph_edges (road_name, from_node_id, to_node_id, link_id, length_metres, current_speed_band) "
                    + "VALUES (?, ?, ?, ?, ?, ?)";

    private final RoadRepository roadRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    /** True when a usable graph is stored. Nodes without edges (an interrupted old build) don't count. */
    public boolean isBuilt() {
        Long edges = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM graph_edges", Long.class);
        return edges != null && edges > 0;
    }

    public void buildIfEmpty() {
        if (isBuilt()) {
            log.info("Graph already built, skipping.");
            return;
        }
        if (importBundled()) {
            return;
        }
        log.info("No bundled graph found; building road graph from roads...");
        build();
    }

    /** Streams the prebuilt graph shipped with the app into the database. False if it isn't bundled. */
    public boolean importBundled() {
        ClassPathResource nodesFile = new ClassPathResource(BUNDLED_NODES);
        ClassPathResource edgesFile = new ClassPathResource(BUNDLED_EDGES);
        if (!nodesFile.exists() || !edgesFile.exists()) {
            return false;
        }
        long started = System.currentTimeMillis();
        log.info("Importing bundled road graph...");
        int[] counts = new int[2];
        transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM graph_edges");
            jdbcTemplate.update("DELETE FROM graph_nodes");
            // nodes: id, latitude, longitude
            counts[0] = streamRows(nodesFile, INSERT_NODE, f -> new Object[]{
                    Long.parseLong(f[0]), Double.parseDouble(f[1]), Double.parseDouble(f[2])});
            // edges: from_node_id, to_node_id, link_id, road_name, length_metres, current_speed_band
            counts[1] = streamRows(edgesFile, INSERT_EDGE, f -> new Object[]{
                    f[3].isEmpty() ? null : f[3], Long.parseLong(f[0]), Long.parseLong(f[1]), f[2],
                    Double.parseDouble(f[4]), Integer.parseInt(f[5])});
            Long maxId = jdbcTemplate.queryForObject("SELECT COALESCE(MAX(id), 0) FROM graph_nodes", Long.class);
            jdbcTemplate.queryForObject("SELECT setval('graph_node_seq', ?)", Long.class, maxId + 50);
        });
        log.info("Imported bundled graph: {} nodes, {} edges in {} s",
                counts[0], counts[1], (System.currentTimeMillis() - started) / 1000);
        return true;
    }

    private int streamRows(ClassPathResource file, String sql, java.util.function.Function<String[], Object[]> toRow) {
        List<Object[]> batch = new ArrayList<>(BATCH_SIZE);
        int count = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(file.getInputStream()), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                batch.add(toRow.apply(line.split("	", -1)));
                count++;
                if (batch.size() == BATCH_SIZE) {
                    jdbcTemplate.batchUpdate(sql, batch);
                    batch.clear();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file.getPath(), e);
        }
        if (!batch.isEmpty()) jdbcTemplate.batchUpdate(sql, batch);
        return count;
    }

    /** Rebuilds the stored graph from the roads table, replacing whatever was there. */
    public void build() {
        long started = System.currentTimeMillis();

        // Step 1: reduce roads to plain segments, then drop the entities before the heavy work
        List<RoadSegment> segments = loadSegments();
        log.info("Loaded {} road segments", segments.size());
        if (segments.isEmpty()) {
            log.warn("No road segments in the database yet; graph not built.");
            return;
        }

        // Step 2: nodes from road endpoints, and one forward edge per road
        Map<String, GraphNode> nodesByKey = new LinkedHashMap<>();
        List<EdgeSpec> edges = new ArrayList<>(segments.size());
        for (RoadSegment s : segments) {
            GraphNode from = getOrCreateNode(s.x1, s.y1, nodesByKey);
            GraphNode to = getOrCreateNode(s.x2, s.y2, nodesByKey);
            if (from == to) continue;
            edges.add(new EdgeSpec(s.linkId, s.roadName, from, to, s.speedBand));
        }
        segments = null; // edges carry everything still needed
        log.info("Created {} initial forward edges from {} endpoint nodes", edges.size(), nodesByKey.size());

        // Step 3: detect crossings and add junction nodes
        Map<Integer, List<double[]>> junctionPoints = findJunctions(edges, nodesByKey);
        log.info("Found junctions on {} edges; {} nodes in total", junctionPoints.size(), nodesByKey.size());

        // Step 4: write nodes and split edges in one transaction
        List<GraphNode> nodes = new ArrayList<>(nodesByKey.values());
        int[] edgeCount = {0};
        transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM graph_edges");
            jdbcTemplate.update("DELETE FROM graph_nodes");
            insertNodes(nodes);
            edgeCount[0] = insertEdges(edges, junctionPoints, nodesByKey);
        });

        log.info("Graph built: {} nodes, {} edges in {} s",
                nodes.size(), edgeCount[0], (System.currentTimeMillis() - started) / 1000);
    }

    private List<RoadSegment> loadSegments() {
        List<Road> roads = roadRepository.findAllWithSpeedBands();
        List<RoadSegment> segments = new ArrayList<>(roads.size());
        for (Road road : roads) {
            Integer band = road.getRoadSpeedBand() != null ? road.getRoadSpeedBand().getSpeedBand() : null;
            segments.add(new RoadSegment(
                    road.getId(),
                    road.getStartLat(), road.getStartLon(),
                    road.getEndLat(), road.getEndLon(),
                    band != null ? band : DEFAULT_SPEED_BAND,
                    road.getRoadName()));
        }
        return segments;
    }

    // ─── Intersection resolution ──────────────────────────────────────────────

    private Map<Integer, List<double[]>> findJunctions(List<EdgeSpec> edges, Map<String, GraphNode> nodesByKey) {
        Map<String, List<Integer>> grid = buildGrid(edges);

        Map<Integer, List<double[]>> junctionPoints = new HashMap<>();
        // Two segments sharing several cells get compared more than once. Only pairs that actually
        // cross are remembered (as packed longs) so a junction isn't recorded twice.
        LongOpenHashSet crossingPairs = new LongOpenHashSet();

        for (List<Integer> cellIndices : grid.values()) {
            for (int i = 0; i < cellIndices.size(); i++) {
                for (int j = i + 1; j < cellIndices.size(); j++) {
                    int idxA = cellIndices.get(i);
                    int idxB = cellIndices.get(j);

                    EdgeSpec a = edges.get(idxA);
                    EdgeSpec b = edges.get(idxB);

                    double[] intersection = intersect(
                            a.from.getLatitude(), a.from.getLongitude(), a.to.getLatitude(), a.to.getLongitude(),
                            b.from.getLatitude(), b.from.getLongitude(), b.to.getLatitude(), b.to.getLongitude());
                    if (intersection == null) continue;

                    long pairKey = ((long) Math.min(idxA, idxB) << 32) | Math.max(idxA, idxB);
                    if (!crossingPairs.add(pairKey)) continue;

                    getOrCreateNode(intersection[0], intersection[1], nodesByKey);
                    junctionPoints.computeIfAbsent(idxA, k -> new ArrayList<>()).add(intersection);
                    junctionPoints.computeIfAbsent(idxB, k -> new ArrayList<>()).add(intersection);
                }
            }
        }
        return junctionPoints;
    }

    // ─── Persistence (batched JDBC) ───────────────────────────────────────────

    private void insertNodes(List<GraphNode> nodes) {
        // The table was just emptied, so ids restart at 1. The sequence Hibernate uses for any
        // later node inserts is moved past them (pooled optimizer hands out ids below its value).
        List<Object[]> batch = new ArrayList<>(BATCH_SIZE);
        long id = 0;
        for (GraphNode node : nodes) {
            node.setId(++id);
            batch.add(new Object[]{node.getId(), node.getLatitude(), node.getLongitude()});
            if (batch.size() == BATCH_SIZE) {
                jdbcTemplate.batchUpdate(INSERT_NODE, batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) jdbcTemplate.batchUpdate(INSERT_NODE, batch);
        jdbcTemplate.queryForObject("SELECT setval('graph_node_seq', ?)", Long.class, id + 50);
    }

    private int insertEdges(List<EdgeSpec> edges, Map<Integer, List<double[]>> junctionPoints,
                            Map<String, GraphNode> nodesByKey) {
        List<Object[]> batch = new ArrayList<>(BATCH_SIZE);
        int count = 0;
        for (int i = 0; i < edges.size(); i++) {
            EdgeSpec edge = edges.get(i);
            List<double[]> junctions = junctionPoints.get(i);
            List<Object[]> rows = (junctions == null || junctions.isEmpty())
                    ? Collections.singletonList(edgeRow(edge.roadName, edge.from, edge.to, edge))
                    : splitEdge(edge, junctions, nodesByKey);
            for (Object[] row : rows) {
                batch.add(row);
                count++;
                if (batch.size() == BATCH_SIZE) {
                    jdbcTemplate.batchUpdate(INSERT_EDGE, batch);
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) jdbcTemplate.batchUpdate(INSERT_EDGE, batch);
        return count;
    }

    private Object[] edgeRow(String roadName, GraphNode from, GraphNode to, EdgeSpec edge) {
        double length = haversineMetres(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
        return new Object[]{roadName, from.getId(), to.getId(), edge.linkId, length, edge.speedBand};
    }

    // ─── Spatial grid (index-based) ───────────────────────────────────────────

    private Map<String, List<Integer>> buildGrid(List<EdgeSpec> edges) {
        Map<String, List<Integer>> grid = new HashMap<>();
        for (int i = 0; i < edges.size(); i++) {
            for (String cellKey : getCellKeys(edges.get(i))) {
                grid.computeIfAbsent(cellKey, k -> new ArrayList<>()).add(i);
            }
        }
        return grid;
    }

    private List<String> getCellKeys(EdgeSpec e) {
        double minLat = Math.min(e.from.getLatitude(), e.to.getLatitude());
        double maxLat = Math.max(e.from.getLatitude(), e.to.getLatitude());
        double minLon = Math.min(e.from.getLongitude(), e.to.getLongitude());
        double maxLon = Math.max(e.from.getLongitude(), e.to.getLongitude());

        // Convert coordinates to exact integer indices to prevent floating point drift
        int minLatIdx = (int) Math.floor(minLat / GRID_CELL_SIZE);
        int maxLatIdx = (int) Math.floor(maxLat / GRID_CELL_SIZE);
        int minLonIdx = (int) Math.floor(minLon / GRID_CELL_SIZE);
        int maxLonIdx = (int) Math.floor(maxLon / GRID_CELL_SIZE);

        List<String> keys = new ArrayList<>();
        for (int latIdx = minLatIdx; latIdx <= maxLatIdx; latIdx++) {
            for (int lonIdx = minLonIdx; lonIdx <= maxLonIdx; lonIdx++) {
                keys.add(latIdx + ":" + lonIdx);
            }
        }
        return keys;
    }

    // ─── Intersection math ────────────────────────────────────────────────────

    private double[] intersect(double x1, double y1, double x2, double y2,
                               double x3, double y3, double x4, double y4) {
        double d1x = x2 - x1, d1y = y2 - y1;
        double d2x = x4 - x3, d2y = y4 - y3;

        double cross = d1x * d2y - d1y * d2x;
        if (Math.abs(cross) < 1e-10) return null;

        double t = ((x3 - x1) * d2y - (y3 - y1) * d2x) / cross;
        double u = ((x3 - x1) * d1y - (y3 - y1) * d1x) / cross;

        if (t > 1e-9 && t < 1 - 1e-9 && u > 1e-9 && u < 1 - 1e-9) {
            return new double[]{ x1 + t * d1x, y1 + t * d1y };
        }
        return null;
    }

    // ─── Edge splitting ───────────────────────────────────────────────────────

    private List<Object[]> splitEdge(EdgeSpec edge, List<double[]> junctions,
                                     Map<String, GraphNode> nodesByKey) {
        double startLat = edge.from.getLatitude();
        double startLon = edge.from.getLongitude();

        // Sort junctions by distance from edge start
        junctions.sort(Comparator.comparingDouble(p ->
                Math.pow(p[0] - startLat, 2) + Math.pow(p[1] - startLon, 2)));

        List<Object[]> result = new ArrayList<>();
        GraphNode prev = edge.from;
        int subIndex = 1;  // counter for sub-edge naming, scoped to this split call

        for (double[] junction : junctions) {
            GraphNode junctionNode = nodesByKey.get(snapKey(junction[0], junction[1]));
            if (junctionNode == null || junctionNode == prev) continue;

            result.add(edgeRow(edge.roadName + "-" + subIndex++, prev, junctionNode, edge));
            prev = junctionNode;
        }

        // Final sub-edge to original end node
        result.add(edgeRow(edge.roadName + "-" + subIndex, prev, edge.to, edge));
        return result;
    }

    // ─── Node helpers ─────────────────────────────────────────────────────────

    private GraphNode getOrCreateNode(double lat, double lon,
                                      Map<String, GraphNode> nodesByKey) {
        String key = snapKey(lat, lon);
        return nodesByKey.computeIfAbsent(key, k ->
                GraphNode.builder().latitude(lat).longitude(lon).build());
    }

    private String snapKey(double lat, double lon) {
        long latKey = Math.round(lat / SNAP_THRESHOLD_DEGREES);
        long lonKey = Math.round(lon / SNAP_THRESHOLD_DEGREES);
        return latKey + ":" + lonKey;
    }

    // ─── Haversine ────────────────────────────────────────────────────────────

    public static double haversineMetres(double lat1, double lon1,
                                         double lat2, double lon2) {
        final double R = 6_371_000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    // ─── Internal records ─────────────────────────────────────────────────────

    private record RoadSegment(String linkId,
                               double x1, double y1,
                               double x2, double y2,
                               int speedBand,
                               String roadName) {}

    /** A road edge before splitting: just what's needed to split it and write its rows. */
    private record EdgeSpec(String linkId, String roadName, GraphNode from, GraphNode to, int speedBand) {}
}
