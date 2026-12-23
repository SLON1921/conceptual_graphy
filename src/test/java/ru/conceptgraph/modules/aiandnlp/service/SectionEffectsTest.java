package ru.conceptgraph.modules.aiandnlp.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SectionEffectsTest {
    @TempDir Path temp;

    @Test void confirmedPdfPairGainsWeightAgainstOtherEdge() throws Exception {
        Path pdf = pdf(temp.resolve("pairs.pdf"), List.of(
                List.of("Java и Git и Python."),
                List.of("Git.", "Предметный указатель", "Java — 1", "Git — 2")));
        var result = new AnalysisService().analyze(List.of(pdf.toFile()), false, AnalysisTest.QUIET);
        // Java–Git = 1/3*1.5 + 1/6*1.5; Git–Python = 1/3 + 1/2.
        var weights = weights(result);
        assertEquals(1.0, weights.get(Set.of("Git", "Python")), 1e-12);
        assertEquals(0.9, weights.get(Set.of("Java", "Git")), 1e-12);
    }

    @Test void bibliographyResolvesAWordWithoutAnExtraLookup() {
        var pipeline = new ConceptGraphPipeline(new OpenNlpEngine(), null, ignored -> {});
        var result = pipeline.withMeaningSource(word -> List.of(
                new HomonymResolver.Meaning("Java (остров)", "океан вулкан"),
                new HomonymResolver.Meaning("Java (язык)", "виртуальная машина")
        )).processAll(List.of(new ConceptGraphPipeline.DocumentInput(
                "java.txt", "java.txt", 0, "Java.", "", "1. Java — виртуальная машина")));
        assertEquals(List.of("Java (язык)"), result.nodes().stream().map(n -> n.value()).toList());
    }

    @Test void boostIsAppliedOnlyInTheDocumentWithBothConfirmations() throws Exception {
        var plain = Files.writeString(temp.resolve("other.txt"), "Java и Git.");
        for (var index : List.of(List.of("Java — 1", "Git — 2", "Java — 1", "Git — 1"),
                List.of("Java — 1", "Git — 3"), List.of("Java — 2", "Git — 3"))) {
            var secondPage = new java.util.ArrayList<>(List.of("Git.", "Индекс"));
            secondPage.addAll(index);
            var pdf = pdf(temp.resolve("pairs.pdf"), List.of(List.of("Java и Git и Python."), secondPage));
            var result = new AnalysisService().analyze(List.of(pdf.toFile(), plain.toFile()), false, AnalysisTest.QUIET);
            var weights = weights(result);
            assertEquals(1.0, weights.get(Set.of("Java", "Git")), 1e-12);
            // PDF raw Java–Git is 1/2 or 3/4. The TXT contribution is 1/3; Git–Python is 5/6.
            assertEquals(index.size() == 4 ? 10.0 / 13 : 1.0, weights.get(Set.of("Git", "Python")), 1e-12);
        }
    }

    @Test void confirmedTermsDoNotCreateAnEdgeBeyondTenWords() throws Exception {
        var pdf = pdf(temp.resolve("distant.pdf"), List.of(
                List.of("Java " + "и ".repeat(10) + "Git.", "Индекс", "Java — 1", "Git — 1")));
        var result = new AnalysisService().analyze(List.of(pdf.toFile()), false, AnalysisTest.QUIET);
        assertEquals(2, result.nodes().size());
        assertTrue(result.edges().isEmpty());
    }

    static Map<Set<String>, Double> weights(ConceptGraphPipeline.Result result) {
        var names = result.nodes().stream().collect(Collectors.toMap(n -> n.id(), n -> n.value()));
        return result.edges().stream().collect(Collectors.toMap(
                e -> Set.of(names.get(e.sourceConceptId()), names.get(e.targetConceptId())), e -> e.weight()));
    }

    static Path pdf(Path path, List<List<String>> pages) throws Exception {
        try (var document = new PDDocument();
             var fontData = PDType0Font.class.getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
            var font = PDType0Font.load(document, fontData);
            for (var lines : pages) {
                var page = new PDPage();
                document.addPage(page);
                if (lines.isEmpty()) continue;
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(font, 12);
                    stream.setLeading(16);
                    stream.newLineAtOffset(45, 730);
                    for (String line : lines) {
                        stream.showText(line);
                        stream.newLine();
                    }
                    stream.endText();
                }
            }
            document.save(path.toFile());
        }
        return path;
    }
}
