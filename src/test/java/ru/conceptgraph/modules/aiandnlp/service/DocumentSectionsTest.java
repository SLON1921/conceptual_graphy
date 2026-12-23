package ru.conceptgraph.modules.aiandnlp.service;

import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.conceptgraph.modules.infrastructure.service.TikaParserEngine;
import ru.conceptgraph.shared.PageRange;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DocumentSectionsTest {
    @TempDir Path temp;
    private final TikaParserEngine parser = new TikaParserEngine();

    @Test void physicalPdfPagesAreClippedAtFirstSection() throws Exception {
        var pdf = SectionEffectsTest.pdf(temp.resolve("index.pdf"), List.of(
                List.of("Java и Python."),
                List.of("Git.", "Индекс", "Java — 1", "Git — 2", "Java — 2", "Git — 4",
                        "Quartz — 2", "Python — 3"),
                List.of("Список литературы", "Basalt и Quartz, 2019.")));
        var parts = parser.parseSections(pdf);
        assertSameSections(legacySections(pdf), parts);
        assertEquals(3, parts.pages().size());
        int git = parts.main().indexOf("Git.");
        assertEquals(List.of(new PageRange(0, git - 2), new PageRange(git - 1, parts.main().length()),
                new PageRange(parts.main().length(), parts.main().length())), parts.pages());

        var result = analyze(pdf);
        assertFalse(result.savedToDb());
        assertEquals(parts.main(), result.inputs().getFirst().text());
        assertEquals(Set.of("Java", "Git", "Python"),
                Set.copyOf(result.nodes().stream().map(n -> n.value()).toList()));
        assertTrue(result.dates().isEmpty());
        var occurrences = result.nodes().stream()
                .map(n -> new SubjectIndex.Occurrence(n.id(), n.startChar(), n.endChar())).toList();
        var index = SubjectIndex.verify(parts.index(), parts.main(), parts.pages(), occurrences, () -> {});
        assertEquals(6, index.recognized());
        assertEquals(2, index.confirmed());
        assertEquals(2, index.terms());
        assertEquals(4, index.notFound());
        assertEquals(0, index.unchecked());
        assertEquals(List.of(new SubjectIndex.Evidence("java", 1), new SubjectIndex.Evidence("git", 2)), index.evidence());
    }

    @Test void emptyPhysicalPageDoesNotShiftFollowingPage() throws Exception {
        var pdf = SectionEffectsTest.pdf(temp.resolve("empty-between.pdf"), List.of(
                List.of("Java"), List.of(), List.of("Git"),
                List.of("Предметный указатель", "Git — 3", "Git — 2")));
        var parts = parser.parseSections(pdf);
        assertSameSections(legacySections(pdf), parts);
        assertEquals("\nJava\n\n\n\n\n\nGit\n\n\n\n", parts.main());
        assertEquals(List.of(new PageRange(0, 7), new PageRange(8, 9), new PageRange(10, 16),
                new PageRange(17, 18)), parts.pages());
        var git = new SubjectIndex.Occurrence(1, 11, 14);
        var index = SubjectIndex.verify(parts.index(), parts.main(), parts.pages(), List.of(git), () -> {});
        assertEquals(List.of(new SubjectIndex.Evidence("git", 3)), index.evidence());
        assertEquals(1, index.notFound());
    }

    @Test void htmlSectionOrderAndFakePaginationLeaveMainAnalysisIdentical() throws Exception {
        String main = "<div class='page'>Java и Git. На Java написали модуль.</div>";
        String index = "<h2>Предметный указатель</h2><p>Java — 1</p><p>Git — 1</p>";
        String bibliography = "<h2>Список литературы</h2><p>1. Atlas, 2019.</p>";
        var plain = html("plain.html", main);
        var baseline = analyze(plain);
        assertFalse(parser.parseSections(plain).hasIndex());
        for (String sections : List.of(index + bibliography, bibliography + index)) {
            var file = html("sections.html", main + sections);
            var parts = parser.parseSections(file);
            assertSameSections(legacySections(file), parts);
            assertTrue(parts.hasIndex());
            assertTrue(parts.pages().isEmpty());
            var result = analyze(file);
            assertEquals(baseline.inputs().getFirst().text(), result.inputs().getFirst().text());
            assertEquals(baseline.nodes(), result.nodes());
            assertEquals(baseline.mentions(), result.mentions());
            assertEquals(baseline.frequency(), result.frequency());
            assertEquals(SectionEffectsTest.weights(baseline), SectionEffectsTest.weights(result));
            assertTrue(result.dates().isEmpty());
            var diagnostics = SubjectIndex.verify(parts.index(), parts.main(), parts.pages(), List.of(), () -> {});
            assertFalse(diagnostics.paginationAvailable());
            assertEquals(2, diagnostics.recognized());
            assertEquals(2, diagnostics.unchecked());
            assertEquals(0, diagnostics.confirmed());
        }
        assertTrue(TikaParserEngine.splitSections("Java\nИндекс").hasIndex());
    }

    @Test void txtKeepsTheLeadingWhitespaceAndUtf16Positions() throws Exception {
        var file = Files.writeString(temp.resolve("offsets.txt"), "  Java Git\n");
        var parts = parser.parseSections(file);
        assertSameSections(legacySections(file), parts);
        assertTrue(parts.pages().isEmpty());
        assertEquals(List.of(2, 7), analyze(file).mentions().stream().map(m -> m.start()).toList());
    }

    private Path html(String name, String body) throws Exception {
        return Files.writeString(temp.resolve(name),
                "<!doctype html><html><head><meta charset='utf-8'></head><body>" + body + "</body></html>");
    }

    private static ConceptGraphPipeline.Result analyze(Path file) {
        return new AnalysisService().analyze(List.of(file.toFile()), false, AnalysisTest.QUIET);
    }

    private static TikaParserEngine.Sections legacySections(Path file) throws Exception {
        var old = new BodyContentHandler(-1);
        try (var stream = Files.newInputStream(file)) {
            new AutoDetectParser().parse(stream, old, new Metadata(), new ParseContext());
        }
        return TikaParserEngine.splitSections(old.toString());
    }

    private static void assertSameSections(TikaParserEngine.Sections old, TikaParserEngine.Sections current) {
        assertArrayEquals(old.main().getBytes(StandardCharsets.UTF_8), current.main().getBytes(StandardCharsets.UTF_8));
        assertEquals(old.index(), current.index());
        assertEquals(old.bibliography(), current.bibliography());
    }
}
