package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.core.errors.AppExceptionHandler;
import ru.conceptgraph.modules.infrastructure.service.TikaParserEngine;
import ru.conceptgraph.shared.ConceptEntity;
import ru.conceptgraph.shared.EntityType;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

class AnalysisTest {
    @TempDir Path temp;
    static final AnalysisService.Progress QUIET = new AnalysisService.Progress() {
        public void textExtracted(int i, int total) {}
        public void searchStarted() {}
        public void log(String message) {}
    };

    @Test void positionsAndSections() throws Exception {
        var file = Files.writeString(temp.resolve("example.txt"),
                "  Java Git\nПредметный указатель\nГранит\nСПИСОК ЛИТЕРАТУРЫ\nАтлас");
        String text = new TikaParserEngine().parseFile(file);
        assertEquals(2, text.indexOf("Java"));
        assertFalse(text.contains("Гранит"));
        var words = new OpenNlpEngine().extractNouns(text);
        assertEquals(List.of(2, 7), words.stream().map(n -> n.startChar()).toList());
        assertTrue(words.stream().allMatch(n -> n.type() == EntityType.TECHNOLOGY));
    }

    @Test void ambiguousInitials() {
        var extractor = new PersonExtractor();
        var people = extractor.extractPersons("Александр Орлов. Алексей Орлов. А.Орлов.");
        assertEquals(3, people.stream().map(p -> p.key()).distinct().count());
        assertEquals(1, extractor.extractPersons("А.Орлов. Алексей Орлов.").stream()
                .map(p -> p.key()).distinct().count());
    }

    @Test void calendar() {
        assertEquals(List.of("2000-02-29"), new DateExtractor()
                .extractDates("29.02.1900 31.04.2024 29.02.2000 31 февраля 2026 года")
                .stream().map(d -> d.normalized()).toList());
    }

