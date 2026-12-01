package dk.itu.datasys;

import static dk.itu.datasys.StorageEngine.field;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class Estimator {

    private static final Logger LOGGER = LoggerFactory.getLogger(Estimator.class);

    static final double RANGE_SELECTIVITY = 1.0 / 3;
    static final long UNKNOWN_NDV_DIVISOR = 10;

    record ColumnNdv(OptionalLong ndv, String source, int partitions, int missing) { }

    static long rounded(double estimate) {
        return estimate <= 0 ? 0 : Math.max(1, Math.round(estimate));
    }

    static long scan(List<PartitionMeta> partitions) {
        return partitions.stream().mapToLong(PartitionMeta::rowCount).sum();
    }

    static double selectivity(Comparison comparison, OptionalLong ndv) {
        if (comparison != Comparison.EQUALS) {
            return RANGE_SELECTIVITY;
        }
        return 1.0 / Math.max(ndv.orElse(UNKNOWN_NDV_DIVISOR), 1);
    }

    static long filter(long rows, List<Double> selectivities) {
        double estimate = rows;
        for (double selectivity : selectivities) {
            estimate *= selectivity;
        }
        return rounded(estimate);
    }

    static long join(long leftRows, long rightRows, OptionalLong leftNdv, OptionalLong rightNdv) {
        if (leftRows == 0 || rightRows == 0) {
            return 0;
        }
        long divisor = leftNdv.isEmpty() && rightNdv.isEmpty()
                ? UNKNOWN_NDV_DIVISOR
                : Math.max(Math.max(leftNdv.orElse(1), rightNdv.orElse(1)), 1);
        return rounded((double) leftRows * rightRows / divisor);
    }

    static OptionalLong capped(OptionalLong ndv, long rows) {
        return ndv.isPresent() ? OptionalLong.of(Math.min(ndv.getAsLong(), rows)) : ndv;
    }

    static ColumnNdv columnNdv(String table, ColumnSpec column, List<PartitionMeta> partitions) {
        List<Long> ndvs = partitions.stream()
                .map(partition -> partition.chunks().get(column.name()).ndv())
                .toList();
        int missing = (int) ndvs.stream().filter(Objects::isNull).count();
        ColumnNdv result = resolve(column, partitions, ndvs, missing);

        String ndv = result.ndv().isPresent() ? String.valueOf(result.ndv().getAsLong()) : "unknown";
        String message = "table={} column={} ndv={} source={} partitions={} missing={}";
        if (result.source().equals("catalog")) {
            LOGGER.debug(message, field(table), field(column.name()), ndv, result.source(),
                    result.partitions(), result.missing());
        } else {
            LOGGER.info(message, field(table), field(column.name()), ndv, result.source(),
                    result.partitions(), result.missing());
        }
        return result;
    }

    private static ColumnNdv resolve(ColumnSpec column, List<PartitionMeta> partitions, List<Long> ndvs,
            int missing) {
        if (partitions.isEmpty()) {
            return new ColumnNdv(OptionalLong.of(0), "catalog", 0, 0);
        }
        OptionalLong known = Summaries.tableNdv(ndvs);
        if (known.isPresent()) {
            return new ColumnNdv(known, "catalog", partitions.size(), missing);
        }
        if (column.type() == ColumnType.LONG) {
            return new ColumnNdv(OptionalLong.of(rangeNdv(column, partitions)), "range",
                    partitions.size(), missing);
        }
        return new ColumnNdv(OptionalLong.empty(), "selinger", partitions.size(), missing);
    }

    private static long rangeNdv(ColumnSpec column, List<PartitionMeta> partitions) {
        long rows = scan(partitions);
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (PartitionMeta partition : partitions) {
            MinMax range = Summaries.of(partition, column);
            min = Math.min(min, (Long) range.min());
            max = Math.max(max, (Long) range.max());
        }
        try {
            return Math.min(rows, Math.addExact(Math.subtractExact(max, min), 1));
        } catch (ArithmeticException overflow) {
            return rows;
        }
    }

    private Estimator() {
    }
}
