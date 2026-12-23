package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.core.preloader.SystemPreloader;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit run only, against a dedicated local test database. */
class PostgresIT {
    @TempDir Path temp;

    @BeforeAll static void start() {
        assertTrue(System.getProperty("conceptgraph.testDatabase", "").matches("conceptgraph_stab_test_[a-z0-9_]+"));
        SystemPreloader.checkReadiness();
    }

    @AfterAll static void stop() {
        ConnectionPool.shutdown();
    }

    private static long count(String sql, Path path) throws Exception {
        try (var connection = ConnectionPool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setString(1, path.toString());
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static ConceptGraphPipeline.Result analyze(Path file) {
        return new AnalysisService().analyze(List.of(file.toFile()), false, AnalysisTest.QUIET);
    }

    @Test void repeatThenChange() throws Exception {
        var path = Files.writeString(temp.resolve("repeat.txt"), "Java Git");
        var other = Files.writeString(temp.resolve("other.txt"), "Java Git");
        String occurrences = "SELECT count(*) FROM occurrences o JOIN documents d ON d.id=o.document_id WHERE d.path=?";
        for (var file : List.of(path, path, other)) {
            assertTrue(analyze(file).savedToDb());
            assertEquals(2, count(occurrences, file));
        }
        Files.writeString(path, "Java");
        assertTrue(analyze(path).savedToDb());
        assertEquals(1, count(occurrences, path));
        assertEquals(2, count(occurrences, other));
        assertEquals(4, count("SELECT size FROM documents WHERE path=?", path));
    }

    @Test void repeatedUpdateRollsBackExistingPositions() throws Exception {
        var path = Files.writeString(temp.resolve("existing.txt"), "Java Git");
        assertTrue(analyze(path).savedToDb());
        Files.writeString(path, "A".repeat(300));
        var result = analyze(path);
        assertFalse(result.savedToDb());
        assertEquals(2, count("SELECT count(*) FROM occurrences o JOIN documents d ON d.id=o.document_id WHERE d.path=?", path));
        assertEquals(8, count("SELECT size FROM documents WHERE path=?", path));
    }

    @Test void concurrentAnalysisOfOnePath() throws Exception {
        var path = Files.writeString(temp.resolve("shared.txt"), "Java Git");
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> analyze(path));
            var b = executor.submit(() -> analyze(path));
            var left = a.get(30, java.util.concurrent.TimeUnit.SECONDS);
            var right = b.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(left.savedToDb() && right.savedToDb());
            assertEquals(left.mentions(), right.mentions());
            assertEquals(left.edges(), right.edges());
        }
        assertEquals(2, count("SELECT count(*) FROM occurrences o JOIN documents d ON d.id=o.document_id WHERE d.path=?", path));
    }

    @Test void occurrenceFailure() throws Exception { failWrite("occurrences"); }
    @Test void edgeFailure() throws Exception { failWrite("graph_edges"); }

    private void failWrite(String table) throws Exception {
        var path = Files.writeString(temp.resolve(table + ".txt"), "Java Git");
        var pool = ConnectionPool.getDataSource();
        assertTrue(pool.getMaximumPoolSize() >= 2, "Для проверки блокировки нужны два соединения");
        List<Connection> sessions = new ArrayList<>();
        try (var blocker = ConnectionPool.getConnection(); var lock = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            try {
                for (int n = 1; n < pool.getMaximumPoolSize(); n++) {
                    var c = pool.getConnection();
                    sessions.add(c);
                    try (var statement = c.createStatement()) {
                        statement.execute("SET lock_timeout = '250ms'");
                    }
                }
                for (var c : sessions) c.close();
                lock.execute("LOCK TABLE " + table + " IN SHARE MODE");
                var result = analyze(path);
                assertFalse(result.errors().isEmpty());
                assertFalse(result.savedToDb());
                assertEquals(1, result.edges().size());
                assertEquals(0, count("SELECT count(*) FROM documents WHERE path=?", path));
            } finally {
                blocker.rollback();
                for (var c : sessions) c.close();
                pool.getHikariPoolMXBean().softEvictConnections();
            }
        }
    }
}
