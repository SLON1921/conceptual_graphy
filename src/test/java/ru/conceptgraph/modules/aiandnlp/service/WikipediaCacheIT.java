package ru.conceptgraph.modules.aiandnlp.service;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.core.config.AppConfig;
import ru.conceptgraph.core.preloader.SystemPreloader;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient.WikiData;

import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit run against a fresh loopback database, with optional V1 seeding. */
class WikipediaCacheIT {
    private static final String FULL_TEXT = "Полный😀 текст.";
    private static final String ARTICLE_URL = WikipediaClient.articleUrl("Java");
    private static final List<String> URLS = List.of("https://example.org/ref");
    private final WikipediaTest fixture = new WikipediaTest();
    @TempDir Path temp;

    @BeforeEach void fixture() throws Exception {
        fixture.client(2_000);
        fixture.response = WikipediaCacheIT::answer;
    }

    @AfterEach void close() {
        fixture.close();
        ConnectionPool.shutdown();
    }

    @Test void migrateRestartAndExercisePersistentCache() throws Exception {
        prepareMigration();
        SystemPreloader.checkReadiness();
        assertEquals(2, scalar("SELECT count(*) FROM flyway_schema_history WHERE success AND version IN ('1','2')"));
        if (Boolean.getBoolean("conceptgraph.seedV1")) {
            assertEquals(1, scalar("""
                    SELECT count(*) FROM wiki_cache WHERE url = 'https://ru.wikipedia.org/wiki/Java'
                    AND details_fetched_at IS NULL AND nouns IS NULL AND external_urls IS NULL
                    AND external_urls_count IS NULL AND selected_at IS NULL AND links_count = 1
                    """));
        }

        var path = Files.writeString(temp.resolve("java.txt"), "Java.");
        var cold = analyze(path, newSource(), true);
        assertTraffic(cold, 1, 1, 0, 0, 0, 0);
        var coldArticle = onlyArticle(cold);
        assertEquals("Python. Лес.", coldArticle.snippet());
        assertEquals(List.of("python", "лес"), coldArticle.nouns());
        assertEquals(URLS, coldArticle.sources());
        assertEquals(0, coldArticle.linksCount());
        assertEquals(1, coldArticle.externalUrlsCount());
        assertEquals(FULL_TEXT.codePointCount(0, FULL_TEXT.length()), coldArticle.wordsCount());
        assertStored(coldArticle);
        String retrieved = text("SELECT fetched_at::text FROM wiki_search_cache");
        ConnectionPool.shutdown();
        SystemPreloader.checkReadiness();

        var warm = analyze(path, newSource(), true);
        assertTraffic(warm, 0, 0, 1, 1, 0, 0);
        assertEquals(coldArticle, onlyArticle(warm));
        assertEquals(cold.edges(), warm.edges());
        assertEquals(cold.mentions(), warm.mentions());
        assertEquals(retrieved, text("SELECT fetched_at::text FROM wiki_search_cache"));
        assertStored(onlyArticle(warm));

        verifyContextAndBadSearches();

        execute("UPDATE wiki_search_cache SET fetched_at = CURRENT_TIMESTAMP - interval '25 hours'");
        execute("UPDATE wiki_cache SET details_fetched_at = CURRENT_TIMESTAMP - interval '25 hours'");
        var stale = analyze(path, newSource(), true);
        assertTraffic(stale, 1, 1, 0, 0, 0, 0);

        execute("UPDATE wiki_search_cache SET candidates = '{'");
        var corrupt = analyze(path, newSource(), true);
        assertTraffic(corrupt, 1, 0, 0, 1, 1, 0);
        execute("UPDATE wiki_search_cache SET candidates = '{\"version\":99,\"candidates\":[]}'");
        assertTraffic(analyze(path, newSource(), true), 1, 0, 0, 1, 1, 0);

        verifyUpserts(cold.articles().keySet().iterator().next());
        execute("UPDATE wiki_cache SET selected_at = CURRENT_TIMESTAMP - interval '1 second'");
        verifyPartialDetails(path);
        execute("ALTER TABLE wiki_search_cache RENAME TO wiki_search_cache_test_unavailable");
        try {
            execute("ALTER TABLE wiki_cache RENAME TO wiki_cache_test_unavailable");
            try {
                var degraded = analyze(path, newSource(), true);
                assertTraffic(degraded, 1, 1, 0, 0, 2, 2);
                assertEquals(coldArticle.nouns(), onlyArticle(degraded).nouns());
                int callsBefore = fixture.calls.get();
                var off = analyze(path, null, false);
                assertFalse(off.wikipedia().enabled());
                assertEquals(WikipediaRecognition.Traffic.EMPTY, off.wikipedia().traffic());
                assertEquals(callsBefore, fixture.calls.get());
                assertTrue(off.articles().isEmpty());
                assertTrue(off.savedToDb());
            } finally {
                execute("ALTER TABLE wiki_cache_test_unavailable RENAME TO wiki_cache");
            }
        } finally {
            execute("ALTER TABLE wiki_search_cache_test_unavailable RENAME TO wiki_search_cache");
        }
    }

