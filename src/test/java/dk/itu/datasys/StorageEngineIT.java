package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dk.itu.datasys.sql.Predicate;

class StorageEngineIT {

    private static final List<ColumnSpec> TRIPS = List.of(
            new ColumnSpec("city", ColumnType.STRING),
            new ColumnSpec("distance", ColumnType.LONG),
            new ColumnSpec("price", ColumnType.DOUBLE));

    @Test
    void schemaSurvivesRestart(@TempDir Path dir) {
        new StorageEngine(dir).createTable("trips", TRIPS);

        // A second engine on the same directory simulates a restart.
        StorageEngine restarted = new StorageEngine(dir);

        assertThrows(
                IllegalArgumentException.class,
                () -> restarted.createTable("trips", TRIPS),
                "a restarted engine should already know the table");

        TableCatalog onDisk = TableCatalog.load(dir.resolve("trips").resolve("catalog.json"));
        assertEquals("trips", onDisk.name());
        assertEquals(TRIPS, onDisk.columns());
        assertEquals(0, onDisk.version());
        assertTrue(onDisk.partitions().isEmpty());
    }

    @Test
    void createTableCommitsVersionZero(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);
        engine.createTable("trips", TRIPS);

        assertEquals(new Snapshot("trips", 0, List.of()), engine.snapshot("trips"));
    }

    @Test
    void aRestartedEngineContinuesFromTheStoredVersion(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir, 2);
        engine.createTable("trips", TRIPS);
        engine.copyFile("trips", "src/test/resources/trips.csv");

        Snapshot restarted = new StorageEngine(dir, 2).snapshot("trips");

        assertEquals(engine.snapshot("trips"), restarted);
        assertEquals(1, restarted.version());
    }

    @Test
    void duplicateTableIsRejected(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);
        engine.createTable("trips", TRIPS);

        assertThrows(
                IllegalArgumentException.class,
                () -> engine.createTable("trips", TRIPS));
    }

    @Test
    void emptyColumnListIsRejected(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);

        assertThrows(
                IllegalArgumentException.class,
                () -> engine.createTable("trips", List.of()));
    }

    @Test
    void repeatedColumnNamesAreRejected(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);

        assertThrows(
                IllegalArgumentException.class,
                () -> engine.createTable("trips", List.of(
                        new ColumnSpec("city", ColumnType.STRING),
                        new ColumnSpec("city", ColumnType.LONG))));
    }

    @Test
    void createTableWritesADataFileWithOnlyTheHeader(@TempDir Path dir) throws Exception {
        new StorageEngine(dir).createTable("trips", TRIPS);

        try (var entries = Files.list(dir.resolve("trips"))) {
            assertEquals(
                    List.of("catalog.json", "trips.data"),
                    entries.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertEquals(DataFile.HEADER_SIZE, Files.size(dir.resolve("trips").resolve("trips.data")));
        DataFile.open(dir.resolve("trips").resolve("trips.data")).close();
    }

    @Test
    void aTableWithoutADataFileGetsOneWhenLoaded(@TempDir Path dir) throws Exception {
        new StorageEngine(dir, 2).createTable("trips", TRIPS);
        Files.delete(dir.resolve("trips").resolve("trips.data"));

        StorageEngine restarted = new StorageEngine(dir, 2);
        restarted.copyFile("trips", "src/test/resources/trips.csv");

        assertEquals(8, restarted.snapshot("trips").partitions().stream()
                .mapToInt(partition -> restarted.readPartitionRows("trips", partition).size())
                .sum());
    }

    @Test
    void aDataFileCutShortBeforeItsHeaderGetsAFreshHeaderWhenLoaded(@TempDir Path dir)
            throws Exception {
        new StorageEngine(dir, 2).createTable("trips", TRIPS);
        Files.write(dir.resolve("trips").resolve("trips.data"), new byte[] {'A', 'G'});

        StorageEngine restarted = new StorageEngine(dir, 2);
        restarted.copyFile("trips", "src/test/resources/trips.csv");

        assertEquals(DataFile.HEADER_SIZE,
                restarted.snapshot("trips").partitions().get(0).chunks().get("city").offset());
        assertEquals(8, restarted.snapshot("trips").partitions().stream()
                .mapToInt(partition -> restarted.readPartitionRows("trips", partition).size())
                .sum());
    }

    @Test
    void aRestartedEngineAppendsAfterTheBytesAlreadyInTheFile(@TempDir Path dir) throws Exception {
        StorageEngine engine = new StorageEngine(dir, 2);
        engine.createTable("trips", TRIPS);
        engine.copyFile("trips", "src/test/resources/trips.csv");
        long sizeBefore = Files.size(dir.resolve("trips").resolve("trips.data"));

        StorageEngine restarted = new StorageEngine(dir, 2);
        restarted.copyFile("trips", "src/test/resources/trips_sorted.csv");

        List<PartitionMeta> partitions = restarted.snapshot("trips").partitions();
        assertEquals(sizeBefore, partitions.get(4).chunks().get("city").offset());
        assertEquals(16, partitions.stream()
                .mapToInt(partition -> restarted.readPartitionRows("trips", partition).size())
                .sum());
    }

    @Test
    void schemaReturnsTableColumns(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);
        engine.createTable("trips", TRIPS);

        assertEquals(TRIPS, engine.schema( "trips"));
    }

    @Test
    void schemaRejectsAnUnknownTable(@TempDir Path dir) {
        StorageEngine engine = new StorageEngine(dir);

        assertThrows(IllegalArgumentException.class, () -> engine.schema("non-existing"));
    }

    @Test
    void copyStoresTheExactNdvOfEachPartition(@TempDir Path dir) {
        StorageEngine engine = orders(dir);

        Map<String, ChunkMeta> chunks = engine.snapshot("orders").partitions().get(0).chunks();
        assertEquals(4L, chunks.get("o_orderkey").ndv());
        assertEquals(3L, chunks.get("o_custname").ndv());
        assertEquals(2L, chunks.get("o_prodname").ndv());
        assertEquals(2L, chunks.get("o_quantity").ndv());
    }

    @Test
    void deleteStoresTheNdvOfTheRewrittenPartition(@TempDir Path dir) {
        StorageEngine engine = orders(dir);

        engine.delete("orders", Optional.of(new Predicate("o_orderkey", Comparison.EQUALS, 101L)));

        List<PartitionMeta> partitions = engine.snapshot("orders").partitions();
        assertEquals(1, partitions.size());
        assertEquals(3, partitions.get(0).rowCount());
        assertEquals(2L, partitions.get(0).chunks().get("o_custname").ndv());
    }

    private static StorageEngine orders(Path dir) {
        StorageEngine engine = new StorageEngine(dir, 4);
        engine.createTable("orders", List.of(
                new ColumnSpec("o_orderkey", ColumnType.LONG),
                new ColumnSpec("o_custname", ColumnType.STRING),
                new ColumnSpec("o_prodname", ColumnType.STRING),
                new ColumnSpec("o_quantity", ColumnType.LONG)));
        engine.copyFile("orders", "src/test/resources/testbed/orders.csv");
        return engine;
    }
}
