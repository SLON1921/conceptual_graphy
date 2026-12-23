package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit regression against the unchanged CG-11 HTML and PDF fixtures. */
class ControlDocumentsIT {
    @Test void htmlAndPdfWithoutWikipedia() throws Exception {
        var input = Path.of(System.getProperty("conceptgraph.controlInput", "CG_CHECK/input"));
        var files = List.of(input.resolve("nested/city.pdf").toFile(), input.resolve("river.html").toFile());
        var result = new AnalysisService(() -> fail("Wikipedia is disabled"))
                .analyze(files, false, AnalysisTest.QUIET);
        assertAll(
                () -> assertEquals(25, result.nodes().size()),
                () -> assertEquals(34, result.mentions().size()),
                () -> assertEquals(92, result.edges().size()),
                () -> assertTrue(result.articles().isEmpty()),
                () -> assertTrue(result.edges().stream().noneMatch(edge -> WikiEdgeEvidence.LABEL.equals(edge.label()))));
        List<Object> graph = new ArrayList<>();
        graph.add(result.nodes());
        graph.add(new TreeMap<>(result.frequency()));
        graph.add(result.mentions());
        graph.add(result.edges());
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(graph.toString().getBytes(UTF_8)));
        System.out.println("CONTROL nodes=25 occurrences=34 edges=92 wikiLabels=0 graphSha256=" + hash);
        String expected = System.getProperty("conceptgraph.controlGraphSha256");
        if (expected != null) assertEquals(expected, hash);
    }
}
