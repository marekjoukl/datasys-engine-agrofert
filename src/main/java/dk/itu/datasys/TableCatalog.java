package dk.itu.datasys;

import static dk.itu.datasys.StorageEngine.field;
import static dk.itu.datasys.StorageEngine.millisSince;
import static dk.itu.datasys.StorageEngine.writeAndForce;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;

record TableCatalog(String name, List<ColumnSpec> columns, int version, List<PartitionMeta> partitions) {
    private static final Logger LOGGER = LoggerFactory.getLogger(TableCatalog.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static void save(TableCatalog catalog, Path file) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            writeAndForce(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(catalog));
            try {
                Files.move(tmp, file,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static TableCatalog load (Path file) {
        long startedAt = System.nanoTime();
        try {
            TableCatalog catalog = MAPPER.readerFor(TableCatalog.class)
                    .withHandler(unknownFieldLogger(String.valueOf(file.getParent().getFileName())))
                    .readValue(file.toFile());
            LOGGER.debug("loaded table={} partitions={} durationMs={}",
                    field(catalog.name()), catalog.partitions().size(), millisSince(startedAt));
            return catalog;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static DeserializationProblemHandler unknownFieldLogger(String tableName) {
        return new DeserializationProblemHandler() {
            @Override
            public boolean handleUnknownProperty(DeserializationContext context, JsonParser parser,
                    JsonDeserializer<?> deserializer, Object beanOrClass, String propertyName)
                    throws IOException {
                LOGGER.info("catalog unknown field={} table={}", field(propertyName), field(tableName));
                parser.skipChildren();
                return true;
            }
        };
    }
 }
