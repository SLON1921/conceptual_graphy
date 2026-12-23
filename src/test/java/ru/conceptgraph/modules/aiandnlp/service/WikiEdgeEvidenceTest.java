package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import ru.conceptgraph.shared.ConceptEntity;
import ru.conceptgraph.shared.Edge;
import ru.conceptgraph.shared.EntityType;
import ru.conceptgraph.shared.PageRange;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class WikiEdgeEvidenceTest {
    private static final String TEXT = "Java Git Python";

    @Test
    void selectedJavaArticleConfirmsAnExistingJavaPythonEdge() {
        var result = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {})
                .withMeaningSource(word -> word.equals("Java")
                        ? List.of(new HomonymResolver.Meaning("Java", "Python.")) : List.of())
                .process("fixture.txt", "fixture.txt", 0, TEXT);

        assertEquals("Python.", result.articles().values().iterator().next().snippet());
        assertEquals(List.of("python"), result.articles().values().iterator().next().nouns());
        assertEquals(3, result.edges().size());
        Edge edge = edge(result, "Java", "Python");
        assertEquals("подтверждено Wikipedia", edge.label());
        assertEquals(1.0, edge.weight());
    }

    @Test
    void recognitionCountsOccurrencesAndKeepsEmptyNounsDistinctFromMissingNouns() {
        MeaningSource source = word -> switch (word) {
            case "Java" -> List.of(new HomonymResolver.Meaning("Java", "это."));
            case "Linux" -> List.of(new HomonymResolver.Meaning("Linux", ""));
            case "Python" -> List.of(new HomonymResolver.Meaning("Python (язык)", "Язык."),
                    new HomonymResolver.Meaning("Python (змея)", "Змея."));
            case "Git" -> throw new IllegalStateException("private document text");
            default -> List.of();
        };
        var logs = new ArrayList<String>();
        var result = new ConceptGraphPipeline(new OpenNlpEngine(), null, logs::add).withMeaningSource(source)
                .processAll(List.of(doc("first", "Java. Git. Python. Москва. Linux. Александр Суворов."),
                        doc("second", "Java."), doc("third", "Java.")));
        var stats = result.wikipedia();
        assertEquals(8, result.mentions().size());
        assertEquals(7, stats.total());
        assertEquals(4, stats.selected());
        assertEquals(1, stats.sourceFailed());
        assertEquals(1, stats.ambiguous());
        assertEquals(1, stats.noCandidates());
        assertEquals(0, stats.budgetSkipped());
        assertEquals(0, stats.detailErrors());
        assertTrue(logs.stream().noneMatch(line -> line.contains("private document text")));
        assertEquals(List.of(), result.articles().values().stream()
                .filter(article -> article.url().endsWith("/Java")).findFirst().orElseThrow().nouns());
        assertNull(result.articles().values().stream()
                .filter(article -> article.url().endsWith("/Linux")).findFirst().orElseThrow().nouns());
    }

    @Test
    void promotionPreservesTheBaseGraphAndSourceCallCounts() {
        var engine = new CountingNlp();
        var notes = new ArrayList<String>();
        var pipeline = new ConceptGraphPipeline(engine, null, notes::add);
        var neutralSource = new Source("Java", "Ruby.");
        var baseline = run(pipeline.withMeaningSource(neutralSource), TEXT);
        var confirmingSource = new Source("Java", "Python.");
        var confirmed = run(pipeline.withMeaningSource(confirmingSource), TEXT);

        assertEquals(baseline.nodes(), confirmed.nodes());
        assertEquals(baseline.mentions(), confirmed.mentions());
        assertEquals(baseline.frequency(), confirmed.frequency());
        assertEquals(2.0 / 3, edge(baseline, "Java", "Python").weight(), 1e-12);
        assertEquals("связан", edge(baseline, "Java", "Python").label());
        assertEquals(1.0, edge(confirmed, "Java", "Python").weight());
        for (String end : List.of("Java", "Python")) {
            Edge ordinary = edge(confirmed, "Git", end);
            assertEquals(edge(baseline, "Git", end), ordinary);
            assertEquals(1.0, ordinary.weight());
            assertEquals("связан", ordinary.label());
        }
        assertEquals(3, confirmed.edges().size());
        assertEquals(Map.of("Ruby.", 1, "Python.", 1), engine.callsOtherThan(TEXT));
        assertEquals(3, neutralSource.searches);
        assertEquals(1, neutralSource.details);
        assertEquals(neutralSource.searches, confirmingSource.searches);
        assertEquals(neutralSource.details, confirmingSource.details);
        assertTrue(notes.stream().anyMatch(line -> line.contains("локальные ID 1–3, документ №1, источник ID 1")
                && line.contains("https://ru.wikipedia.org/wiki/Java") && line.contains("«python»")));
    }

    @Test
    void reverseDirectionAndReciprocalProofAreIndependentOfInputOrder() {
        var engine = new OpenNlpEngine();
        for (boolean reverse : List.of(false, true)) {
            for (boolean reciprocal : List.of(false, true)) {
                var source = new Source("Python", "Java.");
                if (reciprocal) {
                    var meanings = new ArrayList<>(List.of(new HomonymResolver.Meaning("Java (остров)", "Океан."),
                            new HomonymResolver.Meaning("Java (язык)", "Python.")));
                    source.meanings.put("Java", reverse ? meanings.reversed() : meanings);
                }
                String text = reverse ? "Python Git Java" : TEXT;
                var result = run(new ConceptGraphPipeline(engine, null, ignored -> {}).withMeaningSource(source), text);
                assertEquals(3, result.edges().size());
                assertEquals(1, confirmedCount(result));
                assertEquals(1.0, edge(result, reciprocal ? "Java (язык)" : "Java", "Python").weight());
            }
        }
    }

    @Test
    void unselectedDisambiguationAndTiedArticlesGiveNoProof() {
        var engine = new OpenNlpEngine();
        var source = new Source();
        source.meanings.put("Java", List.of(new HomonymResolver.Meaning("Java (язык)", "Python."),
                new HomonymResolver.Meaning("Java (остров)", "Океан.")));
        var pipeline = new ConceptGraphPipeline(engine, null, ignored -> {}).withMeaningSource(source);
        assertEquals(0, confirmedCount(run(pipeline, "Океан " + "и ".repeat(10) + "Java. Git Python.")));
        assertEquals(1, source.details);
        assertEquals(0, confirmedCount(run(pipeline, "Java Океан Python.")));
        assertEquals(1, source.details);

        source.meanings.put("Java", List.of(new HomonymResolver.Meaning("Java", "Python.", -1, true)));
        assertEquals(0, confirmedCount(run(pipeline, TEXT)));
        assertEquals(1, source.details);
    }

    @Test
    void fullNounsInTheFirstTwoParagraphsAreRequired() {
        var engine = new OpenNlpEngine();
        var pipeline = new ConceptGraphPipeline(engine, null, ignored -> {});
        for (String text : List.of("", " ", "JavaScript.", "Java-скрипт.", "Java’язык.",
                "Ruby.\n\nPerl.\n\nJava.")) {
            var result = run(pipeline.withMeaningSource(new Source("Python", text)), TEXT);
            assertEquals(0, confirmedCount(result), text);
        }
        // Модель извлекает POS из фрагмента, а поверхность цели берётся из текста.
        var result = run(pipeline.withMeaningSource(new Source("Python", "Ruby.\n\nЕЛКА.")), "Python ёлка.");
        assertEquals(WikiEdgeEvidence.LABEL, edge(result, "Python", "ёлка").label());
        assertEquals(0, confirmedCount(run(pipeline.withMeaningSource(new Source("Python", null)), TEXT)));

        var titleOnly = new Source();
        titleOnly.meanings.put("Python", List.of(new HomonymResolver.Meaning("Python (Java)", "Ruby.")));
        var titled = run(pipeline.withMeaningSource(titleOnly), TEXT);
        assertEquals("связан", edge(titled, "Java", "Python (Java)").label());
    }

    @Test
    void wordsThatWereNotExtractedAsNounsCannotConfirm() {
        var evidence = new WikiEdgeEvidence(new OpenNlpEngine(), () -> false, () -> {});
        var document = evidence.new Document(0);
        add(document, 1, new WikiEdgeEvidence.Article("example/Java", "Он быстро бежит."), "Java");
        add(document, 2, null, "быстро");
        document.collectUniqueForms();
        var pair = new WikiEdgeEvidence.Pair(1, 2);
        document.inspect(pair);
        assertFalse(evidence.confirms(pair));
    }

    @Test
    void fullBoundariesAreAlsoRequiredInTheDocument() {
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {})
                .withMeaningSource(new Source("Python", "Java."));
        for (String text : List.of("Python Java’язык.", "Python JavaScript.")) {
            var result = run(pipeline, text);
            assertFalse(result.edges().isEmpty());
            assertEquals(0, confirmedCount(result));
        }
    }

    @Test
    void aMentionWithoutAWordIndexCannotSupplyASecondSpelling() {
        String text = "Java Python   Ruby";
        var engine = new OpenNlpEngine() {
            @Override List<ConceptEntity> extractNouns(String input, BooleanSupplier cancelled) {
                if (!text.equals(input)) return super.extractNouns(input, cancelled);
                return List.of(new ConceptEntity("Java", EntityType.TECHNOLOGY, 0, 4),
                        new ConceptEntity("Python", EntityType.TECHNOLOGY, 5, 11),
                        new ConceptEntity("Python", EntityType.TECHNOLOGY, 12, 18));
            }
        };
        var source = new Source("Java", "Ruby.");
        var result = run(new ConceptGraphPipeline(engine, null, ignored -> {}).withMeaningSource(source), text);
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("пропущено вхождений без индекса слова: 1")));
        assertEquals("связан", edge(result, "Java", "Python").label());
    }

    @Test
    void missingSearchResultCannotConfirmButDetailsFailurePreservesProof() {
        var engine = new CountingNlp();
        var source = new Source("Java", "Python.");
        var pipeline = new ConceptGraphPipeline(engine, null, ignored -> {}).withMeaningSource(source);
        source.searchFailure = new IllegalStateException("test search");
        assertEquals(0, confirmedCount(run(pipeline, TEXT)));
        assertEquals(Map.of(), engine.callsOtherThan(TEXT));
        assertEquals(0, source.details);

        source.searchFailure = null;
        source.detailsFailure = new IllegalStateException("test details");
        var result = run(pipeline, TEXT);
        assertEquals(1, confirmedCount(result));
        assertEquals(Map.of("Python.", 1), engine.callsOtherThan(TEXT));
        assertEquals(1, source.details);
        assertEquals(-1, result.articles().values().iterator().next().linksCount());
    }

    @Test
    void noNewEdgesBeyondTheThresholdBetweenDocumentsOrFromExcludedSections() {
        var source = new Source("Java", "Python Ruby.");
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {}).withMeaningSource(source);
        assertTrue(run(pipeline, "Java " + "и ".repeat(10) + "Python.").edges().isEmpty());
        assertTrue(pipeline.processAll(List.of(doc("one", "Java."), doc("two", "Python."))).edges().isEmpty());
        var separated = pipeline.processAll(List.of(new ConceptGraphPipeline.DocumentInput(
                "fixture", "fixture", 0, "Java.", "Python — 1", "1. Ruby")));
        assertEquals(1, separated.nodes().size());
        assertTrue(separated.edges().isEmpty());
    }

    @Test
    void proofIsScopedToTheDocumentWithTheSelectedMeaningAndExistingPair() {
        var notes = new ArrayList<String>();
        var source = new Source();
        source.meanings.put("Java", List.of(new HomonymResolver.Meaning("Java (язык)", "Python."),
                new HomonymResolver.Meaning("Java (остров)", "Океан.")));
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, notes::add).withMeaningSource(source);
        var result = pipeline.processAll(List.of(doc("one", "Океан " + "и ".repeat(10) + "Java. Python."),
                doc("two", "Java Python."), doc("three", "Java Python.")));
        assertEquals(1, confirmedCount(result));
        assertEquals("связан", edge(result, "Java (остров)", "Python").label());
        assertEquals(WikiEdgeEvidence.LABEL, edge(result, "Java (язык)", "Python").label());
        assertTrue(notes.stream().anyMatch(line -> line.contains("документ №2") && line.contains("«python»")));
    }

    @Test
    void oneSpellingForTwoResolvedHomonymsCannotConfirmEitherEdge() {
        var source = new Source("Java", "Сходня.");
        source.meanings.put("Сходня", List.of(new HomonymResolver.Meaning("Сходня (река)", "Вода."),
                new HomonymResolver.Meaning("Сходня (город)", "Кварталы.")));
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {}).withMeaningSource(source);
        var result = run(pipeline, "Река Сходня. Java. На карте город Сходня.");
        assertEquals("связан", edge(result, "Java", "Сходня (река)").label());
        assertEquals("связан", edge(result, "Java", "Сходня (город)").label());
    }

    @Test
    void repeatedMentionsUseOneExtractionAndLaterAnalysesStartFresh() {
        var engine = new CountingNlp();
        var source = new Source("Java", "Python Python.");
        var pipeline = new ConceptGraphPipeline(engine, null, ignored -> {}).withMeaningSource(source);
        String repeated = "Java Git Python Java Git Python";
        assertEquals(1, confirmedCount(pipeline.processAll(List.of(doc("one", repeated), doc("two", repeated)))));
        assertEquals(Map.of("Python Python.", 1), engine.callsOtherThan(repeated));
        assertEquals(3, source.searches);
        assertEquals(1, source.details);

        source.meanings.put("Java", List.of(new HomonymResolver.Meaning("Java", "Ruby.")));
        assertEquals(0, confirmedCount(run(pipeline, repeated)));
        assertEquals(Map.of("Python Python.", 1, "Ruby.", 1), engine.callsOtherThan(repeated));
        assertEquals(6, source.searches);
        assertEquals(2, source.details);
        pipeline.withMeaningSource(null);
        assertEquals(0, confirmedCount(run(pipeline, repeated)));
        assertEquals(Map.of("Python Python.", 1, "Ruby.", 1), engine.callsOtherThan(repeated));
        assertEquals(6, source.searches);
        assertEquals(2, source.details);
    }

    @Test
    void bibliographyCanSelectAnArticleButOnlyItsNounsCanConfirmAnEdge() {
        var source = new Source();
        source.meanings.put("Java", List.of(
                new HomonymResolver.Meaning("Java (язык)", "Виртуальная машина.\nPython."),
                new HomonymResolver.Meaning("Java (остров)", "Океан.")));
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {}).withMeaningSource(source);
        var selected = pipeline.processAll(List.of(new ConceptGraphPipeline.DocumentInput(
                "fallback", "fallback", 0, "Java. Git Python.", "", "1. Java — виртуальная машина Git")));
        assertEquals(0, source.details);
        assertEquals(WikiEdgeEvidence.LABEL, edge(selected, "Java (язык)", "Python").label());
        assertEquals("связан", edge(selected, "Java (язык)", "Git").label());
        var contextual = pipeline.processAll(List.of(new ConceptGraphPipeline.DocumentInput(
                "context", "context", 0, "Океан " + "и ".repeat(10) + "Java. Git Python.", "",
                "1. Java — виртуальная машина Python")));
        assertEquals(1, source.details);
        assertEquals(0, confirmedCount(contextual));
        assertNotNull(edge(contextual, "Java (остров)", "Python"));
    }

    @Test
    void baseNormalizationStillUsesTheIndexBoost() {
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {});
        var input = new ConceptGraphPipeline.DocumentInput("fixture.pdf", "fixture.pdf",
                0, TEXT, "Java — 1\nGit — 1", "", List.of(new PageRange(0, TEXT.length())), true);
        var baseline = pipeline.processAll(List.of(input));
        var result = pipeline.withMeaningSource(new Source("Java", "Python.")).processAll(List.of(input));
        // Java–Git: (1/2 × 1.5) = 3/4, the base maximum. Git–Python: 1/2. Java–Python: 1/3.
        assertEquals(4.0 / 9, edge(baseline, "Java", "Python").weight(), 1e-12);
        assertEquals(1.0, edge(result, "Java", "Python").weight());
        assertEquals(WikiEdgeEvidence.LABEL, edge(result, "Java", "Python").label());
        assertEquals(edge(baseline, "Java", "Git"), edge(result, "Java", "Git"));
        assertEquals(edge(baseline, "Git", "Python"), edge(result, "Git", "Python"));
        assertEquals(2.0 / 3, edge(result, "Git", "Python").weight(), 1e-12);
    }

    @Test
    void ambiguousTargetAndConflictingSourceAreSkippedAndArticleKeysStayDistinct() {
        var engine = new CountingNlp();
        var evidence = new WikiEdgeEvidence(engine, () -> false, () -> {});
        var source = new WikiEdgeEvidence.Article("example/Java", "Сходня.");
        var different = new WikiEdgeEvidence.Article("example/Java-2", "Сходня.");
        var revised = new WikiEdgeEvidence.Article("example/Java", "город.");
        var firstPair = new WikiEdgeEvidence.Pair(1, 2);
        var otherPair = new WikiEdgeEvidence.Pair(1, 3);

        var ambiguous = evidence.new Document(0);
        add(ambiguous, 1, source, "Java");
        add(ambiguous, 2, null, "Сходня");
        add(ambiguous, 3, null, "Сходня");
        ambiguous.collectUniqueForms();
        ambiguous.inspect(firstPair);
        ambiguous.inspect(otherPair);
        assertFalse(evidence.confirms(firstPair));
        assertFalse(evidence.confirms(otherPair));

        var conflicted = evidence.new Document(1);
        add(conflicted, 1, source, "Java");
        add(conflicted, 1, different, "Java");
        add(conflicted, 2, null, "Сходня");
        conflicted.collectUniqueForms();
        conflicted.inspect(firstPair);
        assertFalse(evidence.confirms(firstPair));

        var unambiguous = evidence.new Document(2);
        add(unambiguous, 1, source, "Java");
        add(unambiguous, 2, null, "Сходня");
        add(unambiguous, 3, different, "Other");
        add(unambiguous, 4, revised, "Revision");
        unambiguous.collectUniqueForms();
        unambiguous.inspect(new WikiEdgeEvidence.Pair(2, 4));
        unambiguous.inspect(new WikiEdgeEvidence.Pair(2, 3));
        unambiguous.inspect(firstPair);
        assertTrue(evidence.confirms(firstPair));
        assertTrue(evidence.confirms(new WikiEdgeEvidence.Pair(2, 3)));
        assertFalse(evidence.confirms(new WikiEdgeEvidence.Pair(2, 4)));
        assertEquals(Map.of("Сходня.", 2, "город.", 1), engine.calls);
        assertEquals(new WikiEdgeEvidence.Evidence(new WikiEdgeEvidence.Pair(2, 3), 2, 3,
                "example/Java-2", "сходня"), evidence.example().orElseThrow());
    }

    @Test
    void oversizeLocalFailureCancellationAndEnvironmentErrorAreDistinguished() {
        var engine = new CountingNlp();
        var source = new Source("Java", "Python.\n" + "x".repeat(WikiEdgeEvidence.MAX_SNIPPET_LENGTH));
        var notes = new ArrayList<String>();
        var pipeline = new ConceptGraphPipeline(engine, null, notes::add).withMeaningSource(source);
        assertEquals(0, confirmedCount(run(pipeline, TEXT)));
        assertEquals(Map.of(), engine.callsOtherThan(TEXT));
        assertTrue(notes.stream().anyMatch(line -> line.contains("длинных 1")));

        source.meanings.put("Java", List.of(new HomonymResolver.Meaning("Java", "Python.")));
        engine.failure = new IllegalStateException("local NLP failure");
        var degraded = run(pipeline, TEXT);
        assertEquals(0, confirmedCount(degraded));
        assertEquals(3, degraded.edges().size());
        assertTrue(degraded.errors().stream().anyMatch(e -> e.contains("Не удалось проверить фрагменты: 1")));
        engine.failure = new CancellationException();
        assertThrows(CancellationException.class, () -> run(pipeline, TEXT));
        engine.failure = new LinkageError("environment");
        assertThrows(LinkageError.class, () -> run(pipeline, TEXT));
    }

    private static void add(WikiEdgeEvidence.Document doc, long id, WikiEdgeEvidence.Article article, String form) {
        doc.addOccurrence(id, article, form, 0, form.length());
    }

    private static ConceptGraphPipeline.DocumentInput doc(String name, String text) {
        return new ConceptGraphPipeline.DocumentInput(name, name, 0, text);
    }

    private static ConceptGraphPipeline.Result run(ConceptGraphPipeline pipeline, String text) {
        return pipeline.processAll(List.of(doc("fixture.txt", text)));
    }

    private static long confirmedCount(ConceptGraphPipeline.Result result) {
        return result.edges().stream().filter(e -> WikiEdgeEvidence.LABEL.equals(e.label())).count();
    }

    private static final class Source implements MeaningSource {
        final Map<String, List<HomonymResolver.Meaning>> meanings = new HashMap<>();
        int searches;
        int details;
        RuntimeException searchFailure;
        RuntimeException detailsFailure;

        Source() {}

        Source(String word, String fragment) {
            meanings.put(word, List.of(new HomonymResolver.Meaning(word, fragment)));
        }

        @Override public List<HomonymResolver.Meaning> findMeanings(String word) {
            searches++;
            if (searchFailure != null) throw searchFailure;
            return meanings.getOrDefault(word, List.of());
        }

        @Override public WikipediaClient.WikiData details(HomonymResolver.Meaning meaning) {
            details++;
            if (detailsFailure != null) throw detailsFailure;
            return MeaningSource.super.details(meaning);
        }
    }

    private static final class CountingNlp extends OpenNlpEngine {
        final Map<String, Integer> calls = new HashMap<>();
        Throwable failure;

        @Override List<ConceptEntity> extractNouns(String text, BooleanSupplier cancelled) {
            calls.merge(text, 1, Integer::sum);
            if ("Python.".equals(text)) {
                if (failure instanceof RuntimeException runtime) throw runtime;
                if (failure instanceof Error error) throw error;
            }
            return super.extractNouns(text, cancelled);
        }

        Map<String, Integer> callsOtherThan(String text) {
            var filtered = new HashMap<>(calls);
            filtered.remove(text);
            return filtered;
        }
    }

    private static Edge edge(ConceptGraphPipeline.Result result, String first, String second) {
        var names = result.nodes().stream().collect(Collectors.toMap(n -> n.id(), n -> n.value()));
        return result.edges().stream().filter(e -> Set.of(first, second).equals(
                Set.of(names.get(e.sourceConceptId()), names.get(e.targetConceptId())))).findFirst().orElseThrow();
    }
}
