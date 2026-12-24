package ru.conceptgraph.modules.aiandnlp.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient.WikiData;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Источник на один анализ. Кандидаты по термину и подробности по URL имеют отдельные кэши.
 * При отсутствии свежей записи в PostgreSQL используется HTTP, если бюджет и состояние источника это допускают.
 */
public class WikipediaMeaningSource implements MeaningSource {
    static final Duration CACHE_TTL = Duration.ofHours(24);
    private static final int SEARCH_VERSION = 1;
    private static final int MAX_TERM_BYTES = 1024;
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private final WikipediaClient client;
    private final Clock clock;
    private final Map<String, List<HomonymResolver.Meaning>> cache = new HashMap<>();
    private final Map<String, WikiData> details = new HashMap<>();
    private IllegalStateException paused;
    private int searchHits;
    private int searchMisses;
    private int detailHits;
    private int detailMisses;
    private int readErrors;
    private int writeErrors;

    public WikipediaMeaningSource() { this(new WikipediaClient()); }
    public WikipediaMeaningSource(WikipediaClient client) { this(client, Clock.systemUTC()); }

    WikipediaMeaningSource(WikipediaClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    public boolean isAvailable() {
        return paused == null || paused instanceof WikipediaClient.BudgetExceededException;
    }

    public int requests() { return client.requests(); }
    public int hits() { return searchHits + detailHits; }

    WikipediaRecognition.Traffic traffic() {
        return new WikipediaRecognition.Traffic(client.searchRequests(), client.detailRequests(),
                searchHits, searchMisses, detailHits, detailMisses, readErrors, writeErrors);
    }

    @Override public List<HomonymResolver.Meaning> findMeanings(String word) {
        if (word == null || word.isBlank()) return List.of();
        return cache.computeIfAbsent(WikipediaClient.queryTerm(word), this::search);
    }

    private List<HomonymResolver.Meaning> search(String term) {
        boolean cacheableKey = term.getBytes(UTF_8).length <= MAX_TERM_BYTES;
        String key = searchKey(term);
        if (cacheableKey) {
            try {
                String payload = WikiCacheRepository.findSearch(key, clock.instant().minus(CACHE_TTL));
                if (payload != null) {
                    var found = decode(payload);
                    searchHits++;
                    return found;
                }
            } catch (SQLException | IllegalArgumentException | IllegalStateException | JsonParseException e) {
                readErrors++;
            }
        }
        searchMisses++;
        SearchResponse found = request(() -> parse(client.search(term)));
        // Частичный или пустой ответ не закрепляем между запусками.
        if (cacheableKey && found.complete() && !found.candidates().isEmpty()) {
            String payload = encode(found.candidates());
            if (payload.getBytes(UTF_8).length <= WikiCacheRepository.MAX_SEARCH_BYTES) {
                try {
                    WikiCacheRepository.saveSearch(key, payload, clock.instant());
                } catch (SQLException e) {
                    writeErrors++;
                }
            }
        }
        return found.candidates();
    }

    String searchKey(String term) {
        return "wiki-search:v" + SEARCH_VERSION + ":" + client.sourceNamespace() + ":" + WikipediaClient.queryTerm(term);
    }

    /** Возвращает подробности по URL. Привязку выбранной статьи к понятию сохраняет конвейер. */
    @Override public WikiData details(HomonymResolver.Meaning meaning) {
        return details.computeIfAbsent(meaning.url(), url -> {
            try {
                var stored = WikiCacheRepository.findDetails(url, clock.instant().minus(CACHE_TTL));
                if (stored != null) {
                    detailHits++;
                    return stored;
                }
            } catch (SQLException e) {
                readErrors++;
            }
            detailMisses++;
            var data = request(() -> client.details(meaning.title()));
            return new WikiData(data.url(), data.snippet(), data.linksCount(), data.wordsCount(), data.sources(),
                    data.externalUrlsCount(), null, clock.instant().truncatedTo(ChronoUnit.MICROS));
        });
    }

    private <T> T request(Supplier<T> request) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (paused != null) throw paused;
        try {
            return request.get();
        } catch (CancellationException | WikipediaClient.ArticleNotFoundException e) {
            throw e;
        } catch (WikipediaClient.BudgetExceededException e) {
            paused = e;
            throw e;
        } catch (RuntimeException e) {
            paused = new IllegalStateException("WIKI_SOURCE_FAILURE", e);
            throw paused;
        }
    }

