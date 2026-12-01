package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

class EstimatorTest {

    private static final ColumnSpec NAME = new ColumnSpec("c_name", ColumnType.STRING);
    private static final ColumnSpec QUANTITY = new ColumnSpec("o_quantity", ColumnType.LONG);

    private static double equality(long ndv) {
        return Estimator.selectivity(Comparison.EQUALS, OptionalLong.of(ndv));
    }

    private static PartitionMeta partition(int rows, ColumnSpec column, String min, String max, Long ndv) {
        return new PartitionMeta("t.data", rows, Map.of(column.name(), new ChunkMeta(0L, 0, min, max, ndv)));
    }

    @Test
    void anEqualityFilterKeepsRowsOverNdv() {
        assertEquals(2, Estimator.filter(7, List.of(equality(3))));
    }

    @Test
    void aRangeFilterKeepsAThird() {
        assertEquals(2, Estimator.filter(7,
                List.of(Estimator.selectivity(Comparison.GREATER_THAN, OptionalLong.of(3)))));
        assertEquals(2, Estimator.filter(7,
                List.of(Estimator.selectivity(Comparison.LESS_THAN, OptionalLong.empty()))));
    }

    @Test
    void severalFiltersMultiply() {
        assertEquals(1, Estimator.filter(7, List.of(equality(3), equality(2))));
    }

    @Test
    void aNonEmptyEstimateIsNeverZero() {
        assertEquals(1, Estimator.filter(2, List.of(equality(3))));
        assertEquals(0, Estimator.rounded(0.0));
        assertEquals(0, Estimator.filter(0, List.of(equality(3))));
    }

    @Test
    void anUnknownEqualityKeepsATenth() {
        assertEquals(10, Estimator.filter(100,
                List.of(Estimator.selectivity(Comparison.EQUALS, OptionalLong.empty()))));
    }

    @Test
    void aForeignKeyJoinEstimatesOneRowPerForeignKey() {
        assertEquals(7, Estimator.join(7, 4, OptionalLong.of(4), OptionalLong.of(4)));
    }

    @Test
    void aJoinDividesByTheLargerNdv() {
        assertEquals(2, Estimator.join(2, 4, OptionalLong.of(2), OptionalLong.of(4)));
        assertEquals(1504, Estimator.join(100_000, 10, OptionalLong.of(665), OptionalLong.of(10)));
        assertEquals(226_165, Estimator.join(1504, 100_000, OptionalLong.of(665), OptionalLong.of(665)));
    }

    @Test
    void aJoinWithOneUnknownNdvDividesByTheKnownOne() {
        assertEquals(100, Estimator.join(100, 10, OptionalLong.empty(), OptionalLong.of(10)));
    }

    @Test
    void aJoinWithNoKnownNdvDividesByTen() {
        assertEquals(100, Estimator.join(100, 10, OptionalLong.empty(), OptionalLong.empty()));
    }

    @Test
    void aJoinWithAnEmptySideIsEmpty() {
        assertEquals(0, Estimator.join(0, 5, OptionalLong.of(1), OptionalLong.of(1)));
        assertEquals(0, Estimator.join(5, 0, OptionalLong.of(0), OptionalLong.of(0)));
    }

    @Test
    void aBaseTableIsTheRowsOfItsSurvivingPartitions() {
        assertEquals(7, Estimator.scan(List.of(
                partition(4, NAME, "Anna", "Dan", 4L),
                partition(3, NAME, "Anna", "Bob", 2L))));
        assertEquals(0, Estimator.scan(List.of()));
    }

    @Test
    void cappedKeepsNdvAtMostTheRows() {
        assertEquals(OptionalLong.of(2), Estimator.capped(OptionalLong.of(4), 2));
        assertEquals(OptionalLong.of(4), Estimator.capped(OptionalLong.of(4), 7));
        assertEquals(OptionalLong.empty(), Estimator.capped(OptionalLong.empty(), 2));
    }

    @Test
    void columnNdvTakesTheLargestPartitionNdv() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(3), "catalog", 2, 0),
                Estimator.columnNdv("customers", NAME, List.of(
                        partition(2, NAME, "Anna", "Bob", 2L),
                        partition(3, NAME, "Anna", "Dan", 3L))));
    }

    @Test
    void columnNdvCountsPartitionsWithoutAnNdv() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(3), "catalog", 2, 1),
                Estimator.columnNdv("customers", NAME, List.of(
                        partition(3, NAME, "Anna", "Dan", 3L),
                        partition(2, NAME, "Anna", "Bob", null))));
    }

    @Test
    void aLongColumnWithoutNdvFallsBackToItsRange() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(3), "range", 1, 1),
                Estimator.columnNdv("orders", QUANTITY, List.of(partition(7, QUANTITY, "1", "3", null))));
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(7), "range", 1, 1),
                Estimator.columnNdv("orders", QUANTITY, List.of(partition(7, QUANTITY, "1", "1000", null))));
    }

    @Test
    void aLongRangeMergesTheMinAndMaxOfEveryPartition() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(5), "range", 2, 2),
                Estimator.columnNdv("orders", QUANTITY, List.of(
                        partition(7, QUANTITY, "3", "5", null),
                        partition(7, QUANTITY, "1", "2", null))));
    }

    @Test
    void aFullLongRangeDoesNotOverflow() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(5), "range", 1, 1),
                Estimator.columnNdv("orders", QUANTITY, List.of(partition(5, QUANTITY,
                        String.valueOf(Long.MIN_VALUE), String.valueOf(Long.MAX_VALUE), null))));
    }

    @Test
    void aStringColumnWithoutNdvIsUnknown() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.empty(), "selinger", 1, 1),
                Estimator.columnNdv("customers", NAME, List.of(partition(4, NAME, "Anna", "Dan", null))));
    }

    @Test
    void anEmptyTableHasNdvZero() {
        assertEquals(new Estimator.ColumnNdv(OptionalLong.of(0), "catalog", 0, 0),
                Estimator.columnNdv("customers", NAME, List.of()));
    }
}
