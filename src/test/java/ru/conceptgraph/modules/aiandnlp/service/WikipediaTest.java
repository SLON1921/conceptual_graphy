package ru.conceptgraph.modules.aiandnlp.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;

import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class WikipediaTest {
    @TempDir Path temp;
    final AtomicInteger calls = new AtomicInteger();
    volatile String query;
    volatile int status = 200;
    volatile String body = """
            {"query":{"pages":{
             "2":{"title":"Сходня (город)","extract":"Город, кварталы. Школа.\\nУлицы.\\nЛишнее","index":2},
             "1":{"title":"Сходня (река)","extract":"Река, вода.\\nРусло.","index":1}}}}
            """;
    volatile Function<String, String> response = ignored -> body;
    private HttpServer server;

    WikipediaClient client(int timeout) throws Exception {
        return client(timeout, System::nanoTime);
    }

    WikipediaClient client(int timeout, LongSupplier nanoTime) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/w/api.php", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                query = exchange.getRequestURI().getRawQuery();
                if (timeout < 200) {
                    try { Thread.sleep(350); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                byte[] bytes = response.apply(query).getBytes(UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return new WikipediaClient(endpoint(), Duration.ofMillis(timeout), nanoTime);
    }

    URI endpoint() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/w/api.php");
    }

    @AfterEach void close() { if (server != null) server.stop(0); }

    @Test void flagAndContext() throws Exception {
        var client = client(2000);
        var source = new WikipediaMeaningSource(client);
        var service = new AnalysisService(() -> source);
        var files = List.of(Files.writeString(temp.resolve("r.txt"), "Река Сходня впадает в озеро.").toFile(),
                Files.writeString(temp.resolve("c.txt"), "На карте город Сходня.").toFile());
        service.analyze(files, false, AnalysisTest.QUIET);
        assertEquals(0, calls.get());
        var result = service.analyze(files, true, AnalysisTest.QUIET);
        assertTrue(calls.get() > 0);
        assertEquals(2, result.nodes().stream().filter(n -> n.value().startsWith("Сходня (")).count());
        var list = source.findMeanings("Сходня");
        assertEquals("Город, кварталы. Школа.\nУлицы.", list.get(1).snippet());
        assertEquals("Сходня (река)", new HomonymResolver().choose("Сходня", "Река", list).meaning().title());
    }

    @Test void encodeOnceAndCountCharacters() throws Exception {
        var client = client(2000);
        String term = "Лес & A+B #?";
        var source = new WikipediaMeaningSource(client);
        source.findMeanings(term);
        assertTrue(query.contains("prop=extracts%7Cinfo"));
        assertTrue(query.contains("gsrsearch=" + URLEncoder.encode(term, UTF_8)));
        assertFalse(query.contains("exsentences"));
        body = """
                {"query":{"pages":{"1":{"title":"Лес & A+B #?","extract":"Лес.","length":99,
                "links":[{},{}],"extlinks":[{"*":"https://example.org/ref"}]}}}}
                """;
        var data = client.fetchConceptInfoAsync(term).join();
        assertTrue(query.contains("titles=" + URLEncoder.encode(term, UTF_8)));
        assertEquals("ru.wikipedia.org", URI.create(data.url()).getHost());
        assertEquals(4, data.wordsCount());
        assertEquals(2, data.linksCount());
        assertEquals(List.of("https://example.org/ref"), data.sources());
        assertEquals(1, data.externalUrlsCount());
    }

    @Test void detailContinuationsAreIndependentAndCharactersAreCodePoints() throws Exception {
        var client = client(2000);
        String props = """
                "1":{"title":"Java","extract":"A😀B","length":99,"links":[{}],
                "extlinks":[{"*":"https://example.org/a"},{"*":"https://example.org/a"},
                {"*":"http://example.org/b"},{"*":"ftp://example.org/c"},{"*":"https://"}]}
                """;
        for (String token : List.of("", "plcontinue", "elcontinue", "excontinue")) {
            body = pages(props);
            if (!token.isEmpty()) {
                body = body.substring(0, body.length() - 1) + ",\"continue\":{\"" + token + "\":\"token\"}}";
            }
            var data = client.details(" Java ");
            assertTrue(query.endsWith("titles=Java"));
            assertEquals(token.equals("excontinue") ? -1 : 3, data.wordsCount());
            assertEquals(token.equals("plcontinue") ? -1 : 1, data.linksCount());
            assertEquals(token.equals("elcontinue") ? null : 2, data.externalUrlsCount());
            assertEquals(List.of("https://example.org/a", "http://example.org/b"), data.sources());
        }
        body = pages("\"1\":{\"title\":\"Java\",\"length\":99}");
        var empty = client.details("Java");
        assertEquals(-1, empty.wordsCount());
        assertEquals(0, empty.linksCount());
        assertEquals(0, empty.externalUrlsCount());
        assertTrue(empty.sources().isEmpty());
    }

    @Test void mismatchedDetailsKeepOnlySelectionAndItsNouns() throws Exception {
        var client = client(2000);
        response = query -> query.contains("&titles=")
                ? pages("\"1\":{\"title\":\"Other\",\"extract\":\"Другой текст.\",\"links\":[{}]}")
                : pages("\"1\":{\"title\":\"Java\",\"extract\":\"Лес.\",\"length\":10,\"index\":1}");
        var file = Files.writeString(temp.resolve("mismatch.txt"), "Java.").toFile();
        var result = new AnalysisService(() -> new WikipediaMeaningSource(client)).analyze(List.of(file), true, AnalysisTest.QUIET);
        var article = result.articles().values().iterator().next();
        assertEquals(WikipediaClient.articleUrl("Java"), article.url());
        assertEquals("Лес.", article.snippet());
        assertEquals(List.of("лес"), article.nouns());
        assertEquals(-1, article.wordsCount());
        assertEquals(-1, article.linksCount());
        assertNull(article.externalUrlsCount());
        assertNull(article.detailsFetchedAt());
        assertTrue(result.errors().contains("[Википедия] WIKI_ARTICLE_MISMATCH"));
    }

    @Test void failuresAndEmpty() throws Exception {
        var client = client(2000);
        body = "{\"batchcomplete\":\"\"}";
        assertTrue(new WikipediaMeaningSource(client).findMeanings("a").isEmpty());
        body = "{";
        assertThrows(IllegalStateException.class, () -> new WikipediaMeaningSource(client).findMeanings("b"));
        for (int code : List.of(429, 503)) {
            status = code;
            var source = new WikipediaMeaningSource(client);
            assertThrows(IllegalStateException.class, () -> source.findMeanings("c"));
            assertFalse(source.isAvailable());
        }
        assertEquals(4, calls.get());
    }

    @Test void timeout() throws Exception {
        var source = new WikipediaMeaningSource(client(100));
        assertThrows(IllegalStateException.class, () -> source.findMeanings("slow"));
    }

    @Test void tiesAndZeroScoresDoNotChooseByLengthOrSearchOrder() {
        var river = new HomonymResolver.Meaning("Сходня (река)", "Река", 6071);
        var station = new HomonymResolver.Meaning("Сходня (станция)", "Железнодорожная станция", 1000);
        var resolver = new HomonymResolver();
        for (var candidates : List.of(List.of(river, station), List.of(station, river))) {
            assertAll(
                    () -> assertNull(resolver.choose("Сходня", "город Сходня улицы школа", candidates)),
                    () -> assertNull(resolver.choose("Сходня", "равнина деревня", candidates)),
                    () -> assertNull(resolver.choose("Сходня", "Сходня река станция", candidates)),
                    () -> assertEquals(river, resolver.choose("Сходня", "Сходня река вода", candidates).meaning()));
        }
    }

    @Test void eachOccurrenceKeepsItsDocumentAndOffsetAcrossAnalyses() throws Exception {
        client(2000);
        response = query -> {
            if (query.endsWith("gsrsearch=" + URLEncoder.encode("Сходня", UTF_8))) {
                return pages("""
                        "1":{"title":"Сходня (река)","extract":"Река","length":6071,"index":1},
                        "2":{"title":"Сходня (станция)","extract":"Железнодорожная станция","length":1000,"index":2}
                        """);
            }
            if (query.contains("&titles=")) {
                return pages("""
                        "1":{"title":"Сходня (река)","extract":"Река","links":[{}]}
                        """);
            }
            return "{\"batchcomplete\":\"\"}";
        };
        var service = new AnalysisService(() -> new WikipediaMeaningSource(
                new WikipediaClient(endpoint(), Duration.ofSeconds(2))));
        String river = "Река Сходня. Река Сходня.";
        String city = "На карте город Сходня.";
        var files = List.of(Files.writeString(temp.resolve("r.txt"), river).toFile(),
                Files.writeString(temp.resolve("c.txt"), city).toFile());

        var baseline = service.analyze(files, false, AnalysisTest.QUIET);
        assertEquals(0, calls.get());
        assertOccurrences(baseline, "Сходня", 3, List.of("0:5", "0:18", "1:15"));
        var first = service.analyze(files, true, AnalysisTest.QUIET);
        var second = service.analyze(files, true, AnalysisTest.QUIET);
        for (var result : List.of(first, second)) {
            long riverId = assertOccurrences(result, "Сходня (река)", 2, List.of("0:5", "0:18"));
            long unknownId = assertOccurrences(result, "Сходня", 1, List.of("1:15"));
            assertEquals(WikipediaClient.articleUrl("Сходня (река)"), result.articles().get(riverId).url());
            assertFalse(result.articles().containsKey(unknownId));
            assertEquals(baseline.mentions().size(), result.mentions().size());
            assertEquals(baseline.inputs(), result.inputs());
            assertEquals(15, result.nodes().stream().filter(n -> n.id() == unknownId).findFirst().orElseThrow().startChar());
            assertTrue(result.errors().contains("[Неопределённое значение] Сходня"));
            assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("[Нет статьи]")));
            assertFalse(result.errors().stream().anyMatch(e -> e.startsWith("[Википедия]")));
        }
        assertEquals(first.mentions(), second.mentions());
        assertEquals(first.frequency(), second.frequency());
        assertEquals(first.edges(), second.edges());
        assertEquals(first.articles().keySet(), second.articles().keySet());
        long riverId = first.articles().keySet().iterator().next();
        var firstArticle = first.articles().get(riverId);
        var secondArticle = second.articles().get(riverId);
        assertEquals(firstArticle.snippet(), secondArticle.snippet());
        assertEquals(firstArticle.nouns(), secondArticle.nouns());
        assertEquals(firstArticle.wordsCount(), secondArticle.wordsCount());
        assertTrue(secondArticle.detailsFetchedAt().isAfter(firstArticle.detailsFetchedAt()));
    }

    @Test void exactAndQualifiedTitlesCompeteInBothDirections() throws Exception {
        var client = client(2000);
        response = query -> {
            if (query.contains("&titles=")) {
                String title = URLDecoder.decode(query.substring(query.indexOf("&titles=") + 8), UTF_8);
                return pages("\"1\":{\"title\":\"" + title + "\",\"extract\":\"Описание\"}");
            }
            if (query.endsWith("gsrsearch=" + URLEncoder.encode("Сходня", UTF_8))) {
                return pages("""
                        "1":{"title":"Сходня","extract":"Город, кварталы и улицы","index":1},
                        "2":{"title":"Сходня (река)","extract":"Река, вода","index":2}
                        """);
            }
            if (query.endsWith("gsrsearch=" + URLEncoder.encode("Ключ", UTF_8))) {
                return pages("""
                        "1":{"title":"Ключ","extract":"Родник, вода","index":1},
                        "2":{"title":"Ключ (инструмент)","extract":"Замок, инструмент","index":2}
                        """);
            }
            if (query.endsWith("gsrsearch=" + URLEncoder.encode("Москва", UTF_8))) {
                return pages("""
                        "1":{"title":"Москва","extract":"Столица","index":1}
                        """);
            }
            return "{\"batchcomplete\":\"\"}";
        };
        var service = new AnalysisService(() -> new WikipediaMeaningSource(client));
        var files = List.of(
                Files.writeString(temp.resolve("city.txt"), "Город Сходня, кварталы и улицы.").toFile(),
                Files.writeString(temp.resolve("river.txt"), "Река Сходня, вода.").toFile(),
                Files.writeString(temp.resolve("tool.txt"), "Ключ, замок, инструмент.").toFile(),
                Files.writeString(temp.resolve("spring.txt"), "Ключ, родник, вода.").toFile(),
                Files.writeString(temp.resolve("single.txt"), "Москва.").toFile());
        var result = service.analyze(files, true, AnalysisTest.QUIET);
        var titles = List.of("Сходня", "Сходня (река)", "Ключ (инструмент)", "Ключ", "Москва");
        var locations = List.of("0:6", "1:5", "2:0", "3:0", "4:0");
        for (int i = 0; i < titles.size(); i++) {
            String title = titles.get(i);
            long id = assertOccurrences(result, title, 1, List.of(locations.get(i)));
            assertEquals(WikipediaClient.articleUrl(title), result.articles().get(id).url());
        }
    }

    @Test void disambiguationPageDoesNotCountAsAnArticle() throws Exception {
        var client = client(2000);
        body = pages("""
                "1":{"title":"Сходня","extract":"Топоним","pageprops":{"disambiguation":""},"index":1},
                "2":{"title":"Сходня (значения)","extract":"Город, улицы, школа","index":2},
                "3":{"title":"Сходня (река)","extract":"Река","index":3}
                """);
        var file = Files.writeString(temp.resolve("ambiguous.txt"), "Город Сходня, улицы, школа.").toFile();
        var result = new AnalysisService(() -> new WikipediaMeaningSource(client))
                .analyze(List.of(file), true, AnalysisTest.QUIET);
        long id = assertOccurrences(result, "Сходня", 1, List.of("0:6"));
        assertFalse(result.articles().containsKey(id));
        assertTrue(result.errors().contains("[Неопределённое значение] Сходня"));
        assertTrue(query.contains("ppprop=disambiguation"));
    }

    @Test void exactArticleDoesNotLeakToUnresolvedOccurrenceWithSameName() throws Exception {
        var client = client(2000);
        response = query -> {
            if (query.contains("&titles=")) {
                return pages("""
                        "1":{"title":"Сходня","extract":"Город, кварталы и улицы"}
                        """);
            }
            if (query.endsWith("gsrsearch=" + URLEncoder.encode("Сходня", UTF_8))) {
                return pages("""
                        "1":{"title":"Сходня","extract":"Город, кварталы и улицы","index":1},
                        "2":{"title":"Сходня (река)","extract":"Река, вода","index":2}
                        """);
            }
            return "{\"batchcomplete\":\"\"}";
        };
        var files = List.of(Files.writeString(temp.resolve("city.txt"), "Город Сходня, кварталы и улицы.").toFile(),
                Files.writeString(temp.resolve("unknown.txt"), "На карте Сходня.").toFile());
        var result = new AnalysisService(() -> new WikipediaMeaningSource(client))
                .analyze(files, true, AnalysisTest.QUIET);
        long resolved = assertOccurrences(result, "Сходня (статья Википедии)", 1, List.of("0:6"));
        long unresolved = assertOccurrences(result, "Сходня", 1, List.of("1:9"));
        assertEquals(WikipediaClient.articleUrl("Сходня"), result.articles().get(resolved).url());
        assertFalse(result.articles().containsKey(unresolved));
    }

    @Test void missingDetailsPreserveTheSelectedArticle() throws Exception {
        var client = client(2000);
        response = query -> query.contains("&titles=")
                ? pages("""
                        "-1":{"title":"Москва","missing":""}
                        """)
                : pages("""
                        "1":{"title":"Москва","extract":"Столица","index":1}
                        """);
        var source = new WikipediaMeaningSource(client);
        var file = Files.writeString(temp.resolve("missing.txt"), "Москва.").toFile();
        var result = new AnalysisService(() -> source).analyze(List.of(file), true, AnalysisTest.QUIET);
        long id = assertOccurrences(result, "Москва", 1, List.of("0:0"));
        var article = result.articles().get(id);
        assertEquals(WikipediaClient.articleUrl("Москва"), article.url());
        assertEquals("Столица", article.snippet());
        assertEquals(-1, article.wordsCount());
        assertNull(article.externalUrlsCount());
        assertEquals(1, result.wikipedia().selected());
        assertEquals(1, result.wikipedia().detailErrors());
        assertTrue(result.errors().contains("[Нет статьи] WIKI_ARTICLE_MISSING"));
        assertFalse(result.errors().stream().anyMatch(e -> e.startsWith("[Википедия]")));
        assertTrue(source.isAvailable());
    }

    @Test void timeBudgetBeginsAtFirstRequest() throws Exception {
        var time = new AtomicLong();
        var client = client(2000, time::get);
        time.set(TimeUnit.SECONDS.toNanos(31));
        assertDoesNotThrow(() -> client.search("Сходня"));
        time.addAndGet(TimeUnit.SECONDS.toNanos(31));
        assertThrows(IllegalStateException.class, () -> client.search("Ключ"));
        assertEquals(1, client.requests());
        assertEquals(1, calls.get());
    }

    @Test void requestBudgetAllows48AndStops49() throws Exception {
        var client = client(2000, () -> 0);
        for (int i = 0; i < 48; i++) client.search("Ключ");
        assertThrows(IllegalStateException.class, () -> client.details("Ключ"));
        assertEquals(48, client.requests());
        assertEquals(48, calls.get());
    }

    @Test void exhaustedBudgetWarnsOnceAndKeepsGraphAndUnknownStatistics() throws Exception {
        var time = new AtomicLong();
        var client = client(2000, time::get);
        response = ignored -> {
            time.set(TimeUnit.SECONDS.toNanos(31));
            return pages("""
                    "1":{"title":"Москва","extract":"Столица","length":1000,"index":1}
                    """);
        };
        var file = Files.writeString(temp.resolve("budget.txt"), "Москва. Дорога. Школа. Улица.").toFile();
        var service = new AnalysisService(() -> new WikipediaMeaningSource(client));
        var baseline = service.analyze(List.of(file), false, AnalysisTest.QUIET);
        assertEquals(0, calls.get());
        var result = service.analyze(List.of(file), true, AnalysisTest.QUIET);
        assertEquals(1, calls.get());
        assertEquals(1, result.errors().stream().filter(e -> e.startsWith("[Лимит Wikipedia]")).count());
        assertFalse(result.errors().stream().anyMatch(e -> e.startsWith("[Википедия]") || e.startsWith("[Нет статьи]")));
        assertEquals(baseline.mentions(), result.mentions());
        assertEquals(baseline.frequency(), result.frequency());
        assertEquals(baseline.edges(), result.edges());
        long id = assertOccurrences(result, "Москва", 1, List.of("0:0"));
        var article = result.articles().get(id);
        assertEquals(WikipediaClient.articleUrl("Москва"), article.url());
        assertEquals(-1, article.linksCount());
        assertEquals(-1, article.wordsCount());
        assertEquals(4, result.wikipedia().total());
        assertEquals(1, result.wikipedia().selected());
        assertEquals(3, result.wikipedia().budgetSkipped());
        assertEquals(1, result.wikipedia().detailErrors());
    }

    private static String pages(String entries) {
        return "{\"query\":{\"pages\":{" + entries + "}}}";
    }

    private static long assertOccurrences(ConceptGraphPipeline.Result result, String value, int frequency,
                                          List<String> locations) {
        var matching = result.nodes().stream().filter(n -> n.value().equals(value)).toList();
        assertEquals(1, matching.size(), value);
        long id = matching.getFirst().id();
        assertEquals(frequency, result.frequency().get(id));
        assertEquals(locations, result.mentions().stream().filter(m -> m.nodeId() == id)
                .map(m -> m.doc() + ":" + m.start()).toList(), value);
        return id;
    }
}
