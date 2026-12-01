package dk.itu.datasys;

import static dk.itu.datasys.StorageEngine.field;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class JoinOrder {

    private static final Logger LOGGER = LoggerFactory.getLogger(JoinOrder.class);

    record Input(String table, long rows, Map<String, OptionalLong> ndvs) { }

    record Edge(String leftTable, String leftColumn, String rightTable, String rightColumn) {

        boolean connects(String table, List<String> others) {
            return leftTable.equals(table) && others.contains(rightTable)
                    || rightTable.equals(table) && others.contains(leftTable);
        }

        String columnOf(String table) {
            return leftTable.equals(table) ? leftColumn : rightColumn;
        }

        String otherTable(String table) {
            return leftTable.equals(table) ? rightTable : leftTable;
        }
    }

    record Step(String table, Edge edge, long estRows, boolean tableBuilds) { }

    static List<Step> optimized(List<Input> inputs, List<Edge> edges) {
        Chain plan = firstPair(inputs, edges);
        while (plan.steps.size() < inputs.size()) {
            Input bestTable = null;
            Edge bestEdge = null;
            long bestRows = Long.MAX_VALUE;
            for (Input candidate : inputs) {
                if (plan.tables().contains(candidate.table())) {
                    continue;
                }
                List<Edge> connecting = connecting(edges, candidate.table(), plan.tables());
                if (connecting.isEmpty()) {
                    continue;
                }
                if (connecting.size() > 1) {
                    throw leftOver(connecting.get(1));
                }
                long rows = plan.estimate(candidate, connecting.get(0));
                if (rows < bestRows) {
                    bestTable = candidate;
                    bestEdge = connecting.get(0);
                    bestRows = rows;
                }
            }
            if (bestTable == null) {
                throw new IllegalArgumentException("no join predicate connects "
                        + firstRemaining(inputs, plan.tables()) + " to the other tables");
            }
            plan.add(bestTable, bestEdge, bestRows, bestTable.rows() < plan.rows);
        }
        return plan.steps;
    }

    static List<Step> syntax(List<Input> inputs, List<Edge> edges) {
        Chain plan = new Chain(inputs, inputs.get(0));
        for (Input table : inputs.subList(1, inputs.size())) {
            List<Edge> connecting = connecting(edges, table.table(), plan.tables());
            if (connecting.isEmpty()) {
                throw new IllegalArgumentException("no join predicate connects " + table.table()
                        + " to the tables before it; reorder the FROM list");
            }
            if (connecting.size() > 1) {
                throw leftOver(connecting.get(1));
            }
            plan.add(table, connecting.get(0), plan.estimate(table, connecting.get(0)), false);
        }
        return plan.steps;
    }

    private static Chain firstPair(List<Input> inputs, List<Edge> edges) {
        Input bestFirst = null;
        Input bestSecond = null;
        Edge bestEdge = null;
        long bestRows = Long.MAX_VALUE;
        for (Edge edge : edges) {
            int left = position(inputs, edge.leftTable());
            int right = position(inputs, edge.rightTable());
            Input first = inputs.get(Math.min(left, right));
            Input second = inputs.get(Math.max(left, right));
            long rows = new Chain(inputs, first).estimate(second, edge);
            if (rows < bestRows || rows == bestRows && earlier(inputs, first, second, bestFirst, bestSecond)) {
                bestFirst = first;
                bestSecond = second;
                bestEdge = edge;
                bestRows = rows;
            }
        }
        if (bestEdge == null) {
            Chain single = new Chain(inputs, inputs.get(0));
            if (inputs.size() > 1) {
                throw new IllegalArgumentException("no join predicate connects " + inputs.get(1).table()
                        + " to the other tables");
            }
            return single;
        }
        Chain plan = new Chain(inputs, bestFirst);
        List<Edge> connecting = connecting(edges, bestSecond.table(), plan.tables());
        for (Edge edge : connecting) {
            if (edge != bestEdge) {
                throw leftOver(edge);
            }
        }
        plan.add(bestSecond, bestEdge, bestRows, bestSecond.rows() < bestFirst.rows());
        return plan;
    }

    private static boolean earlier(List<Input> inputs, Input first, Input second, Input bestFirst,
            Input bestSecond) {
        int byFirst = Integer.compare(position(inputs, first.table()), position(inputs, bestFirst.table()));
        return byFirst < 0
                || byFirst == 0 && position(inputs, second.table()) < position(inputs, bestSecond.table());
    }

    private static List<Edge> connecting(List<Edge> edges, String table, List<String> joined) {
        return edges.stream().filter(edge -> edge.connects(table, joined)).toList();
    }

    private static int position(List<Input> inputs, String table) {
        for (int i = 0; i < inputs.size(); i++) {
            if (inputs.get(i).table().equals(table)) {
                return i;
            }
        }
        throw new IllegalArgumentException("unknown table: " + table);
    }

    private static String firstRemaining(List<Input> inputs, List<String> joined) {
        return inputs.stream().map(Input::table).filter(table -> !joined.contains(table)).findFirst().orElseThrow();
    }

    private static IllegalArgumentException leftOver(Edge edge) {
        return new IllegalArgumentException("only one join predicate may connect two tables: "
                + edge.leftColumn() + " = " + edge.rightColumn() + " is left over");
    }

    private static final class Chain {
        private final List<Input> inputs;
        private final List<Step> steps = new ArrayList<>();
        private long rows;

        Chain(List<Input> inputs, Input first) {
            this.inputs = inputs;
            steps.add(new Step(first.table(), null, first.rows(), false));
            rows = first.rows();
        }

        List<String> tables() {
            return steps.stream().map(Step::table).toList();
        }

        long estimate(Input table, Edge edge) {
            String joinedTable = edge.otherTable(table.table());
            OptionalLong joinedNdv = Estimator.capped(ndv(inputs.get(position(inputs, joinedTable)),
                    edge.columnOf(joinedTable)), rows);
            long estRows = Estimator.join(rows, table.rows(), joinedNdv, ndv(table, edge.columnOf(table.table())));
            LOGGER.debug("plan={} table={} join={}={} estRows={}",
                    field(String.join(";", tables())), field(table.table()),
                    field(edge.leftColumn()), field(edge.rightColumn()), estRows);
            return estRows;
        }

        void add(Input table, Edge edge, long estRows, boolean tableBuilds) {
            steps.add(new Step(table.table(), edge, estRows, tableBuilds));
            rows = estRows;
        }

        private static OptionalLong ndv(Input input, String column) {
            return input.ndvs().getOrDefault(column, OptionalLong.empty());
        }
    }

    private JoinOrder() {
    }
}
