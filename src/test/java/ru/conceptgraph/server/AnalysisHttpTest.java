package ru.conceptgraph.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnalysisHttpTest {
    private static final byte[] HTML = """
            <!doctype html><html><head><meta charset="utf-8"></head>
            <body><p>Александр Суворов изучал Москву. Для анализа использовали Java и Git.</p></body></html>
            """.getBytes(StandardCharsets.UTF_8);
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private ConfigurableApplicationContext context;
    private DataSource dataSource;
    private URI endpoint;

    @TempDir
    static Path uploads;

    @BeforeAll
    void start() throws Exception {
        String url = System.getenv("CG_SPRING_IT_URL");
        assumeTrue(url != null, "CG_SPRING_IT_URL is not set");
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/conceptgraph_spring01_it"));
        String user = System.getenv("CG_SPRING_IT_USER");
        String password = System.getenv("CG_SPRING_IT_PASSWORD");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT current_database(), host(inet_server_addr())")) {
            assertTrue(row.next());
            assertEquals("conceptgraph_spring01_it", row.getString(1));
            assertEquals("127.0.0.1", row.getString(2));
        }
        String schema = "it_" + UUID.randomUUID().toString().replace("-", "");
        context = ConceptGraphServer.application().run("--server.port=0",
                "--spring.datasource.url=" + url + "?currentSchema=" + schema,
                "--spring.datasource.username=" + user, "--spring.datasource.password=" + password,
                "--spring.flyway.default-schema=" + schema, "--conceptgraph.upload-directory=" + uploads,
                "--spring.servlet.multipart.location=" + uploads);
        assertEquals(1, context.getBeansOfType(DataSource.class).size());
        dataSource = context.getBean(DataSource.class);
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        endpoint = URI.create("http://127.0.0.1:" + port + "/api/analyses");
    }

    @AfterAll
    void stop() {
        if (context != null) context.close();
        http.close();
    }

    @Test
    void returnsAndPersistsGraph() throws Exception {
        var response = upload("../control.HTML", HTML);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode graph = json.readTree(response.body());
        var document = graph.path("document");
        String id = UUID.fromString(document.path("id").asText()).toString();
        assertEquals("control.HTML", document.path("name").asText());
        assertFalse(document.has("path"));
        var nodes = new HashSet<String>();
        graph.path("nodes").forEach(node -> assertTrue(nodes.add(node.path("id").asText())));
        assertTrue(nodes.size() > 1);
        assertFalse(graph.path("edges").isEmpty());
        graph.path("edges").forEach(edge -> {
            assertTrue(nodes.contains(edge.path("sourceId").asText()));
            assertTrue(nodes.contains(edge.path("targetId").asText()));
        });
        graph.path("occurrences").forEach(occurrence -> {
            assertEquals(id, occurrence.path("documentId").asText());
            assertTrue(nodes.contains(occurrence.path("nodeId").asText()));
        });
        try (var connection = dataSource.getConnection();
             var query = connection.prepareStatement("""
                     SELECT d.name, count(o.id) FROM documents d JOIN occurrences o ON o.document_id=d.id
                     WHERE d.path=? GROUP BY d.name
                     """)) {
            query.setString(1, "upload:" + id);
            try (var row = query.executeQuery()) {
                assertTrue(row.next());
                assertEquals("control.HTML", row.getString(1));
                assertEquals(graph.path("occurrences").size(), row.getInt(2));
            }
        }
        assertEquals(2, scalar("SELECT count(*) FROM flyway_schema_history WHERE version IN ('1','2') AND success"));
        assertEquals(0, scalar("SELECT count(*) FROM wiki_cache"));
        assertNull(ConnectionPool.getDataSource());
        assertUploadsRemoved();
    }

    @Test
    void rejectsInvalidUploadsAndCleansUp() throws Exception {
        assertEquals(400, upload("empty.pdf", new byte[0]).statusCode());
        assertEquals(415, upload("input.txt", HTML).statusCode());
        assertEquals(415, upload("spoof.pdf", HTML).statusCode());
        assertEquals(422, upload("broken.pdf", "%PDF-1.7\ntruncated".getBytes(StandardCharsets.US_ASCII))
                .statusCode());
        assertEquals(413, upload("big.html", new byte[5 * 1024 * 1024 + 128 * 1024]).statusCode());
        assertUploadsRemoved();
    }

    @Test
    void rollsBackGraphIfEdgeWriteFails() throws Exception {
        List<Integer> before = rowCounts();
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE graph_edges ADD CONSTRAINT test_reject_edge CHECK (weight < 0) NOT VALID");
            try {
                var response = upload("rollback.html", HTML);
                assertEquals(503, response.statusCode(), response.body());
                assertFalse(response.body().contains("test_reject_edge"));
                assertEquals(before, rowCounts());
                assertNull(ConnectionPool.getDataSource());
                assertUploadsRemoved();
            } finally {
                statement.execute("ALTER TABLE graph_edges DROP CONSTRAINT test_reject_edge");
            }
        }
    }

    private HttpResponse<String> upload(String filename, byte[] contents) throws Exception {
        String boundary = UUID.randomUUID().toString();
        byte[] start = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArrays(List.of(start, contents, end))).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private List<Integer> rowCounts() throws Exception {
        return List.of(scalar("SELECT count(*) FROM documents"), scalar("SELECT count(*) FROM concepts"),
                scalar("SELECT count(*) FROM occurrences"), scalar("SELECT count(*) FROM graph_edges"));
    }

    private int scalar(String sql) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            assertTrue(row.next());
            return row.getInt(1);
        }
    }

    private void assertUploadsRemoved() throws Exception {
        try (var entries = Files.list(uploads)) {
            assertEquals(0, entries.count());
        }
    }
}
