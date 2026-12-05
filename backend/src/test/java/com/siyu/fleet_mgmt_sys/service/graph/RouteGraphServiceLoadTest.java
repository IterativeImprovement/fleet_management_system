package com.siyu.fleet_mgmt_sys.service.graph;

import com.siyu.fleet_mgmt_sys.model.graph.GraphEdge;
import com.siyu.fleet_mgmt_sys.util.SpeedBandUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class RouteGraphServiceLoadTest {

    @Autowired
    private RouteGraphService routeGraphService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM graph_edges");
        jdbcTemplate.update("DELETE FROM graph_nodes");
    }

    private void edge(long from, long to, String linkId, double length, int band) {
        jdbcTemplate.update("INSERT INTO graph_edges (road_name, from_node_id, to_node_id, link_id, length_metres, current_speed_band) "
                + "VALUES (?, ?, ?, ?, ?, ?)", "ROAD " + linkId, from, to, linkId, length, band);
    }

    @Test
    void reloadBuildsAdjacencyAndTravelTimesFromTheDatabase() {
        jdbcTemplate.update("INSERT INTO graph_nodes (id, latitude, longitude) VALUES (1, 1.30, 103.80), (2, 1.31, 103.81), (3, 1.32, 103.82)");
        edge(1, 2, "L1", 970.0, 4);
        edge(1, 3, "L2", 500.0, 0);   // obstructed
        edge(2, 3, "L1", 194.0, 4);   // same road, split at a junction

        routeGraphService.reload();

        assertEquals(1.31, routeGraphService.getNode(2L).getLatitude());

        List<GraphEdge> fromNode1 = routeGraphService.getEdgesFrom(1L);
        assertEquals(2, fromNode1.size());

        GraphEdge l1 = fromNode1.stream().filter(e -> "L1".equals(e.getLinkId())).findFirst().orElseThrow();
        assertEquals(2L, l1.getToNode().getId());
        assertSame(routeGraphService.getNode(2L), l1.getToNode(), "edges must share the loaded node objects");
        // travel time isn't stored, so it has to be derived on load (it used to come back as 0)
        assertEquals(970.0 / SpeedBandUtils.toMetresPerSecond(4), l1.getTravelTimeSeconds(), 1e-9);

        GraphEdge obstructed = fromNode1.stream().filter(e -> "L2".equals(e.getLinkId())).findFirst().orElseThrow();
        assertEquals(Double.MAX_VALUE, obstructed.getTravelTimeSeconds());

        // both sub-edges of road L1 are found by link id (used for speed updates and obstructions)
        assertEquals(2, routeGraphService.getEdgesByLinkId("L1").size());
    }
}
