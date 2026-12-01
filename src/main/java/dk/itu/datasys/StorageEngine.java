package dk.itu.datasys;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dk.itu.datasys.sql.Predicate;

public final class StorageEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(StorageEngine.class);

    private static final int DEFAULT_MAX_ROWS_PER_PARTITION = 1024;

    private final Path dataDirectory;
    private final int maxRowsPerPartition;
    private final Map<String, TableVersions> tables = new ConcurrentHashMap<>();

    Runnable beforeCommit = () -> { };
    Runnable afterReserve = () -> { };

    public StorageEngine(Path dataDirectory) {
        this(dataDirectory, DEFAULT_MAX_ROWS_PER_PARTITION);
    }

    public StorageEngine(Path dataDirectory, int maxRowsPerPartition) {
        if (maxRowsPerPartition <= 0) {
            throw new IllegalArgumentException(
                    "maxRowsPerPartition must be positive but was " + maxRowsPerPartition);
        }
        this.dataDirectory = dataDirectory;
        this.maxRowsPerPartition = maxRowsPerPartition;
        LoggingContext.initialise();
    }

    private Path tableDirectory(String tableName) {
        return dataDirectory.resolve(tableName);
    }

    private Path catalogFile(String tableName) {
        return tableDirectory(tableName).resolve("catalog.json");
    }

    private TableVersions requireTable(String tableName) {
        TableVersions cached = tables.get(tableName);
        if (cached != null) {
            return cached;
        }
        if (!Files.exists(catalogFile(tableName))) {
            throw new IllegalArgumentException("unknown table: " + tableName);
        }
        return tables.computeIfAbsent(tableName,
                name -> TableVersions.from(TableCatalog.load(catalogFile(name)), dataEnd(name)));
    }

    private Path dataFile(String tableName) {
        return tableDirectory(tableName).resolve(tableName + ".data");
    }

    private long dataEnd(String tableName) {
        Path file = dataFile(tableName);
        try {
            if (Files.notExists(file) || Files.size(file) < DataFile.HEADER_SIZE) {
                writeHeader(file);
            }
            return Files.size(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeHeader(Path file) {
        ByteBuffer header = ValueCodec.allocate(DataFile.HEADER_SIZE);
        DataFile.writeHeader(header);
        writeAndForce(file, header.array());
    }

    static void writeAndForce(Path file, byte[] bytes) {
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private int commit(TableVersions table, int base, List<PartitionMeta> partitions) {
        beforeCommit.run();
        return table.commit(base, partitions,
                (committed, version) -> saveNewest(table, version, committed));
    }

    private static Snapshot pin(TableVersions table) {
        Snapshot base = table.snapshot();
        LOGGER.debug("pinned table={} base={}", field(table.name()), base.version());
        return base;
    }

    private void saveNewest(TableVersions table, int version, List<PartitionMeta> partitions) {
        TableCatalog.save(new TableCatalog(table.name(), table.columns(), version, partitions),
                catalogFile(table.name()));
    }

    public <T> T withTableLock(String tableName, Supplier<T> work) {
        return requireTable(tableName).locked(work);
    }

    boolean holdsTableLock(String tableName) {
        return requireTable(tableName).lockedByCurrentThread();
    }

    Snapshot snapshot(String tableName) {
        return requireTable(tableName).snapshot();
    }

    public List<ColumnSpec> schema(String tableName) {
        return requireTable(tableName).columns();
    }

    public void createTable(String tableName, List<ColumnSpec> columns) {
        LoggingContext.initialise();
        long startedAt = System.nanoTime();

        if (columns.isEmpty()) {
            throw new IllegalArgumentException("table " + tableName + " needs at least one column");
        }

        Set<String> seen = new HashSet<>();
        for (ColumnSpec column : columns) {
            if (!seen.add(column.name())) {
                throw new IllegalArgumentException("duplicate column name: " + column.name());
            }
        }

        if (Files.exists(catalogFile(tableName))) {
            throw new IllegalArgumentException("table already exists: " + tableName);
        }
        try {
            Files.createDirectories(tableDirectory(tableName));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        writeHeader(dataFile(tableName));
        TableVersions table = new TableVersions(tableName, columns, 0, List.of(), DataFile.HEADER_SIZE);
        saveNewest(table, 0, List.of());
        tables.put(tableName, table);

        LOGGER.debug("table={} columns={} durationMs={}",
                field(tableName), columns.size(), millisSince(startedAt));
    }

    public CopyResult copyFile(String tableName, String csvFilePath) {
        LoggingContext.initialise();
        long startedAt = System.nanoTime();
        TableVersions table = requireTable(tableName);
        Snapshot base = pin(table);

        List<Object[]> rows = readCsv(csvFilePath, table.columns());
        List<PartitionMeta> partitions = rows.isEmpty()
                ? List.of()
                : appendPartitions(table, rows);

        List<PartitionMeta> next = new ArrayList<>(base.partitions());
        next.addAll(partitions);
        int version = commit(table, base.version(), next);

        LOGGER.debug("table={} file={} rows={} maxRowsPerPartition={} partitions={} durationMs={}",
                field(tableName), field(Path.of(csvFilePath).getFileName()),
                rows.size(), maxRowsPerPartition, partitions.size(), millisSince(startedAt));
        return new CopyResult(rows.size(), partitions.size(), version);
    }

    public DeleteResult delete(String tableName, Optional<Predicate> where) {
        LoggingContext.initialise();
        long startedAt = System.nanoTime();
        TableVersions table = requireTable(tableName);
        List<ColumnSpec> columns = table.columns();
        Snapshot base = pin(table);

        Optional<ColumnPredicate> predicate = where.map(p -> ColumnPredicate.of(columns, p));
        Set<PartitionMeta> rewriteSet = new HashSet<>(predicate
                .map(p -> Pruner.partitionsThatMayMatch(base, columns, p))
                .orElse(base.partitions()));

        List<PartitionMeta> next = new ArrayList<>();
        int rowsDeleted = 0;
        int rewritten = 0;
        for (PartitionMeta partition : base.partitions()) {
            if (!rewriteSet.contains(partition)) {
                next.add(partition);
                continue;
            }
            List<Object[]> rows = readPartitionRows(tableName, partition);
            List<Object[]> survivors = rows.stream()
                    .filter(row -> predicate.isPresent() && !predicate.get().matches(row))
                    .toList();
            if (survivors.size() == rows.size()) {
                next.add(partition);
                continue;
            }
            rowsDeleted += rows.size() - survivors.size();
            rewritten++;
            if (!survivors.isEmpty()) {
                next.addAll(appendPartitions(table, survivors));
            }
        }
        int carried = base.partitions().size() - rewritten;

        if (rowsDeleted == 0) {
            return new DeleteResult(0, 0, carried, base.version());
        }
        int version = commit(table, base.version(), next);

        LOGGER.debug("table={} rowsDeleted={} partitionsRewritten={} partitionsCarried={} durationMs={}",
                field(tableName), rowsDeleted, rewritten, carried, millisSince(startedAt));
        return new DeleteResult(rowsDeleted, rewritten, carried, version);
    }

    private static List<Object[]> readCsv (String csvFilePath, List<ColumnSpec> columns) {
        List<Object[]> rows = new ArrayList<>();

        try (BufferedReader reader = Files.newBufferedReader(Path.of(csvFilePath))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                rows.add(CsvParser.parseLine(columns, line, csvFilePath, lineNumber));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return rows;
    }

    private List<PartitionMeta> appendPartitions(TableVersions table, List<Object[]> rows) {
        List<ColumnSpec> columns = table.columns();
        int totalSize = 0;
        for (Object[] row : rows) {
            for (int c = 0; c < columns.size(); c++) {
                totalSize += ValueCodec.encodedSize(columns.get(c).type(), row[c]);
            }
        }

        long offset = table.reserve(totalSize);
        afterReserve.run();

        Path file = dataFile(table.name());
        ByteBuffer buffer = ValueCodec.allocate(totalSize);
        List<PartitionMeta> partitions = encodePartitions(
                table.name(), columns, rows, buffer, offset, file.getFileName().toString());

        buffer.flip();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            while (buffer.hasRemaining()) {
                channel.write(buffer, offset + buffer.position());
            }
            channel.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return partitions;
    }

    private List<PartitionMeta> encodePartitions(String tableName, List<ColumnSpec> columns,
            List<Object[]> rows, ByteBuffer buffer, long offset, String dataFileName) {
        List<PartitionMeta> partitions = new ArrayList<>();
        int partitionIndex = 0;

        for (int start = 0; start < rows.size(); start += maxRowsPerPartition) {
            int end = Math.min(start + maxRowsPerPartition, rows.size());
            List<Object[]> partitionRows = rows.subList(start, end);

            Map<String, ChunkMeta> chunks = new LinkedHashMap<>();
            int partitionStart = buffer.position();

            for (int c = 0; c < columns.size(); c++) {
                ColumnSpec column = columns.get(c);

                List<Object> values = new ArrayList<>();
                for (Object[] row : partitionRows) {
                    values.add(row[c]);
                }

                int position = buffer.position();
                for (Object value : values) {
                    ValueCodec.write(buffer, column.type(), value);
                }
                int length = buffer.position() - position;

                MinMax minMax = Summaries.compute(column.type(), values);
                long ndv = Summaries.ndv(values);
                chunks.put(column.name(), new ChunkMeta(
                        offset + position, length,
                        String.valueOf(minMax.min()),
                        String.valueOf(minMax.max()),
                        ndv));

                LOGGER.debug("table={} partition={} column={} min={} max={} rows={} ndv={}",
                        field(tableName), partitionIndex, field(column.name()),
                        field(minMax.min()), field(minMax.max()), values.size(), ndv);
            }

            LOGGER.debug("table={} partition={} offset={} length={} rows={}",
                    field(tableName), partitionIndex, offset + partitionStart,
                    buffer.position() - partitionStart, partitionRows.size());

            partitions.add(new PartitionMeta(dataFileName, partitionRows.size(), chunks));
            partitionIndex++;
        }
        return partitions;
    }

    public List<Object[]> readPartitionRows(String tableName, PartitionMeta partition) {
        List<ColumnSpec> columns = requireTable(tableName).columns();

        int rowCount = partition.rowCount();

        DataFile data = DataFile.open(tableDirectory(tableName).resolve(partition.file()));

        try {
            List<List<Object>> chunks = new ArrayList<>(columns.size());

            for(ColumnSpec column : columns) {
                chunks.add(data.readChunk(partition.chunks().get(column.name()), column.type(), rowCount));
            }
            List<Object[]> rows = new ArrayList<>(rowCount);
            for (int row = 0; row < rowCount; row++) {
                Object[] values = new Object[columns.size()];
                for (int c = 0; c < columns.size(); c++) {
                    values[c] = chunks.get(c).get(row);
                }
                rows.add(values);
            }
            return rows;
        } finally {
            data.close();
        }
    }

    public int partitionCount(String tableName) {
        return snapshot(tableName).partitions().size();
    }

    static int columnIndex(List<ColumnSpec> columns, String columnName) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(columnName)) {
                return i;
            }
        }
        throw new IllegalArgumentException("unknown column: " + columnName);
    }

    static long millisSince(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000;
    }

    static String field(Object value) {
        return String.valueOf(value).replace(',', '_');
    }
}
