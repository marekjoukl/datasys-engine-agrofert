package dk.itu.datasys;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

final class Summaries {
    
    @SuppressWarnings("unchecked")
    static int compare(Object a, Object b) {
        return ((Comparable<Object>) a).compareTo(b);
    }

    static MinMax compute (ColumnType type, List<Object> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("cannot summarize an empty column chunk");
        }
        Object min = values.get(0);
        Object max = values.get(0);

        for (Object value : values) {
            if (compare(value, min) < 0) {
                min = value;
            }
            if (compare(value, max) > 0) {
                max = value;
            }
        }
        return new MinMax(min, max);
    }

    static long ndv(List<Object> values) {
        return new HashSet<>(values).size();
    }

    static OptionalLong tableNdv(List<Long> partitionNdvs) {
        return partitionNdvs.stream()
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue)
                .max();
    }

    static MinMax of(PartitionMeta partition, ColumnSpec column) {
        ChunkMeta chunk = partition.chunks().get(column.name());
        return parse(column.type(), chunk.min(), chunk.max());
    }

    static MinMax parse(ColumnType type, String min, String max) {
        return new MinMax(
                CsvParser.parseValue(type, min),
                CsvParser.parseValue(type, max));
    }

}
