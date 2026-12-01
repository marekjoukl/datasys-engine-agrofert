package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

class JoinOrderTest {

    private static final List<JoinOrder.Input> SLIDE_30 = List.of(
            input("orders", 7, "o_custname", 4, "o_prodname", 2),
            input("customers", 4, "c_name", 4, "c_city", 3),
            input("products", 1, "p_name", 1),
            input("cities", 1, "ct_city", 1));

    private static final List<JoinOrder.Edge> SLIDE_30_EDGES = List.of(
            edge("orders", "o_custname", "customers", "c_name"),
            edge("orders", "o_prodname", "products", "p_name"),
            edge("customers", "c_city", "cities", "ct_city"));

    private static JoinOrder.Input input(String table, long rows, Object... columnNdvs) {
        Map<String, OptionalLong> ndvs = new LinkedHashMap<>();
        for (int i = 0; i < columnNdvs.length; i += 2) {
            ndvs.put((String) columnNdvs[i], OptionalLong.of((Integer) columnNdvs[i + 1]));
        }
        return new JoinOrder.Input(table, rows, ndvs);
    }

    private static JoinOrder.Edge edge(String leftTable, String leftColumn, String rightTable, String rightColumn) {
        return new JoinOrder.Edge(leftTable, leftColumn, rightTable, rightColumn);
    }

    private static List<String> tables(List<JoinOrder.Step> steps) {
        return steps.stream().map(JoinOrder.Step::table).toList();
    }

    @Test
    void picksTheSmallestJoinFirstWhenFromListOrderIsTheWorst() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(SLIDE_30, SLIDE_30_EDGES);

        assertEquals(List.of("customers", "cities", "orders", "products"), tables(steps));
        assertEquals(List.of(4L, 1L, 2L, 1L), steps.stream().map(JoinOrder.Step::estRows).toList());
    }

    @Test
    void theSmallerEstimatedInputBuilds() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(SLIDE_30, SLIDE_30_EDGES);

        assertEquals(List.of(false, true, false, true),
                steps.stream().map(JoinOrder.Step::tableBuilds).toList());
    }

    @Test
    void anInputOfEqualSizeLetsTheJoinedTablesBuild() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(
                List.of(input("a", 3, "a_k", 3), input("b", 3, "b_k", 3)),
                List.of(edge("a", "a_k", "b", "b_k")));

        assertEquals(List.of(false, false), steps.stream().map(JoinOrder.Step::tableBuilds).toList());
    }

    @Test
    void neverPicksACrossProductWhileAConnectedTableExists() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(
                List.of(input("a", 1, "a_k", 1), input("c", 1, "c_k", 1),
                        input("f", 1000, "f_a", 10, "f_c", 10)),
                List.of(edge("f", "f_a", "a", "a_k"), edge("f", "f_c", "c", "c_k")));

        for (int i = 1; i < steps.size(); i++) {
            JoinOrder.Step step = steps.get(i);
            assertNotNull(step.edge(), step.toString());
            String other = step.edge().leftTable().equals(step.table())
                    ? step.edge().rightTable()
                    : step.edge().leftTable();
            assertTrue(tables(steps.subList(0, i)).contains(other), steps.toString());
        }
    }

    @Test
    void tiesGoToTheFromListOrder() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(
                List.of(input("x", 4, "x_y", 2, "x_z", 2), input("y", 2, "y_k", 2), input("z", 2, "z_k", 2)),
                List.of(edge("x", "x_z", "z", "z_k"), edge("x", "x_y", "y", "y_k")));

        assertEquals(List.of("x", "y", "z"), tables(steps));
    }

    @Test
    void syntaxKeepsTheFromListOrderAndTheIntermediateBuilds() {
        List<JoinOrder.Step> steps = JoinOrder.syntax(SLIDE_30, SLIDE_30_EDGES);

        assertEquals(List.of("orders", "customers", "products", "cities"), tables(steps));
        assertEquals(List.of(7L, 7L, 4L, 1L), steps.stream().map(JoinOrder.Step::estRows).toList());
        assertEquals(List.of(false, false, false, false),
                steps.stream().map(JoinOrder.Step::tableBuilds).toList());
    }

    @Test
    void rejectsADisconnectedJoinGraph() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JoinOrder.optimized(
                List.of(input("a", 2, "a_k", 2), input("b", 2, "b_k", 2), input("c", 2, "c_k", 2)),
                List.of(edge("a", "a_k", "b", "b_k"))));

        assertEquals("no join predicate connects c to the other tables", error.getMessage());
    }

    @Test
    void syntaxKeepsWeekTensErrors() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JoinOrder.syntax(
                List.of(input("orders", 7, "o_custname", 4), input("cities", 1, "ct_city", 1),
                        input("customers", 4, "c_name", 4, "c_city", 3)),
                List.of(edge("orders", "o_custname", "customers", "c_name"),
                        edge("customers", "c_city", "cities", "ct_city"))));

        assertEquals("no join predicate connects cities to the tables before it; reorder the FROM list",
                error.getMessage());
    }

    @Test
    void rejectsASecondPredicateToTheJoinedTables() {
        List<JoinOrder.Input> inputs = List.of(
                input("customers", 4, "c_city", 4, "c_name", 2),
                input("cities", 3, "ct_city", 3, "ct_country", 1));
        List<JoinOrder.Edge> edges = List.of(
                edge("customers", "c_city", "cities", "ct_city"),
                edge("customers", "c_name", "cities", "ct_country"));
        String expected = "only one join predicate may connect two tables: c_name = ct_country is left over";

        assertEquals(expected, assertThrows(IllegalArgumentException.class,
                () -> JoinOrder.optimized(inputs, edges)).getMessage());
        assertEquals(expected, assertThrows(IllegalArgumentException.class,
                () -> JoinOrder.syntax(inputs, edges)).getMessage());
    }

    @Test
    void anEmptyTableJoinsToZeroRows() {
        List<JoinOrder.Step> steps = JoinOrder.optimized(
                List.of(input("a", 0, "a_k", 0), input("b", 5, "b_k", 5)),
                List.of(edge("a", "a_k", "b", "b_k")));

        assertEquals(List.of(0L, 0L), steps.stream().map(JoinOrder.Step::estRows).toList());
    }
}
