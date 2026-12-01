package dk.itu.datasys;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import dk.itu.datasys.sql.JoinPredicate;
import dk.itu.datasys.sql.Predicate;
import dk.itu.datasys.sql.SelectStatement;

public final class Planner {

    private final StorageEngine engine;
    private final JoinMode mode;

    public Planner(StorageEngine engine) {
        this(engine, JoinMode.OPTIMIZED);
    }

    public Planner(StorageEngine engine, JoinMode mode) {
        this.engine = engine;
        this.mode = mode;
    }

    public Plan plan(SelectStatement select) {
        List<String> tableNames = select.tableNames();
        JoinedSchema joined = new JoinedSchema(tableNames, engine::schema);
        List<Snapshot> snapshots = tableNames.stream().map(engine::snapshot).toList();
        List<JoinOrder.Edge> edges = select.joins().stream().map(join -> edge(joined, join)).toList();

        List<Plan.TableScan> scans = new ArrayList<>();
        Map<String, Pipeline> pipelines = new HashMap<>();
        List<JoinOrder.Input> inputs = new ArrayList<>();

        for (int i = 0; i < tableNames.size(); i++) {
            String tableName = tableNames.get(i);
            List<Predicate> filters = select.filters().stream()
                    .filter(filter -> joined.resolve(filter.columnName()).table().equals(tableName))
                    .toList();
            Pipeline pipeline = pipeline(tableName, snapshots.get(i), filters);
            scans.add(pipeline.scan());
            pipelines.put(tableName, pipeline);
            if (tableNames.size() > 1) {
                inputs.add(input(tableName, snapshots.get(i), filters, edges, pipeline.partitions()));
            }
        }

        if (tableNames.size() == 1) {
            return new Plan(pipelines.get(tableNames.get(0)).root(), scans, tableNames, mode);
        }

        List<JoinOrder.Step> steps = mode == JoinMode.SYNTAX
                ? JoinOrder.syntax(inputs, edges)
                : JoinOrder.optimized(inputs, edges);
        return new Plan(join(steps, pipelines, tableNames), scans,
                steps.stream().map(JoinOrder.Step::table).toList(), mode);
    }

    private Operator join(List<JoinOrder.Step> steps, Map<String, Pipeline> pipelines, List<String> tableNames) {
        String first = steps.get(0).table();
        Operator root = pipelines.get(first).root();
        List<String> layout = new ArrayList<>(List.of(first));
        List<String> joinedTables = new ArrayList<>(List.of(first));

        for (JoinOrder.Step step : steps.subList(1, steps.size())) {
            String table = step.table();
            String joinedTable = step.edge().otherTable(table);
            int planKey = offset(layout, joinedTable) + column(joinedTable, step.edge().columnOf(joinedTable));
            int tableKey = column(table, step.edge().columnOf(table));
            joinedTables.add(table);
            String tables = String.join(";", joinedTables);
            Operator tableRoot = pipelines.get(table).root();

            if (step.tableBuilds()) {
                root = new HashJoinOperator(tableRoot, root, tableKey, planKey, tables, step.estRows());
                layout.add(0, table);
            } else {
                root = new HashJoinOperator(root, tableRoot, planKey, tableKey, tables, step.estRows());
                layout.add(table);
            }
        }

        return layout.equals(tableNames) ? root : new ProjectOperator(root, fromListOrder(layout, tableNames));
    }

    private int[] fromListOrder(List<String> layout, List<String> tableNames) {
        List<Integer> columns = new ArrayList<>();
        for (String table : tableNames) {
            int offset = offset(layout, table);
            for (int j = 0; j < engine.schema(table).size(); j++) {
                columns.add(offset + j);
            }
        }
        return columns.stream().mapToInt(Integer::intValue).toArray();
    }

    private int offset(List<String> layout, String table) {
        int offset = 0;
        for (String before : layout) {
            if (before.equals(table)) {
                return offset;
            }
            offset += engine.schema(before).size();
        }
        throw new IllegalArgumentException("table not in the plan: " + table);
    }

    private int column(String table, String column) {
        return StorageEngine.columnIndex(engine.schema(table), column);
    }

    private JoinOrder.Input input(String tableName, Snapshot snapshot, List<Predicate> filters,
            List<JoinOrder.Edge> edges, List<PartitionMeta> surviving) {
        List<ColumnSpec> schema = engine.schema(tableName);
        Map<String, OptionalLong> ndvs = new LinkedHashMap<>();
        for (Predicate filter : filters) {
            ndvs.computeIfAbsent(filter.columnName(), name -> ndv(tableName, schema, name, snapshot));
        }
        for (JoinOrder.Edge edge : edges) {
            for (String side : List.of(edge.leftTable(), edge.rightTable())) {
                if (side.equals(tableName)) {
                    ndvs.computeIfAbsent(edge.columnOf(tableName), name -> ndv(tableName, schema, name, snapshot));
                }
            }
        }

        long rows = Estimator.filter(Estimator.scan(surviving), filters.stream()
                .map(filter -> Estimator.selectivity(filter.comparison(), ndvs.get(filter.columnName())))
                .toList());

        Map<String, OptionalLong> joinNdvs = new LinkedHashMap<>();
        for (JoinOrder.Edge edge : edges) {
            if (edge.leftTable().equals(tableName) || edge.rightTable().equals(tableName)) {
                String column = edge.columnOf(tableName);
                joinNdvs.put(column, Estimator.capped(ndvs.get(column), rows));
            }
        }
        return new JoinOrder.Input(tableName, rows, joinNdvs);
    }

    private static OptionalLong ndv(String tableName, List<ColumnSpec> schema, String column, Snapshot snapshot) {
        ColumnSpec spec = schema.get(StorageEngine.columnIndex(schema, column));
        return Estimator.columnNdv(tableName, spec, snapshot.partitions()).ndv();
    }

    private static JoinOrder.Edge edge(JoinedSchema joined, JoinPredicate join) {
        return new JoinOrder.Edge(joined.resolve(join.leftColumn()).table(), join.leftColumn(),
                joined.resolve(join.rightColumn()).table(), join.rightColumn());
    }

    private Pipeline pipeline(String tableName, Snapshot snapshot, List<Predicate> filters) {
        List<ColumnSpec> schema = engine.schema(tableName);
        int total = snapshot.partitions().size();

        List<ColumnPredicate> predicates = filters.stream()
                .map(filter -> ColumnPredicate.of(schema, filter))
                .toList();

        List<PartitionMeta> partitions = new ArrayList<>(snapshot.partitions());
        for (ColumnPredicate predicate : predicates) {
            partitions.retainAll(Pruner.partitionsThatMayMatch(snapshot, schema, predicate));
        }

        Operator root = new ScanOperator(engine, tableName, partitions);
        for (ColumnPredicate predicate : predicates) {
            root = new FilterOperator(root, predicate);
        }

        int read = partitions.size();
        ScanStats stats = new ScanStats(total, read, total - read);
        return new Pipeline(root, new Plan.TableScan(tableName, snapshot.version(), stats), partitions);
    }

    private record Pipeline(Operator root, Plan.TableScan scan, List<PartitionMeta> partitions) { }
}
