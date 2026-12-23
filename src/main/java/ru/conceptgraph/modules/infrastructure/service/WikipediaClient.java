package ru.conceptgraph.modules.infrastructure.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

public class WikipediaClient {
    public record WikiData(String url, String snippet, int linksCount, int wordsCount, List<String> sources,
                           Integer externalUrlsCount, List<String> nouns, Instant detailsFetchedAt) {
        public WikiData {
            sources = List.copyOf(sources);
            if (nouns != null) nouns = List.copyOf(nouns);
        }

        public WikiData(String url, String snippet, int linksCount, int wordsCount, List<String> sources) {
            this(url, snippet, linksCount, wordsCount, sources, null, null, null);
        }

        public WikiData(String url, String snippet, int linksCount, int wordsCount) {
            this(url, snippet, linksCount, wordsCount, List.of());
        }
    }

    public static final class BudgetExceededException extends IllegalStateException {
        BudgetExceededException() {
            super("Достигнут предел в 48 запросов или 30 секунд с первого HTTP-запроса");
        }
    }

    public static final class ArticleNotFoundException extends IllegalStateException {
        ArticleNotFoundException() {
            super("Нет статьи");
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    public static final int SEARCH_LIMIT = 6;
    private static final int REQUEST_LIMIT = 48;
    private static final long TIME_LIMIT_NANOS = Duration.ofSeconds(30).toNanos();
    private final URI endpoint;
    private final Duration timeout;
    private final LongSupplier nanoTime;
    private int calls;
    private int searchCalls;
    private long startedAt;

    public WikipediaClient() {
        this(URI.create("https://ru.wikipedia.org/w/api.php"), Duration.ofSeconds(5));
    }

    public WikipediaClient(URI endpoint, Duration timeout) {
        this(endpoint, timeout, System::nanoTime);
    }

    public WikipediaClient(URI endpoint, Duration timeout, LongSupplier nanoTime) {
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.nanoTime = nanoTime;
    }

    public synchronized int requests() { return calls; }
    public synchronized int searchRequests() { return searchCalls; }
    public synchronized int detailRequests() { return calls - searchCalls; }

    private synchronized Duration startRequest(boolean search) {
        long now = nanoTime.getAsLong();
        if (calls >= REQUEST_LIMIT || (calls > 0 && now - startedAt >= TIME_LIMIT_NANOS)) {
            throw new BudgetExceededException();
        }
        if (calls == 0) startedAt = now;
        calls++;
        if (search) searchCalls++;
        return Duration.ofNanos(Math.min(timeout.toNanos(), TIME_LIMIT_NANOS - (now - startedAt)));
    }

    public static String articleUrl(String title) {
        return "https://ru.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(' ', '_'), UTF_8).replace("%2F", "/");
    }

    public static String paragraphs(String extract) {
        return extract.lines().map(String::strip).filter(s -> !s.isEmpty()).limit(2).collect(Collectors.joining("\n"));
    }

    public JsonObject search(String term) {
        return get("generator=search&gsrlimit=" + SEARCH_LIMIT + "&prop=extracts%7Cinfo%7Cpageprops"
                + "&ppprop=disambiguation&exintro=1&explaintext=1&exlimit=max&gsrsearch=", term, true);
    }

    public String sourceNamespace() {
        return endpoint.toString();
    }

    public static String queryTerm(String term) {
        return term.strip();
    }

    private JsonObject get(String params, String term, boolean search) {
        URI uri = URI.create(endpoint + "?action=query&format=json&" + params + URLEncoder.encode(queryTerm(term), UTF_8));
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        var request = HttpRequest.newBuilder(uri).timeout(startRequest(search))
                .header("User-Agent", "ConceptGraphBot/1.0 (student project)").build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
            if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
            JsonObject root;
            try {
                root = JSON.fromJson(response.body(), JsonObject.class);
                if (root == null) throw new IllegalStateException();
            } catch (RuntimeException e) {
                throw new IllegalStateException("Некорректный JSON Wikipedia", e);
            }
            if (root.has("error")) throw new IllegalStateException("Ошибка API Wikipedia");
            if (!root.has("query") && !root.has("batchcomplete")) throw new IllegalStateException("Нет данных API Wikipedia");
            return root;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        } catch (IOException e) {
            throw new IllegalStateException("Wikipedia: " + e.getClass().getSimpleName(), e);
        }
    }

    public CompletableFuture<WikiData> fetchConceptInfoAsync(String concept) {
        return CompletableFuture.supplyAsync(() -> details(concept));
    }

    public WikiData details(String concept) {
        if (concept == null || concept.isBlank()) throw new IllegalArgumentException("Пустое понятие");
        var root = get("prop=extracts%7Clinks%7Cextlinks&explaintext=1&pllimit=max&ellimit=max&titles=", concept, false);
        if (!root.has("query") || !root.getAsJsonObject("query").has("pages")) {
            throw new ArticleNotFoundException();
        }
        for (var entry : root.getAsJsonObject("query").getAsJsonObject("pages").entrySet()) {
            var page = entry.getValue().getAsJsonObject();
            if (page.has("missing") || page.has("invalid")) continue;
            String title = page.get("title").getAsString();
            String text = page.has("extract") && page.get("extract").isJsonPrimitive()
                    && page.getAsJsonPrimitive("extract").isString() ? page.get("extract").getAsString() : null;
            var continuation = root.getAsJsonObject("continue");
            var warnings = root.getAsJsonObject("warnings");
            int chars = text == null || text.isEmpty() || incomplete(continuation, warnings, "excontinue", "extracts")
                    ? -1 : text.codePointCount(0, text.length());
            int links = page.has("links") ? page.getAsJsonArray("links").size() : 0;
            if (incomplete(continuation, warnings, "plcontinue", "links")) links = -1;
            var sources = new LinkedHashSet<String>();
            if (page.has("extlinks")) {
                for (var el : page.getAsJsonArray("extlinks")) {
                    if (el.isJsonObject() && el.getAsJsonObject().get("*") instanceof JsonPrimitive url
                            && url.isString() && isExternalUrl(url.getAsString())) {
                        sources.add(url.getAsString());
                    }
                }
            }
            Integer externalCount = incomplete(continuation, warnings, "elcontinue", "extlinks") ? null : sources.size();
            return new WikiData(articleUrl(title), text == null ? "" : paragraphs(text), links, chars,
                    List.copyOf(sources), externalCount, null, Instant.now());
        }
        throw new ArticleNotFoundException();
    }

    private static boolean incomplete(JsonObject continuation, JsonObject warnings, String token, String module) {
        return (continuation != null && continuation.has(token)) || (warnings != null && warnings.has(module));
    }

    private static boolean isExternalUrl(String url) {
        try {
            URI uri = URI.create(url);
            return uri.getRawAuthority() != null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