    private void verifyPartialDetails(Path path) throws Exception {
        fixture.response = raw -> raw.contains("&titles=") ? """
                {"continue":{"elcontinue":"more","continue":"||"},"query":{"pages":{"1":{
                "title":"Java","extlinks":[{"*":"https://example.org/ref"}]}}}}
                """ : answer(raw);
        try {
            var partial = analyze(path, newSource(), true);
            assertTraffic(partial, 0, 1, 1, 0, 0, 0);
            var article = onlyArticle(partial);
            assertEquals(0, article.linksCount());
            assertEquals(-1, article.wordsCount());
            assertNull(article.externalUrlsCount());
            assertEquals(URLS, article.sources());
            assertEquals(1, scalar("""
                    SELECT count(*) FROM wiki_cache WHERE external_urls_count IS NULL AND details_fetched_at IS NOT NULL
                    AND external_urls = ARRAY['https://example.org/ref'] AND links_count = 0 AND words_count = -1
                    """));
            var warm = analyze(path, newSource(), true);
            assertTraffic(warm, 0, 0, 1, 1, 0, 0);
            assertEquals(article, onlyArticle(warm));
        } finally {
            fixture.response = WikipediaCacheIT::answer;
        }
    }

    private void verifyContextAndBadSearches() {
        var cold = newSource();
        var original = cold.findMeanings(" Сходня ");
        assertEquals(1, cold.requests());
        var warm = newSource();
        var candidates = warm.findMeanings("Сходня");
        assertEquals(original, candidates);
        assertEquals(0, warm.requests());
        assertEquals(List.of(81, 28), candidates.stream().map(HomonymResolver.Meaning::length).toList());
        var resolver = new HomonymResolver();
        assertEquals(candidates.get(0), resolver.choose("Сходня", "Сходня река", candidates).meaning());
        assertEquals(candidates.get(1), resolver.choose("Сходня", "Сходня город", candidates).meaning());
        assertNull(resolver.choose("Сходня", "Сходня река город", candidates));

        for (String term : List.of("partial", "none", "broken")) {
            for (int attempt = 0; attempt < 2; attempt++) {
                var source = newSource();
                switch (term) {
                    case "partial" -> assertEquals(1, source.findMeanings(term).size());
                    case "none" -> assertTrue(source.findMeanings(term).isEmpty());
                    default -> assertThrows(IllegalStateException.class, () -> source.findMeanings(term));
                }
                assertEquals(1, source.requests());
                assertEquals(0, source.hits());
            }
        }
        try {
            fixture.status = 503;
            assertThrows(IllegalStateException.class, () -> newSource().findMeanings("retry"));
            fixture.status = 200;
            var recovered = newSource();
            recovered.findMeanings("retry");
            assertEquals(1, recovered.requests());
        } finally {
            fixture.status = 200;
        }
    }

