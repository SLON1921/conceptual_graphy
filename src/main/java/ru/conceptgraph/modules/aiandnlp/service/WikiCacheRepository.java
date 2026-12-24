package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient.WikiData;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Каждая операция кэша выполняется вне транзакции графа. */
public final class WikiCacheRepository {
    private WikiCacheRepository() {}

    static final int MAX_SEARCH_BYTES = 131_072;

    static String findSearch(String key, Instant cutoff) throws SQLException {
        String sql = "SELECT candidates FROM wiki_search_cache WHERE search_key = ? AND fetched_at >= ?";
        try (var connection = ConnectionPool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(2);
            query.setString(1, key);
            query.setObject(2, time(cutoff));
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    static void saveSearch(String key, String payload, Instant fetchedAt) throws SQLException {
        String sql = """
                INSERT INTO wiki_search_cache (search_key, candidates, fetched_at)
                VALUES (?, ?, ?)
                ON CONFLICT (search_key) DO UPDATE SET
                    candidates = EXCLUDED.candidates, fetched_at = EXCLUDED.fetched_at
                WHERE wiki_search_cache.fetched_at < EXCLUDED.fetched_at
                """;
        try (var connection = ConnectionPool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(2);
            query.setString(1, key);
            query.setString(2, payload);
            query.setObject(3, time(fetchedAt));
            query.executeUpdate();
        }
    }

    /**
     * Возвращает самые свежие подробности по URL с момента {@code cutoff} включительно
     * или {@code null} при промахе. Одна статья может быть сохранена для нескольких понятий.
     */
    static WikiData findDetails(String url, Instant cutoff) throws SQLException {
        String sql = """
                SELECT links_count, words_count, external_urls, external_urls_count, details_fetched_at
                FROM wiki_cache
                WHERE url = ? AND details_fetched_at >= ?
                ORDER BY details_fetched_at DESC, id DESC
                LIMIT 1
                """;
        try (var connection = ConnectionPool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(2);
            query.setString(1, url);
            query.setObject(2, time(cutoff));
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                var urls = readList(rows, "external_urls");
                return new WikiData(url, "", rows.getInt("links_count"), rows.getInt("words_count"),
                        urls == null ? List.of() : urls, rows.getObject("external_urls_count", Integer.class),
                        null, rows.getObject("details_fetched_at", OffsetDateTime.class).toInstant());
            }
        }
    }

    static void save(long conceptId, WikiData data, Instant selectedAt) throws SQLException {
        // Время выбора защищает идентичность статьи, время HTTP — измерения одной статьи.
        String sql = """
                INSERT INTO wiki_cache AS old
                    (concept_id, url, snippet, links_count, words_count, nouns, external_urls,
                     external_urls_count, details_fetched_at, selected_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (concept_id) DO UPDATE SET
                    url = EXCLUDED.url,
                    snippet = CASE WHEN old.selected_at > EXCLUDED.selected_at
                                   THEN old.snippet ELSE EXCLUDED.snippet END,
                    nouns = CASE WHEN old.selected_at > EXCLUDED.selected_at THEN old.nouns
                                 WHEN old.url = EXCLUDED.url AND old.snippet = EXCLUDED.snippet
                                 THEN COALESCE(EXCLUDED.nouns, old.nouns) ELSE EXCLUDED.nouns END,
                    links_count = CASE WHEN old.url = EXCLUDED.url AND
                        (EXCLUDED.links_count < 0 OR old.details_fetched_at > EXCLUDED.details_fetched_at)
                        THEN old.links_count ELSE EXCLUDED.links_count END,
                    words_count = CASE WHEN old.url = EXCLUDED.url AND
                        (EXCLUDED.words_count < 0 OR old.details_fetched_at > EXCLUDED.details_fetched_at)
                        THEN old.words_count ELSE EXCLUDED.words_count END,
                    external_urls = CASE WHEN old.url = EXCLUDED.url AND
                        (EXCLUDED.external_urls IS NULL
                         OR (EXCLUDED.external_urls_count IS NULL AND old.external_urls_count IS NOT NULL)
                         OR old.details_fetched_at > EXCLUDED.details_fetched_at)
                        THEN old.external_urls ELSE EXCLUDED.external_urls END,
                    external_urls_count = CASE WHEN old.url = EXCLUDED.url AND
                        (EXCLUDED.external_urls_count IS NULL OR old.details_fetched_at > EXCLUDED.details_fetched_at)
                        THEN old.external_urls_count ELSE EXCLUDED.external_urls_count END,
                    details_fetched_at = CASE WHEN old.url = EXCLUDED.url
                        THEN GREATEST(old.details_fetched_at, EXCLUDED.details_fetched_at)
                        ELSE EXCLUDED.details_fetched_at END,
                    selected_at = GREATEST(old.selected_at, EXCLUDED.selected_at)
                WHERE old.selected_at IS NULL OR old.selected_at <= EXCLUDED.selected_at
                      OR (old.url = EXCLUDED.url AND EXCLUDED.details_fetched_at IS NOT NULL
                          AND (old.details_fetched_at IS NULL OR old.details_fetched_at < EXCLUDED.details_fetched_at))
                """;
        try (var connection = ConnectionPool.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(2);
            query.setLong(1, conceptId);
            query.setString(2, data.url());
            query.setString(3, data.snippet() == null ? "" : data.snippet());
            query.setInt(4, data.linksCount());
            query.setInt(5, data.wordsCount());
            query.setObject(6, arrayValue(data.nouns()), Types.ARRAY);
            boolean hasUrls = data.detailsFetchedAt() != null || data.externalUrlsCount() != null || !data.sources().isEmpty();
            query.setObject(7, hasUrls ? arrayValue(data.sources()) : null, Types.ARRAY);
            query.setObject(8, data.externalUrlsCount(), Types.INTEGER);
            query.setObject(9, time(data.detailsFetchedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
            query.setObject(10, time(selectedAt), Types.TIMESTAMP_WITH_TIMEZONE);
            query.executeUpdate();
        }
    }

    public static void save(Long conceptId, String url, String snippet, int linksCount, int wordsCount)
            throws SQLException {
        save(conceptId, new WikiData(url, snippet, linksCount, wordsCount), Instant.now());
    }

    private static String[] arrayValue(List<String> strings) {
        return strings == null ? null : strings.toArray(String[]::new);
    }

    private static List<String> readList(ResultSet rows, String column) throws SQLException {
        Array array = rows.getArray(column);
        if (array == null) return null;
        try {
            return List.of((String[]) array.getArray());
        } finally {
            array.free();
        }
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
