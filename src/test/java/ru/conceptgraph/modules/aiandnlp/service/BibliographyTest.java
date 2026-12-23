package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import ru.conceptgraph.shared.ConceptEntity;
import ru.conceptgraph.shared.EntityType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BibliographyTest {
    @TempDir Path temp;
    private static final HomonymResolver.Meaning ISLAND = new HomonymResolver.Meaning("Java (остров)", "океан вулкан");
    private static final HomonymResolver.Meaning LANGUAGE = new HomonymResolver.Meaning("Java (язык)", "виртуальная машина");
    private static final HomonymResolver.Meaning DISAMBIGUATION =
            new HomonymResolver.Meaning("Java (значения)", "виртуальная машина компилятор");

    @Test void usesCompleteTermAndPreservesOrdinarySentenceChoice() {
        var source = new FakeSource(List.of(ISLAND, LANGUAGE, DISAMBIGUATION));
        var logs = new ArrayList<String>();
        var result = pipeline(source, logs).processAll(List.of(
                input("bibliography", "Java.", "[1] jAvA — виртуальная машина. Александр Суворов. 12 мая 2025 года."),
                input("sentence", "Java, океан.", "1. Java — виртуальная машина."),
                input("unrelated", "Java.", "1) JavaScript, XJava, non-Java — виртуальная машина.")));
        assertEquals(List.of("Java (язык)", "Java (остров)", "Java"), values(result));
        assertEquals(1, source.searches);
        assertEquals(List.of(ISLAND), source.details);
        assertEquals(3, result.mentions().size());
        assertTrue(result.dates().isEmpty());
        assertEquals(1, result.wikipedia().bibliographySelected());
        assertTrue(logs.stream().anyMatch(line -> line.contains("из них по библиографии 1")));
        assertEquals(-1, result.articles().get(result.nodes().getFirst().id()).linksCount());
    }

    @Test void combinesTheSentenceWithRelevantLinesAndIgnoresDuplicateEvidence() {
        var source = new FakeSource(List.of(ISLAND, LANGUAGE));
        var result = pipeline(source, new ArrayList<>()).processAll(List.of(
                input("winner", "Java, океан машина.", "1. Java — виртуальная\n2. Java — виртуальная"),
                input("tie", "Java, океан машина.", "1. Java — виртуальная\n2. Java — виртуальная\n3. Java — вулкан"),
                input("zero", "Java.", "1. Java — справочник.")));
        assertEquals(List.of("Java (язык)", "Java"), values(result));
        assertEquals(1, result.frequency().get(result.nodes().getFirst().id()));
        assertEquals(2, result.frequency().get(result.nodes().getLast().id()));
        assertEquals(1, source.searches);
        assertTrue(source.details.isEmpty());
    }

    @Test void fallsBackConservativelyForLongSectionsAndLateConflictingLines() {
        var source = new FakeSource(List.of(ISLAND, LANGUAGE));
        String distinct = IntStream.range(0, 16).mapToObj(i -> "Java — машина, изд. " + i + "\n")
                .collect(java.util.stream.Collectors.joining());
        for (String section : List.of(distinct + "Java — океан",
                "Java — машина\nJava — океан " + "x".repeat(4096),
                "Java — машина\n" + "x".repeat(128 * 1024))) {
            var result = pipeline(source, new ArrayList<>()).processAll(List.of(input("long", "Java.", section)));
            assertEquals(List.of("Java"), values(result));
        }
        assertEquals(3, source.searches);
        assertTrue(source.details.isEmpty());
    }

    @Test void doesNotSelectMissingUnrelatedOrDisambiguationArticles() {
        for (List<HomonymResolver.Meaning> candidates : List.of(
                List.<HomonymResolver.Meaning>of(), List.of(DISAMBIGUATION),
                List.of(new HomonymResolver.Meaning("JavaScript (язык)", "виртуальная машина")))) {
            var source = new FakeSource(candidates);
            assertEquals(List.of("Java"), values(pipeline(source, new ArrayList<>()).processAll(List.of(
                    input("missing", "Java.", "Java — виртуальная машина компилятор")))));
            assertEquals(1, source.searches);
            assertTrue(source.details.isEmpty());
        }
        var failed = new AtomicInteger();
        MeaningSource source = ignored -> {
            failed.incrementAndGet();
            throw new IllegalStateException("Сбой Wikipedia");
        };
        assertEquals(List.of("Java"), values(pipeline(source, new ArrayList<>()).processAll(List.of(
                input("offline", "Java.", "Java — виртуальная машина")))));
        assertEquals(1, failed.get());
    }

    @Test void matchesAbbreviationsAndFullPhrasesAndStaysOfflineWhenDisabled() throws Exception {
        var parsed = Bibliography.parse("[2] МИЭТ, Ёлка и градиентный  спуск\n3. МИЭТовский", () -> {});
        assertEquals("\nмиэт, елка и градиентный спуск", parsed.relatedContext("миэт", () -> {}));
        assertEquals("\nмиэт, елка и градиентный спуск", parsed.relatedContext("градиентный спуск", () -> {}));
        assertEquals("", parsed.relatedContext("градиент", () -> {}));
        var file = Files.writeString(temp.resolve("offline.txt"), "  Java.\nСписок литературы\n1. Java — машина.");
        var service = new AnalysisService(() -> {
            throw new AssertionError("Wikipedia was enabled");
        });
        var result = service.analyze(List.of(file.toFile()), false, AnalysisTest.QUIET);
        assertEquals(List.of("Java"), values(result));
        assertEquals(2, result.mentions().getFirst().start());
        assertTrue(result.articles().isEmpty());
    }

    private static ConceptGraphPipeline pipeline(MeaningSource source, List<String> logs) {
        var nlp = new OpenNlpEngine() {
            @Override
            List<ConceptEntity> extractNouns(String text, BooleanSupplier cancelled) {
                return Pattern.compile("\\bJava\\b").matcher(text).results()
                        .map(m -> new ConceptEntity(m.group(), EntityType.TECHNOLOGY, m.start(), m.end())).toList();
            }
        };
        return new ConceptGraphPipeline(nlp, null, logs::add).withMeaningSource(source);
    }

    private static ConceptGraphPipeline.DocumentInput input(String name, String text, String bibliography) {
        return new ConceptGraphPipeline.DocumentInput(name, name, 0, text, "", bibliography);
    }

    private static List<String> values(ConceptGraphPipeline.Result result) {
        return result.nodes().stream().map(ConceptEntity::value).toList();
    }

    private static final class FakeSource implements MeaningSource {
        final List<HomonymResolver.Meaning> candidates;
        final List<HomonymResolver.Meaning> details = new ArrayList<>();
        int searches;

        FakeSource(List<HomonymResolver.Meaning> candidates) {
            this.candidates = candidates;
        }

        @Override public List<HomonymResolver.Meaning> findMeanings(String word) {
            searches++;
            return candidates;
        }

        @Override public WikipediaClient.WikiData details(HomonymResolver.Meaning meaning) {
            details.add(meaning);
            return MeaningSource.super.details(meaning);
        }
    }
}