    private void verifyUpserts(long id) throws Exception {
        Instant older = Instant.now().minusSeconds(10);
        Instant newer = Instant.now().plusSeconds(1);
        var partial = new WikiData(ARTICLE_URL, "Python. Лес.", -1, -1,
                List.of("https://example.org/partial"), null, null, newer);
        WikiCacheRepository.save(id, partial, Instant.now());
        var retained = WikiCacheRepository.findDetails(ARTICLE_URL, older);
        assertEquals(URLS, retained.sources());
        assertEquals(1, retained.externalUrlsCount());
        assertEquals(0, retained.linksCount());
        assertEquals(14, retained.wordsCount());
        assertEquals(1, scalar("SELECT count(*) FROM wiki_cache WHERE nouns = ARRAY['python','лес']"));

        Instant latest = Instant.now().plusSeconds(5);
        WikiCacheRepository.save(id, new WikiData(ARTICLE_URL, "Python. Лес.", 2, 3,
                URLS, 1, List.of("python"), latest), latest);
        WikiCacheRepository.save(id, new WikiData(ARTICLE_URL, "Python. Лес.", 7, 9,
                List.of(), 0, List.of(), newer), latest.plusSeconds(1));
        assertEquals(2, WikiCacheRepository.findDetails(ARTICLE_URL, older).linksCount());

        String other = WikipediaClient.articleUrl("Java (остров)");
        WikiCacheRepository.save(id, new WikiData(other, "Остров.", -1, -1,
                List.of(), null, List.of(), null), latest.plusSeconds(2));
        WikiCacheRepository.save(id, partial, latest.plusSeconds(1));
        assertNull(WikiCacheRepository.findDetails(ARTICLE_URL, older));
        assertNull(WikiCacheRepository.findDetails(other, older));
        assertEquals(1, scalar("""
                SELECT count(*) FROM wiki_cache WHERE links_count = -1 AND words_count = -1
                AND external_urls IS NULL AND external_urls_count IS NULL AND cardinality(nouns) = 0
                """));

        var source = newSource();
        String key = source.searchKey("ordering");
        WikiCacheRepository.saveSearch(key, "new", latest);
        WikiCacheRepository.saveSearch(key, "old", older);
        assertEquals("new", WikiCacheRepository.findSearch(key, older));
    }

    private static void prepareMigration() throws Exception {
        String expected = System.getProperty("conceptgraph.testDatabase", "");
        assertTrue(expected.matches("conceptgraph_stab_test_[a-z0-9_]{1,39}"));
        AppConfig.loadProperties();
        try (var connection = DriverManager.getConnection(AppConfig.getDbUrl(), AppConfig.getDbUsername(),
                AppConfig.getDbPassword()); var statement = connection.createStatement()) {
            try (var result = statement.executeQuery(
                    "SELECT current_database(), inet_server_addr() IN ('127.0.0.1', '::1')")) {
                assertTrue(result.next());
                assertEquals(expected, result.getString(1));
                assertTrue(result.getBoolean(2));
            }
            if (Boolean.getBoolean("conceptgraph.seedV1")) {
                Flyway.configure().dataSource(AppConfig.getDbUrl(), AppConfig.getDbUsername(), AppConfig.getDbPassword())
                        .target("1").load().migrate();
                statement.execute("""
                        INSERT INTO concepts(value,type) VALUES ('Java','TECHNOLOGY') ON CONFLICT(value) DO NOTHING
                        """);
                statement.execute("""
                        INSERT INTO wiki_cache(concept_id,url,snippet,links_count,words_count)
                        SELECT id, 'https://ru.wikipedia.org/wiki/Java', 'Старый фрагмент.', 1, 12
                        FROM concepts WHERE value = 'Java' ON CONFLICT(concept_id) DO NOTHING
                        """);
            } else {
                try (var result = statement.executeQuery("SELECT to_regclass('wiki_cache') IS NULL")) {
                    assertTrue(result.next() && result.getBoolean(1), "Для прогона V0 нужна пустая БД");
                }
            }
        }
    }

