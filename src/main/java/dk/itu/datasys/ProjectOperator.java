package dk.itu.datasys;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ProjectOperator implements Operator {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProjectOperator.class);

    private final Operator child;
    private final int[] columns;
    private int rowsOut;

    ProjectOperator(Operator child, int[] columns) {
        this.child = child;
        this.columns = columns.clone();
    }

    @Override
    public void open() {
        rowsOut = 0;
        child.open();
    }

    @Override
    public Object[] next() {
        Object[] row = child.next();
        if (row == null) {
            return null;
        }
        Object[] out = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            out[i] = row[columns[i]];
        }
        rowsOut++;
        return out;
    }

    @Override
    public void close() {
        child.close();
        LOGGER.debug("columns={} rowsOut={}", columns.length, rowsOut);
    }
}