    @Override public int countLinks(String title) {
        return details(new HomonymResolver.Meaning(title, "")).linksCount();
    }

    private record SearchResponse(List<HomonymResolver.Meaning> candidates, boolean complete) {}

    private static SearchResponse parse(JsonObject root) {
        if (!root.has("query") || !root.getAsJsonObject("query").has("pages")) {
            return new SearchResponse(List.of(), false);
        }
        List<JsonObject> pages = new ArrayList<>();
        root.getAsJsonObject("query").getAsJsonObject("pages").entrySet()
                .forEach(entry -> pages.add(entry.getValue().getAsJsonObject()));
        pages.sort(Comparator.comparingInt(p -> integer(p.get("index"), Integer.MAX_VALUE)));
        var continuation = root.getAsJsonObject("continue");
        boolean complete = !root.has("warnings") && (continuation == null || continuation.keySet().stream()
                .allMatch(key -> key.equals("continue") || key.equals("gsroffset")));
        if (continuation != null && continuation.has("gsroffset")) {
            complete &= pages.size() >= WikipediaClient.SEARCH_LIMIT
                    && integer(continuation.get("gsroffset"), -1) >= WikipediaClient.SEARCH_LIMIT;
        }

        List<HomonymResolver.Meaning> result = new ArrayList<>();
        for (var page : pages) {
            if (result.size() >= WikipediaClient.SEARCH_LIMIT) break;
            String title = string(page.get("title"));
            String extract = string(page.get("extract"));
            int length = integer(page.get("length"), -1);
            if (title == null || title.isBlank() || page.has("missing") || page.has("invalid")) {
                complete = false;
                continue;
            }
            complete &= extract != null && length >= 0 && integer(page.get("index"), -1) >= 1;
            var props = page.get("pageprops");
            complete &= props == null || props.isJsonObject();
            boolean disambiguation = props != null && props.isJsonObject()
                    && props.getAsJsonObject().has("disambiguation");
            result.add(new HomonymResolver.Meaning(title, extract == null ? "" : WikipediaClient.paragraphs(extract),
                    length, disambiguation));
        }
        return new SearchResponse(List.copyOf(result), complete);
    }

    private static String encode(List<HomonymResolver.Meaning> candidates) {
        var entries = new JsonArray();
        for (var meaning : candidates) {
            var entry = new JsonObject();
            entry.addProperty("title", meaning.title());
            entry.addProperty("snippet", meaning.snippet());
            entry.addProperty("length", meaning.length());
            entry.addProperty("disambiguation", meaning.disambiguation());
            entries.add(entry);
        }
        var root = new JsonObject();
        root.addProperty("version", SEARCH_VERSION);
        root.add("candidates", entries);
        return root.toString();
    }

    private static List<HomonymResolver.Meaning> decode(String payload) {
        if (payload.getBytes(UTF_8).length > WikiCacheRepository.MAX_SEARCH_BYTES) {
            throw new IllegalArgumentException("WIKI_SEARCH_SIZE");
        }
        var root = JSON.fromJson(payload, JsonObject.class);
        if (root == null) throw new IllegalArgumentException("WIKI_SEARCH_PAYLOAD");
        var entries = root.get("candidates");
        if (integer(root.get("version"), -1) != SEARCH_VERSION || entries == null || !entries.isJsonArray()
                || entries.getAsJsonArray().isEmpty() || entries.getAsJsonArray().size() > WikipediaClient.SEARCH_LIMIT) {
            throw new IllegalArgumentException("WIKI_SEARCH_PAYLOAD");
        }
        List<HomonymResolver.Meaning> result = new ArrayList<>();
        for (var item : entries.getAsJsonArray()) {
            var entry = item.getAsJsonObject();
            String title = string(entry.get("title"));
            String snippet = string(entry.get("snippet"));
            int length = integer(entry.get("length"), -1);
            var flag = entry.get("disambiguation");
            if (title == null || title.isBlank() || snippet == null || length < 0
                    || flag == null || !flag.isJsonPrimitive() || !flag.getAsJsonPrimitive().isBoolean()) {
                throw new IllegalArgumentException("WIKI_SEARCH_CANDIDATE");
            }
            result.add(new HomonymResolver.Meaning(title, snippet, length, flag.getAsBoolean()));
        }
        return List.copyOf(result);
    }

    private static String string(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString() : null;
    }

    private static int integer(JsonElement element, int fallback) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) return fallback;
        try {
            return element.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return fallback;
        }
    }
}
