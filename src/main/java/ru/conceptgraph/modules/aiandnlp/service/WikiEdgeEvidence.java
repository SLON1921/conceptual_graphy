package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import ru.conceptgraph.shared.Edge;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Лексическое подтверждение рёбер по уже выбранным фрагментам в пределах одного анализа. */
final class WikiEdgeEvidence {
    static final String LABEL = "подтверждено Wikipedia";
    static final int MAX_SNIPPET_LENGTH = 16_384;
    private static final long AMBIGUOUS_ID = 0; // Локальные ID начинаются с 1.
    private static final Set<String> STOP_WORDS = Set.of(
            "это", "этот", "который", "которая", "также", "после", "через", "между",
            "более", "около", "было", "были", "будет", "году", "года", "своей", "своих",
            "без", "где", "для", "его", "или", "как", "она", "они", "под", "при", "что");

    record Pair(long first, long second) {
        static Pair of(Edge edge) {
            long a = edge.sourceConceptId(), b = edge.targetConceptId();
            return new Pair(Math.min(a, b), Math.max(a, b));
        }
    }

    record Article(String url, String snippet) {
        static Article selected(HomonymResolver.Meaning meaning) {
            return meaning == null || meaning.disambiguation() ? null : new Article(meaning.url(), meaning.snippet());
        }
    }

    record Evidence(Pair pair, int document, long sourceId, String url, String noun) {}

    private final OpenNlpEngine nlpEngine;
    private final BooleanSupplier cancelled;
    private final Runnable checkCancelled;
    private final Map<Article, Optional<Set<String>>> nounsByArticle = new HashMap<>();
    private final Map<Pair, Evidence> evidenceByPair = new LinkedHashMap<>();
    private int checked;
    private int empty;
    private int oversized;
    private int failed;

    WikiEdgeEvidence(OpenNlpEngine nlpEngine, BooleanSupplier cancelled, Runnable checkCancelled) {
        this.nlpEngine = nlpEngine;
        this.cancelled = cancelled;
        this.checkCancelled = checkCancelled;
    }

    boolean confirms(Pair pair) {
        return evidenceByPair.containsKey(pair);
    }

    int failed() {
        return failed;
    }

    String summary() {
        return "[Подтверждение Wikipedia] Проверено фрагментов " + checked
                + ", пропущено пустых " + empty + ", длинных " + oversized
                + ", с ошибкой извлечения " + failed + ", подтверждено рёбер " + evidenceByPair.size();
    }

    Optional<Evidence> example() {
        return evidenceByPair.values().stream().findFirst();
    }

    List<String> selectedNouns(HomonymResolver.Meaning meaning) {
        return nouns(Article.selected(meaning)).map(forms -> forms.stream().sorted().toList()).orElse(null);
    }

    private Optional<Set<String>> nouns(Article article) {
        checkCancelled.run();
        return article == null ? Optional.empty() : nounsByArticle.computeIfAbsent(article, this::extractNouns);
    }

    private Optional<Set<String>> extractNouns(Article article) {
        checkCancelled.run();
        String snippet = article.snippet();
        if (snippet != null && snippet.length() > MAX_SNIPPET_LENGTH) {
            oversized++;
            return Optional.empty();
        }
        String paragraphs = snippet == null ? "" : WikipediaClient.paragraphs(snippet);
        if (paragraphs.isEmpty()) {
            empty++;
            return Optional.empty();
        }
        Set<String> nouns = new HashSet<>();
        try {
            for (var noun : nlpEngine.extractNouns(paragraphs, cancelled)) {
                checkCancelled.run();
                String form = fullForm(paragraphs, noun.startChar(), noun.endChar());
                if (!form.isEmpty() && !STOP_WORDS.contains(form)) nouns.add(form);
            }
        } catch (CancellationException e) {
            throw e;
        } catch (IllegalArgumentException | IllegalStateException e) {
            failed++;
            return Optional.empty();
        }
        checked++;
        return Optional.of(nouns);
    }

    private static String fullForm(String text, int start, int end) {
        return start >= 0 && start < end && end <= text.length() && SectionTerms.hasBoundaries(text, start, end)
                ? SectionTerms.normalize(text.substring(start, end)) : "";
    }

    final class Document {
        private final int number;
        private final Map<Long, Optional<Article>> articlesById = new HashMap<>();
        private final Map<String, Long> idsByForm = new HashMap<>();
        private final Map<Long, Set<String>> formsById = new HashMap<>();

        Document(int number) {
            this.number = number;
        }

        void addOccurrence(long id, Article article, String text, int start, int end) {
            checkCancelled.run();
            String form = fullForm(text, start, end);
            if (form.isEmpty()) return;
            articlesById.merge(id, Optional.ofNullable(article),
                    (first, next) -> first.equals(next) ? first : Optional.empty());
            idsByForm.merge(form, id, (first, next) -> first.equals(next) ? first : AMBIGUOUS_ID);
        }

        void collectUniqueForms() {
            idsByForm.forEach((form, id) -> {
                checkCancelled.run();
                if (id != AMBIGUOUS_ID) formsById.computeIfAbsent(id, ignored -> new HashSet<>()).add(form);
            });
        }

        void inspect(Pair pair) {
            checkCancelled.run();
            if (confirms(pair)) return;
            Evidence evidence = find(pair, pair.first(), pair.second());
            if (evidence == null) evidence = find(pair, pair.second(), pair.first());
            if (evidence != null) evidenceByPair.put(pair, evidence);
        }

        private Evidence find(Pair pair, long sourceId, long targetId) {
            Article article = articlesById.getOrDefault(sourceId, Optional.empty()).orElse(null);
            Set<String> forms = formsById.get(targetId);
            if (article == null || forms == null) return null;
            Set<String> nouns = nouns(article).orElse(Set.of());
            Set<String> smaller = forms.size() <= nouns.size() ? forms : nouns;
            Set<String> larger = smaller == forms ? nouns : forms;
            for (String form : smaller) {
                checkCancelled.run();
                if (larger.contains(form)) return new Evidence(pair, number, sourceId, article.url(), form);
            }
            return null;
        }
    }
}