    private WikipediaMeaningSource newSource() {
        return new WikipediaMeaningSource(new WikipediaClient(fixture.endpoint(), Duration.ofSeconds(2)));
    }

    private static ConceptGraphPipeline.Result analyze(Path path, WikipediaMeaningSource source, boolean enabled) {
        return new AnalysisService(() -> {
            assertNotNull(source, "При выключенной Wikipedia источник не создаётся");
            return source;
        }).analyze(List.of(path.toFile()), enabled, AnalysisTest.QUIET);
    }

    private static WikiData onlyArticle(ConceptGraphPipeline.Result result) {
        assertTrue(result.savedToDb());
        assertEquals(1, result.wikipedia().selected());
        assertEquals(1, result.articles().size());
        return result.articles().values().iterator().next();
    }

    private static void assertTraffic(ConceptGraphPipeline.Result result, int searchHttp, int detailsHttp,
                                      int searchHits, int detailHits, int readErrors, int writeErrors) {
        var traffic = result.wikipedia().traffic();
        assertEquals(new WikipediaRecognition.Traffic(searchHttp, detailsHttp, searchHits, searchHttp,
                detailHits, detailsHttp, readErrors, writeErrors), traffic);
        System.out.println("CACHE " + traffic);
    }

    private static void assertStored(WikiData article) throws Exception {
        try (var connection = ConnectionPool.getConnection(); var query = connection.createStatement();
             var rows = query.executeQuery("""
                     SELECT url, snippet, links_count, words_count, nouns, external_urls, external_urls_count,
                         details_fetched_at FROM wiki_cache
                     """)) {
            assertTrue(rows.next());
            assertEquals(article.url(), rows.getString("url"));
            assertEquals(article.snippet(), rows.getString("snippet"));
            assertEquals(article.linksCount(), rows.getInt("links_count"));
            assertEquals(article.wordsCount(), rows.getInt("words_count"));
            assertEquals(article.externalUrlsCount(), rows.getInt("external_urls_count"));
            var nouns = rows.getArray("nouns");
            var urls = rows.getArray("external_urls");
            try {
                assertArrayEquals(article.nouns().toArray(String[]::new), (String[]) nouns.getArray());
                assertArrayEquals(article.sources().toArray(String[]::new), (String[]) urls.getArray());
            } finally {
                nouns.free();
                urls.free();
            }
            assertEquals(article.detailsFetchedAt(), rows.getObject("details_fetched_at", java.time.OffsetDateTime.class).toInstant());
            assertFalse(rows.next());
        }
    }

    private static void execute(String sql) throws Exception {
        try (var connection = ConnectionPool.getConnection(); var query = connection.createStatement()) {
            query.executeUpdate(sql);
        }
    }

    private static String text(String sql) throws Exception {
        try (var connection = ConnectionPool.getConnection(); var query = connection.createStatement();
             var rows = query.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static int scalar(String sql) throws Exception { return Integer.parseInt(text(sql)); }

    private static String answer(String raw) {
        String query = URLDecoder.decode(raw, UTF_8);
        if (query.contains("&titles=")) {
            return """
                    {"query":{"pages":{"1":{"title":"Java","extract":"%s",
                    "extlinks":[{"*":"https://example.org/ref"},{"*":"https://example.org/ref"}]}}}}
                    """.formatted(FULL_TEXT);
        }
        return switch (query.substring(query.lastIndexOf('=') + 1)) {
            case "Сходня" -> """
                    {"query":{"pages":{
                    "2":{"title":"Сходня (город)","extract":"Город.","length":28,"index":2},
                    "1":{"title":"Сходня (река)","extract":"Река.","length":81,"index":1}}}}
                    """;
            case "partial" -> """
                    {"query":{"pages":{"1":{"title":"Partial","extract":"Текст."}}}}
                    """;
            case "none" -> "{\"batchcomplete\":\"\"}";
            case "broken" -> "{";
            default -> """
                    {"query":{"pages":{"1":{"title":"Java","extract":"Python. Лес.","length":100,"index":1}}}}
                    """;
        };
    }
}
