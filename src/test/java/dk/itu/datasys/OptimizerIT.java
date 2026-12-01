package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;

class OptimizerIT {

    private static final Path TESTBED = Path.of("src/test/resources/testbed/testbed.sql");

    private record Run(List<String> sortedRows, List<String> joins) { }

    static Stream<String> joinQueries() throws IOException {
        return statements().filter(OptimizerIT::isSelect).filter(query -> tableCount(query) >= 3);
    }

    @ParameterizedTest
    @MethodSource("joinQueries")
    void syntaxAndOptimizedReturnTheSameRowsWithDifferentPlans(String query, @TempDir Path dir) throws Exception {
        Run syntax = run(dir.resolve("syntax"), "syntax", query);
        Run optimized = run(dir.resolve("optimized"), "optimized", query);

        assertEquals(syntax.sortedRows(), optimized.sortedRows());
        assertNotEquals(syntax.joins(), optimized.joins());
        for (Run run : List.of(syntax, optimized)) {
            assertEquals(tableCount(query) - 1, run.joins().size(), run.joins().toString());
            for (String join : run.joins()) {
                assertTrue(join.matches(".* estRows=\\d+ .*") && join.matches(".* rowsOut=\\d+$"), join);
            }
        }
    }

    private static Run run(Path dir, String mode, String query) throws Exception {
        Files.createDirectories(dir);
        Path script = dir.resolve("script.sql");
        String setup = String.join(";\n", statements().filter(statement -> !isSelect(statement)).toList());
        Files.writeString(script, setup + ";\n" + query + ";\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String sessionId = UUID.randomUUID().toString();
        MDC.put("sessionId", sessionId);
        MDC.put("statementNumber", "0");
        int status;
        try {
            status = Engine.run(new String[] {"-j", mode, "-f", script.toString()},
                    new PrintStream(out, true, StandardCharsets.UTF_8), dir.resolve("data"));
        } finally {
            MDC.clear();
        }
        assertEquals(0, status, mode);

        List<String> joins = Files.readAllLines(Path.of("logs/engine.log")).stream()
                .filter(line -> line.contains(sessionId))
                .filter(line -> line.split(",", 7)[5].equals("HashJoinOperator"))
                .map(line -> line.split(",", 7)[6])
                .toList();
        return new Run(out.toString(StandardCharsets.UTF_8).lines().sorted().toList(), joins);
    }

    private static Stream<String> statements() throws IOException {
        return Arrays.stream(Files.readString(TESTBED).split(";"))
                .map(String::strip)
                .filter(statement -> !statement.isEmpty());
    }

    private static boolean isSelect(String statement) {
        return statement.startsWith("SELECT");
    }

    private static int tableCount(String query) {
        String from = query.substring(query.indexOf("FROM") + 4, query.indexOf("WHERE"));
        return from.split(",").length;
    }
}
