package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TableCatalogTest {

    @Test
    void savesAndLoadsSchema(@TempDir Path dir) {
        TableCatalog catalog = new TableCatalog(
                "trips",
                List.of(new ColumnSpec("city", ColumnType.STRING),
                        new ColumnSpec("distance", ColumnType.LONG)),
                0,
                List.of());

        Path file = dir.resolve("catalog.json");
        TableCatalog.save(catalog, file);

        assertEquals(catalog, TableCatalog.load(file));
    }

    @Test
    void savesAndLoadsPartitionSummaries(@TempDir Path dir) {
        TableCatalog catalog = new TableCatalog(
                "trips",
                List.of(new ColumnSpec("distance", ColumnType.LONG)),
                3,
                List.of(new PartitionMeta(
                        "trips.data",
                        2,
                        Map.of("distance", new ChunkMeta(0L, 16, "12", "31", 2L)))));

        Path file = dir.resolve("catalog.json");
        TableCatalog.save(catalog, file);

        assertEquals(catalog, TableCatalog.load(file));
    }

    static final String V0_10_CATALOG = """
            {"name":"trips","columns":[{"name":"distance","type":"LONG"}],"version":3,
             "partitions":[{"file":"trips.data","rowCount":2,
             "chunks":{"distance":{"offset":0,"length":16,"min":"12","max":"31"}}}]}
            """;

    static final String CATALOG_WITH_UNKNOWN_FIELDS = """
            {"name":"trips","owner":"x","columns":[{"name":"distance","type":"LONG"}],"version":3,
             "partitions":[{"file":"trips.data","rowCount":2,
             "chunks":{"distance":{"offset":0,"length":16,"min":"12","max":"31","zonemap":[1,2]}}}]}
            """;

    private static final TableCatalog V0_10_EXPECTED = new TableCatalog(
            "trips",
            List.of(new ColumnSpec("distance", ColumnType.LONG)),
            3,
            List.of(new PartitionMeta("trips.data", 2,
                    Map.of("distance", new ChunkMeta(0L, 16, "12", "31", null)))));

    @Test
    void loadsACatalogWrittenBeforeNdvExisted(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("catalog.json");
        Files.writeString(file, V0_10_CATALOG);

        TableCatalog loaded = TableCatalog.load(file);

        assertNull(loaded.partitions().get(0).chunks().get("distance").ndv());
        assertEquals(V0_10_EXPECTED, loaded);
    }

    @Test
    void loadsACatalogWithAFieldItDoesNotKnow(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("catalog.json");
        Files.writeString(file, CATALOG_WITH_UNKNOWN_FIELDS);

        assertEquals(V0_10_EXPECTED, TableCatalog.load(file));
    }
}