    @Test void mixedFolder() throws Exception {
        var nested = Files.createDirectory(temp.resolve("nested"));
        var valid = Files.writeString(nested.resolve("example.txt"), "Java Git");
        Files.createFile(temp.resolve("empty.txt"));
        Files.writeString(temp.resolve("broken.pdf"), "not a pdf");
        var files = AnalysisService.supportedFiles(temp.toFile());
        assertEquals(3, files.size());
        files.add(valid.toFile());
        var result = new AnalysisService().analyze(files, false, QUIET);
        assertEquals(1, result.documents().size());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("broken.pdf")));
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("empty.txt")));
        assertEquals(1, result.edges().size());
    }

    @Test void sectionOrderAndTail() {
        var parts = TikaParserEngine.splitSections("вода\r\nСписок литературы:\r\nКнига\r\nИНДЕКС\r\nАлмаз");
        assertEquals("вода\r\n", parts.main());
        assertEquals("Книга", parts.bibliography().strip());
        assertEquals("Алмаз", parts.index().strip());
    }

    @Test void noEdgesAcrossDocumentBoundaries() throws Exception {
        var a = Files.writeString(temp.resolve("first.txt"), "Java");
        var b = Files.writeString(temp.resolve("second.txt"), "Git");
        var result = new AnalysisService().analyze(List.of(a.toFile(), b.toFile()), false, QUIET);
        assertEquals(2, result.nodes().size());
        assertTrue(result.edges().isEmpty());
    }

    @Test void offsetsRemainAbsoluteAcrossBlocks() {
        String text = " ".repeat(4100) + "Java Git";
        var words = new OpenNlpEngine().extractNouns(text);
        assertEquals(List.of(4100, 4105), words.stream().map(n -> n.startChar()).toList());
        for (var node : words) assertEquals(node.value(), text.substring(node.startChar(), node.endChar()));
    }

    @Test void wordDistancesDetermineRelativeWeights() throws Exception {
        var texts = List.of("  Java,             Git!", "Java\nGit", "Programming — быстро работает с Python", "Git и Python");
        var concepts = List.of(List.of("Java", "Git"), List.of("Java", "Git"),
                List.of("Programming", "Python"), List.of("Git", "Python"));
        var files = new ArrayList<File>();
        for (int d = 0; d < texts.size(); d++) {
            files.add(Files.writeString(temp.resolve("doc" + d + ".txt"), texts.get(d)).toFile());
        }
        var result = new AnalysisService().analyze(files, false, QUIET);
        assertFalse(result.savedToDb());
        var nodes = result.nodes().stream().collect(Collectors.toMap(n -> n.id(), Function.identity()));
        var weights = result.edges().stream().collect(Collectors.toMap(
                e -> Set.of(nodes.get(e.sourceConceptId()).value(), nodes.get(e.targetConceptId()).value()),
                e -> e.weight()));
        assertEquals(1.0, weights.get(Set.of("Java", "Git")), 1e-12);
        assertEquals(1.0 / 5, weights.get(Set.of("Programming", "Python")), 1e-12);
        assertEquals(1.0 / 3, weights.get(Set.of("Git", "Python")), 1e-12);

        for (int d = 0; d < texts.size(); d++) {
            int doc = d;
            var input = result.inputs().get(d);
            assertEquals(files.get(d).getName(), input.name());
            assertEquals(texts.get(d), input.text().stripTrailing());
            for (String concept : concepts.get(d)) {
                var matching = result.mentions().stream()
                        .filter(m -> m.doc() == doc && nodes.get(m.nodeId()).value().equals(concept)).toList();
                assertEquals(1, matching.size());
                int start = matching.getFirst().start();
                assertEquals(texts.get(d).indexOf(concept), start);
                assertEquals(concept, input.text().substring(start, start + concept.length()));
            }
        }
    }

    @Test void reportsInvalidOffsetAndSkipsItWhenBuildingEdges() {
        var nlp = new OpenNlpEngine() {
            @Override
            List<ConceptEntity> extractNouns(String text, BooleanSupplier cancelled) {
                return List.of(new ConceptEntity("Java", EntityType.TECHNOLOGY, 0, 4),
                        new ConceptEntity("Git", EntityType.TECHNOLOGY, 5, 8),
                        new ConceptEntity("Python", EntityType.TECHNOLOGY, 4, 5));
            }
        };
        var pipeline = new ConceptGraphPipeline(nlp, new AppExceptionHandler(), ignored -> {});
        var result = pipeline.process("bad-offset.txt", "bad-offset.txt", 8, "Java Git");
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("[Рёбра] bad-offset.txt")
                && e.contains("первое смещение 4")));
        assertEquals(3, result.mentions().size());
        assertEquals(1, result.edges().size());
        var invalid = result.nodes().stream().filter(n -> n.value().equals("Python")).findFirst().orElseThrow();
        assertEquals(4, invalid.startChar());
        assertNotEquals(invalid.id(), result.edges().getFirst().sourceConceptId());
        assertNotEquals(invalid.id(), result.edges().getFirst().targetConceptId());
    }

    @Test void earlyCancellation() {
        var service = new AnalysisService();
        service.cancel();
        assertNull(service.analyze(List.of(), false, QUIET));
    }

    @Test void resolvesUniqueInitialsAcrossDocuments() throws Exception {
        assertPeopleAcrossDocuments("Александр Суворов", "А.Суворов.", Map.of("А.Суворов", "Александр Суворов"));
    }

    @Test void keepsAmbiguousInitialsAcrossDocuments() throws Exception {
        assertPeopleAcrossDocuments("Александр Суворов", "Алексей Суворов. А.Суворов.",
                Map.of("Алексей Суворов", "Алексей Суворов", "А.Суворов", "А. Суворов"));
    }

    @Test void keepsConflictingPatronymicsAsDistinctGraphNodes() throws Exception {
        assertPeopleAcrossDocuments("Александр Васильевич Суворов", "Александр Викторович Суворов. А.В. Суворов.",
                Map.of("Александр Викторович Суворов", "Александр Викторович Суворов", "А.В. Суворов", "А.В. Суворов"));
    }

    private void assertPeopleAcrossDocuments(String fullName, String second, Map<String, String> secondNames)
            throws Exception {
        String date = "5 июня 2026 году";
        var a = Files.writeString(temp.resolve("a.txt"), "  " + fullName + ". Java " + date + ".").toFile();
        var b = Files.writeString(temp.resolve("b.txt"), "  " + second + " Git").toFile();
        var namesByDocument = Map.of(a.getName(), Map.of(fullName, fullName), b.getName(), secondNames);
        var expectedFrequency = namesByDocument.values().stream().flatMap(names -> names.values().stream())
                .collect(Collectors.groupingBy(Function.identity(), Collectors.summingInt(name -> 1)));
        for (var order : List.of(List.of(a, b), List.of(b, a))) {
            var result = new AnalysisService().analyze(order, false, QUIET);
            assertFalse(result.savedToDb());
            var nodes = result.nodes().stream().collect(Collectors.toMap(n -> n.id(), Function.identity()));
            var personFrequency = nodes.values().stream().filter(n -> n.type() == EntityType.PERSON)
                    .collect(Collectors.toMap(n -> n.value(), n -> result.frequency().get(n.id())));
            assertEquals(expectedFrequency, personFrequency);
            var personMentions = result.mentions().stream()
                    .filter(m -> nodes.get(m.nodeId()).type() == EntityType.PERSON).toList();
            assertEquals(1 + secondNames.size(), personMentions.size());
            for (var report : result.documents()) {
                assertEquals(namesByDocument.get(report.name()).size(), report.persons());
            }
            for (int d = 0; d < result.inputs().size(); d++) {
                int doc = d;
                var input = result.inputs().get(d);
                for (var expected : namesByDocument.get(input.name()).entrySet()) {
                    int start = input.text().indexOf(expected.getKey());
                    var matching = personMentions.stream().filter(m -> m.doc() == doc && m.start() == start).toList();
                    assertEquals(1, matching.size());
                    var mention = matching.getFirst();
                    var node = nodes.get(mention.nodeId());
                    assertEquals(expected.getValue(), node.value());
                    if (personMentions.stream().filter(m -> m.nodeId() == node.id()).findFirst().orElseThrow().equals(mention)) {
                        assertEquals(expected.getKey(), input.text().substring(node.startChar(), node.endChar()));
                    }
                }
            }
            assertFalse(result.edges().isEmpty());
            assertTrue(result.edges().stream().allMatch(e -> nodes.containsKey(e.sourceConceptId())
                    && nodes.containsKey(e.targetConceptId())));
            assertEquals(1, result.dates().size());
            var found = result.dates().getFirst();
            assertEquals(a.getName(), found.document());
            assertEquals("2026-06-05", found.date().normalized());
            var input = result.inputs().stream().filter(i -> i.name().equals(a.getName())).findFirst().orElseThrow();
            assertEquals(date, input.text().substring(found.date().startChar(), found.date().endChar()));
        }
    }
}
