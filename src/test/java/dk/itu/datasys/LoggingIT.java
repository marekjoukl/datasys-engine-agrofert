package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;

class LoggingIT {

    private static final String SETUP = """
            CREATE TABLE trips (city STRING, distance LONG, price DOUBLE);
            COPY trips FROM 'src/test/resources/trips_sorted.csv';
            """;

    private static final String LONG_TRIPS = "SELECT * FROM trips WHERE distance > 200;";

    private static final String TESTBED = """
            CREATE TABLE orders (o_orderkey LONG, o_custname STRING, o_prodname STRING, o_quantity LONG);
            CREATE TABLE products (p_name STRING, p_price DOUBLE);
            CREATE TABLE customers (c_name STRING, c_city STRING);
            CREATE TABLE cities (ct_city STRING, ct_country STRING, ct_population LONG);
            COPY orders FROM 'src/test/resources/testbed/orders.csv';
            COPY products FROM 'src/test/resources/testbed/products.csv';
            COPY customers FROM 'src/test/resources/testbed/customers.csv';
            COPY cities FROM 'src/test/resources/testbed/cities.csv';
            """;

    private static final String FOUR_TABLES = """
            SELECT * FROM orders, customers, products, cities
            WHERE o_custname = c_name AND o_prodname = p_name AND c_city = ct_city;
            """;

    @Test
    void everyStatementEmitsSevenFieldCsvLines(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, LONG_TRIPS);

