package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import ru.conceptgraph.modules.analytics.service.GraphBuilder;
import ru.conceptgraph.modules.analytics.service.GraphBuilder.OccurrenceInfo;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WordPositionsTest {
    @Test void adjacentWordsAlwaysGiveHalfWeight() {
        for (String text : List.of("Git Java", "Programming Java", "Git             Java", "Git, Java!", "Java\nGit")) {
            int second = text.indexOf("Java") == 0 ? text.indexOf("Git") : text.indexOf("Java");
            assertArrayEquals(new int[]{0, 1}, indices(text, 0, second));
            assertEquals(0.5, weight(occurrences(text, second), 1), 1e-12);
        }
    }

    @Test void countsWordsThatAreNotGraphNodes() {
        var conjunction = occurrences("Git и Java", 6);
        var builder = new GraphBuilder();
        assertTrue(builder.buildGraph(1L, conjunction, 1, Set.of(), 1).isEmpty());
        assertEquals(1.0 / 3, weight(conjunction, 2), 1e-12);
        String text = "Git быстро работает с Java";
        int java = text.indexOf("Java");
        assertArrayEquals(new int[]{0, 4}, indices(text, 0, java));
        assertEquals(1.0 / 5, weight(occurrences(text, java), 4), 1e-12);
    }

    @Test void mapsUtf16OffsetsInUnicodeWordsAndNames() {
        String text = " 0001, Cafe\u0301, дата-центр О’Коннор d'Artagnan co‐op non‑breaking OʼNeil — "
                + "Александр Васильевич Суворов, А.В., 29.02, 𐐀2!";
        var starts = List.of("0001", "Cafe", "дата", "центр", "О’", "Коннор", "d'", "Artagnan", "co‐", "op",
                "non‑", "breaking", "Oʼ", "Neil", "Александр", "Васильевич", "Суворов", "А.", "В.", "29", "02", "𐐀", "2!");
        int[] offsets = starts.stream().mapToInt(text::indexOf).toArray();
        assertArrayEquals(new int[]{0, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15, 15},
                indices(text, offsets));
        assertArrayEquals(new int[]{0, 1, 2, 3}, indices("a--b — c 'd'", 0, 3, 7, 10));
    }

    @Test void invalidOffsetsHaveNoWordIndex() {
        String text = "𐐀, A";
        int missing = WordPositions.NO_WORD;
        assertArrayEquals(new int[]{missing, 0, missing, missing, missing, 1, 1, missing, missing},
                indices(text, -1, 0, 1, 2, 3, 4, 4, 5, 100));
    }

    @Test void checksCancellationDuringLongRunsWithoutWordBoundaries() {
        for (String run : List.of(" ", "x")) {
            var checks = new AtomicInteger();
            String text = run.repeat(1 << 20) + "Java";
            assertThrows(CancellationException.class,
                    () -> WordPositions.indicesAt(text, new int[]{text.length() - 4}, () -> {
                        if (checks.incrementAndGet() == 2) throw new CancellationException();
                    }));
        }
    }

    private static int[] indices(String text, int... offsets) {
        return WordPositions.indicesAt(text, offsets, () -> {});
    }

    private static List<OccurrenceInfo> occurrences(String text, int secondOffset) {
        int[] mapped = indices(text, 0, secondOffset);
        return List.of(new OccurrenceInfo(1L, mapped[0]), new OccurrenceInfo(2L, mapped[1]));
    }

    private static double weight(List<OccurrenceInfo> occurrences, int threshold) {
        var edges = new GraphBuilder().buildGraph(1L, occurrences, threshold, Set.of(), 1);
        assertEquals(1, edges.size());
        return edges.getFirst().weight();
    }
}
