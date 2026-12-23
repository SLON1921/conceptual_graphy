package ru.conceptgraph.modules.aiandnlp.service.ollama;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import ru.conceptgraph.modules.aiandnlp.service.*;
import ru.conceptgraph.core.errors.AppExceptionHandler;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class OllamaResponseTest {
    private final ConceptGraphPipeline.Result input = new ConceptGraphPipeline(new OpenNlpEngine(),
            new AppExceptionHandler(), ignored -> {}).process("a", "a", 8, "Java Git");
    private final SemanticGraphEngine.Progress quiet = new SemanticGraphEngine.Progress() {
        public void log(String s) {}
        public void chunkDone(int i, int total) {}
    };

    @Test void responsesAndCancellation() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var responses = new LinkedBlockingQueue<String>();
        var started = new CountDownLatch(1);
        server.createContext("/api/generate", exchange -> {
            try (exchange) {
                String answer = responses.remove();
                if (answer.equals("wait")) {
                    started.countDown();
                    try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    answer = "{\"links\":[[1,2]]}";
                }
                var body = new com.google.gson.JsonObject();
                body.addProperty("response", answer);
                byte[] bytes = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
        try {
            for (String invalid : new String[]{"", "bad", "{}", "{\"links\":[[1.1,2]]}", "{\"links\":[[1,2,\"bad\"]]}", "{\"links\":[]}", "{\"links\":[[1,99]]}"}) {
                responses.add(invalid);
                var engine = new SemanticGraphEngine(url, "test", Duration.ofSeconds(2));
                assertThrows(IllegalStateException.class, () -> engine.build(input, quiet));
            }
            responses.add("{\"links\":[[1,2,0.2],[2,1,0.8],[1,1],[9,1]]}");
            var engine = new SemanticGraphEngine(url, "test", Duration.ofSeconds(2));
            assertEquals(1, engine.build(input, quiet).size());
            responses.add("wait");
            var async = CompletableFuture.supplyAsync(() -> engine.build(input, quiet));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            engine.cancel();
            assertNull(async.get(2, TimeUnit.SECONDS));
            assertNull(engine.build(input, quiet));
            responses.add("wait");
            var slow = new SemanticGraphEngine(url, "test", Duration.ofMillis(100));
            assertThrows(IllegalStateException.class, () -> slow.build(input, quiet));
        } finally {
            server.stop(0);
        }
        var offline = new SemanticGraphEngine(url, "test", Duration.ofSeconds(1));
        assertThrows(IllegalStateException.class, () -> offline.build(input, quiet));
        assertEquals(1, input.edges().size());
    }
}