        assertFalse(lines.isEmpty(), "no log lines were written for this session");
        for (String line : lines) {
            assertEquals(7, line.split(",", -1).length, line);
        }
    }

    @Test
    void everyMinMaxCreatedDuringCopyIsLogged(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, "");

        assertEquals(12, messages(lines).stream().filter(m -> m.contains(" min=")).count());
        assertTrue(messages(lines).contains("table=trips partition=0 column=distance min=12 max=31 rows=2 ndv=2"),
                messages(lines).toString());
        assertTrue(messages(lines).contains("table=trips partition=3 column=city min=Aalborg max=Esbjerg rows=2 ndv=2"),
                messages(lines).toString());
    }

    @Test
    void everyNewPartitionLogsWhereItsBytesStartAndHowManyThereAre(@TempDir Path dir) throws Exception {
        List<String> partitions = messages(run(dir, "")).stream()
                .filter(m -> m.contains(" offset="))
                .toList();

        assertEquals(4, partitions.size(), partitions.toString());
        long expectedOffset = DataFile.HEADER_SIZE;
        for (int i = 0; i < partitions.size(); i++) {
            String partition = partitions.get(i);
            assertTrue(partition.startsWith("table=trips partition=" + i + " "), partition);
            assertEquals(expectedOffset, valueOf(partition, "offset"), partition);
            assertEquals(2, valueOf(partition, "rows"), partition);
            expectedOffset += valueOf(partition, "length");
        }
    }

    @Test
    void everyWriterLogsTheVersionItPinned(@TempDir Path dir) throws Exception {
        List<String> messages = messages(run(dir, "DELETE FROM trips WHERE distance = 95;"));

        assertTrue(messages.contains("pinned table=trips base=0"), messages.toString());
        assertTrue(messages.contains("pinned table=trips base=1"), messages.toString());
    }

    @Test
    void aWriterOnAFreshThreadLogsLinesThatCanBeLoadedBackIntoTheEngine(@TempDir Path dir)
            throws Exception {
        StorageEngine engine = new StorageEngine(dir, 2);
        engine.createTable("trips", List.of(
                new ColumnSpec("city", ColumnType.STRING),
                new ColumnSpec("distance", ColumnType.LONG),
                new ColumnSpec("price", ColumnType.DOUBLE)));

        String sessionId;
        try (ExecutorService writer = Executors.newSingleThreadExecutor()) {
            sessionId = writer.submit(() -> {
                engine.copyFile("trips", "src/test/resources/trips_sorted.csv");
                return MDC.get("sessionId");
            }).get(10, TimeUnit.SECONDS);
        }

        assertNotNull(sessionId, "the writer's thread got no session");
        List<String> lines = linesFor(sessionId);
        assertTrue(messages(lines).contains("pinned table=trips base=0"), messages(lines).toString());
        for (String line : lines) {
            Long.parseLong(line.split(",", 7)[2]);
            Long.parseLong(line.split(",", 7)[3]);
        }
    }

    @Test
    void everyPruneOrReadDecisionIsLogged(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, LONG_TRIPS);

        List<String> decisions = messages(lines).stream()
                .filter(m -> m.contains("decision="))
                .toList();

        assertEquals(4, decisions.size());
        assertEquals(3, decisions.stream().filter(m -> m.endsWith("decision=PRUNED")).count());
        assertEquals(1, decisions.stream().filter(m -> m.endsWith("decision=READ")).count());
        assertTrue(decisions.get(0).contains("comparison=GREATER_THAN const=200 partition=0 min=12 max=31"),
                decisions.get(0));
    }

    @Test
    void theSelectSummaryLineCarriesTheScanStats(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, LONG_TRIPS);

        assertTrue(
                messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=SELECT table=trips joinOrder=trips mode=optimized rowsOut=2 partitionsRead=1"
                        + " partitionsPruned=3 version=1 ")),
                messages(lines).toString());
    }

    @Test
    void aSingleTableSelectLogsNoJoinOrderCandidates(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, LONG_TRIPS);

        assertEquals(List.of(), classLines(lines, "JoinOrder"));
        assertEquals(List.of(), classLines(lines, "ProjectOperator"));
    }

    @Test
    void aSyntaxSummaryLineNamesTheFromListOrder(@TempDir Path dir) throws Exception {
        List<String> lines = execute(dir, TESTBED + FOUR_TABLES, JoinMode.SYNTAX);

        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=SELECT table=orders;customers;products;cities"
                        + " joinOrder=orders;customers;products;cities mode=syntax rowsOut=4 ")),
                messages(lines).toString());
    }

    @Test
    void everyJoinLogsItsSizesLeftDeepInFromListOrder(@TempDir Path dir) throws Exception {
        List<String> joins = joinLines(execute(dir, TESTBED + FOUR_TABLES, JoinMode.SYNTAX));

        assertEquals(List.of(
                "tables=orders;customers estRows=6 rowsBuild=4 keys=3 rowsProbe=3 rowsOut=4",
                "tables=orders;customers;products estRows=6 rowsBuild=4 keys=2 rowsProbe=2 rowsOut=4",
                "tables=orders;customers;products;cities estRows=6 rowsBuild=4 keys=2 rowsProbe=2 rowsOut=4"),
                joins);
    }

    @Test
    void aFilterRunsBelowTheJoinsSoTheJoinProbesFewerRows(@TempDir Path dir) throws Exception {
        List<String> joins = joinLines(execute(dir, TESTBED + """
                SELECT * FROM orders, customers, products
                WHERE o_custname = c_name AND o_prodname = p_name AND c_city = 'Copenhagen';
                """, JoinMode.SYNTAX));

        assertEquals(List.of(
                "tables=orders;customers estRows=4 rowsBuild=4 keys=3 rowsProbe=2 rowsOut=3",
                "tables=orders;customers;products estRows=4 rowsBuild=3 keys=2 rowsProbe=2 rowsOut=3"),
                joins);
    }

    @Test
    void optimizedJoinsTheSmallestPairFirstAndTheSmallerInputBuilds(@TempDir Path dir) throws Exception {
        List<String> lines = execute(dir, TESTBED + FOUR_TABLES, JoinMode.OPTIMIZED);

        List<String> candidates = classLines(lines, "JoinOrder");
        assertTrue(candidates.contains("plan=orders table=customers join=o_custname=c_name estRows=6"),
                candidates.toString());
        assertTrue(candidates.contains("plan=orders table=products join=o_prodname=p_name estRows=4"),
                candidates.toString());
        assertTrue(candidates.contains("plan=customers table=cities join=c_city=ct_city estRows=3"),
                candidates.toString());
        assertEquals(List.of(
                "tables=customers;cities estRows=3 rowsBuild=2 keys=2 rowsProbe=3 rowsOut=3",
                "tables=customers;cities;orders estRows=6 rowsBuild=3 keys=3 rowsProbe=4 rowsOut=4",
                "tables=customers;cities;orders;products estRows=6 rowsBuild=2 keys=2 rowsProbe=4 rowsOut=4"),
                joinLines(lines));
    }

    @Test
    void aJoinOverACatalogWithoutNdvLogsItsFallbackAtInfo(@TempDir Path dir) throws Exception {
        execute(dir, TESTBED);
        Path catalog = dir.resolve("orders").resolve("catalog.json");
        Files.writeString(catalog, Files.readString(catalog).replaceAll(",\\s*\"ndv\"\\s*:\\s*\\d+", ""));

        List<String> lines = execute(dir, FOUR_TABLES, JoinMode.OPTIMIZED);

        assertTrue(lines.stream().anyMatch(line -> line.endsWith(",INFO,Estimator,table=orders column=o_custname"
                        + " ndv=unknown source=selinger partitions=2 missing=2")),
                lines.toString());
        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith("statement=SELECT")
                        && m.contains(" rowsOut=4 ")),
                messages(lines).toString());
    }

    @Test
    void aJoinSummaryLineNamesEveryTableAndItsVersion(@TempDir Path dir) throws Exception {
        List<String> lines = execute(dir, TESTBED + FOUR_TABLES);

        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=SELECT table=orders;customers;products;cities"
                        + " joinOrder=customers;cities;orders;products mode=optimized rowsOut=4"
                        + " partitionsRead=6 partitionsPruned=0 version=1;1;1;1 ")),
                messages(lines).toString());
    }

    @Test
    void createAndCopySummaryLinesCarryTheCommittedVersion(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, "");

        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=CREATE_TABLE table=trips columns=3 version=0 ")),
                messages(lines).toString());
        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=COPY table=trips rows=8 partitions=4 version=1 ")),
                messages(lines).toString());
    }

    @Test
    void theDeleteSummaryLineCarriesTheRewriteStatsAndTheVersion(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, "DELETE FROM trips WHERE distance = 95;");

        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=DELETE table=trips rowsDeleted=1 partitionsRewritten=1"
                        + " partitionsCarried=3 version=2 ")),
                messages(lines).toString());
    }

    @Test
    void theSelectSummaryLineTimesTheQueryWithoutTheOutput(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, LONG_TRIPS);

        String summary = messages(lines).stream()
                .filter(m -> m.startsWith("statement=SELECT"))
                .findFirst()
                .orElseThrow();

        long queryMs = valueOf(summary, "queryMs");
        long durationMs = valueOf(summary, "durationMs");
        assertTrue(queryMs >= 0 && queryMs <= durationMs, summary);
    }

    @Test
    void aSelectParsesTheCatalogOnceNoMatterHowManyPartitionsItReads(@TempDir Path dir)
            throws Exception {
        run(dir, "");

        List<String> lines = execute(dir, "SELECT * FROM trips WHERE distance > 0;");

        assertTrue(messages(lines).stream().anyMatch(m -> m.contains("partitionsRead=4")),
                messages(lines).toString());
        assertEquals(1, messages(lines).stream().filter(m -> m.startsWith("loaded table=trips")).count(),
                messages(lines).toString());
    }

    @Test
    void aConstantContainingACommaCannotBreakTheLineFormat(@TempDir Path dir) throws Exception {
        List<String> lines = run(dir, "SELECT * FROM trips WHERE city = 'Vejle,Odense';");

        for (String line : lines) {
            assertEquals(7, line.split(",", -1).length, line);
        }
        assertTrue(messages(lines).stream().anyMatch(m -> m.contains("const=Vejle_Odense")),
                messages(lines).toString());
    }

    @Test
    void aFailingStatementLeavesAnErrorLineForItsOwnStatementNumber(@TempDir Path dir)
            throws Exception {
        String sessionId = startSession();
        int status;
        try {
            status = Engine.run(new String[] {"-c", "SELECT * FROM nosuchtable"}, discard(), dir);
        } finally {
            MDC.clear();
        }

        assertEquals(1, status);

        List<String> errors = linesFor(sessionId).stream()
                .filter(line -> line.split(",", 7)[4].equals("ERROR"))
                .toList();

        assertEquals(1, errors.size(), linesFor(sessionId).toString());
        assertEquals("1", errors.get(0).split(",", 7)[2], errors.get(0));
        assertTrue(errors.get(0).contains("message=unknown table: nosuchtable"), errors.get(0));
    }

    @Test
    void aConflictLeavesOneErrorLineThenARetryThatCommits(@TempDir Path dir) throws Exception {
        String sessionId = startSession();
        try {
            StorageEngine engine = new StorageEngine(dir, 2);
            Executor loser = new Executor(engine, discard());
            Executor winner = new Executor(engine, discard());
            loser.run(SETUP);
            engine.beforeCommit = () -> {
                engine.beforeCommit = () -> { };
                winner.run("COPY trips FROM 'src/test/resources/trips.csv';");
            };

            loser.run("DELETE FROM trips WHERE city = 'Odense';");
        } finally {
            MDC.clear();
        }

        List<String> lines = linesFor(sessionId);
        List<String> errors = lines.stream()
                .filter(line -> line.split(",", 7)[4].equals("ERROR"))
                .toList();

        assertEquals(1, errors.size(), lines.toString());
        assertTrue(errors.get(0).endsWith(",ERROR,TableVersions,conflict table=trips base=1 current=2"),
                errors.get(0));
        assertTrue(lines.stream().anyMatch(line -> line.endsWith(
                        ",INFO,Executor,retry table=trips base=1 current=2")),
                lines.toString());
        assertTrue(messages(lines).stream().anyMatch(m -> m.startsWith(
                        "statement=DELETE table=trips rowsDeleted=2 partitionsRewritten=2"
                        + " partitionsCarried=6 version=3 ")),
                messages(lines).toString());
    }

    @Test
    void anUnknownCatalogFieldLeavesAnInfoLine(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("trips").resolve("catalog.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, TableCatalogTest.CATALOG_WITH_UNKNOWN_FIELDS);

        String sessionId = startSession();
        try {
            TableCatalog.load(file);
        } finally {
            MDC.clear();
        }

        List<String> lines = linesFor(sessionId);
        assertTrue(lines.stream().anyMatch(line -> line.endsWith(
                        ",INFO,TableCatalog,catalog unknown field=zonemap table=trips")),
                lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.endsWith(
                        ",INFO,TableCatalog,catalog unknown field=owner table=trips")),
                lines.toString());
    }

    @Test
    void anUnknownOptionLeavesOneErrorLineOutsideAnyStatement(@TempDir Path dir) throws Exception {
        List<String> errors = frontDoorErrors(dir, "-x", "whatever");

        assertEquals(1, errors.size(), errors.toString());
        assertEquals("0", errors.get(0).split(",", 7)[2], errors.get(0));
        assertTrue(errors.get(0).contains("message=unknown option: -x"), errors.get(0));
    }

    @Test
    void anUnreadableScriptLeavesOneErrorLine(@TempDir Path dir) throws Exception {
        List<String> errors = frontDoorErrors(dir, "-f", dir.resolve("missing.sql").toString());

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("message=cannot read script"), errors.get(0));
    }

    @Test
    void aMalformedPartitionSizeLeavesOneErrorLine(@TempDir Path dir) throws Exception {
        System.setProperty("engine.maxRowsPerPartition", "lots");
        List<String> errors;
        try {
            errors = frontDoorErrors(dir, "-c", "SELECT * FROM trips");
        } finally {
            System.clearProperty("engine.maxRowsPerPartition");
        }

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("message=engine.maxRowsPerPartition must be a whole number"),
                errors.get(0));
    }

    @Test
    void aNumberTooLargeForALongLeavesOneErrorLine(@TempDir Path dir) throws Exception {
        List<String> errors = frontDoorErrors(dir, "-c",
                "SELECT * FROM trips WHERE distance = 9223372036854775808");

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("failed line=1 col=37"), errors.get(0));
    }

    private static List<String> frontDoorErrors(Path dir, String... args) throws Exception {
        String sessionId = startSession();
        PrintStream originalErr = System.err;
        int status;
        try {
            System.setErr(discard());
            status = Engine.run(args, discard(), dir);
        } finally {
            System.setErr(originalErr);
            MDC.clear();
        }

        assertEquals(1, status);
        return linesFor(sessionId).stream()
                .filter(line -> line.split(",", 7)[4].equals("ERROR"))
                .toList();
    }

    private static List<String> run(Path dir, String sql) throws Exception {
        return execute(dir, SETUP + sql);
    }

    private static List<String> execute(Path dir, String sql) throws Exception {
        return execute(dir, sql, JoinMode.OPTIMIZED);
    }

    private static List<String> execute(Path dir, String sql, JoinMode mode) throws Exception {
        String sessionId = startSession();
        try {
            new Executor(new StorageEngine(dir, 2), discard(), mode).run(sql);
        } finally {
            MDC.clear();
        }
        return linesFor(sessionId);
    }

    private static String startSession() {
        String sessionId = UUID.randomUUID().toString();
        MDC.put("sessionId", sessionId);
        MDC.put("statementNumber", "0");
        return sessionId;
    }

    private static PrintStream discard() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    private static List<String> linesFor(String sessionId) throws Exception {
        return Files.readAllLines(Path.of("logs/engine.log")).stream()
                .filter(line -> line.contains(sessionId))
                .toList();
    }

    private static List<String> messages(List<String> lines) {
        return lines.stream().map(line -> line.split(",", 7)[6]).toList();
    }

    private static List<String> joinLines(List<String> lines) {
        return classLines(lines, "HashJoinOperator");
    }

    private static List<String> classLines(List<String> lines, String className) {
        return lines.stream()
                .filter(line -> line.split(",", 7)[5].equals(className))
                .map(line -> line.split(",", 7)[6])
                .toList();
    }

    private static long valueOf(String message, String key) {
        for (String pair : message.split(" ")) {
            if (pair.startsWith(key + "=")) {
                return Long.parseLong(pair.substring(key.length() + 1));
            }
        }
        throw new AssertionError("no " + key + " in " + message);
    }
}
