package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import ru.conceptgraph.shared.PageRange;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SubjectIndexTest {
    @Test void parsesSimpleRangesAndCountsInvalidLinesWithoutExpandingNumbers() {
        String text = "Java Git градиентный  спуск Ёлка";
        String index = """
                JAVA — 1
                Git - 2, 1
                ГРАДИЕНТНЫЙ СПУСК – 1–3
                Елка — 1-2147483647
                Java — 0
                Java — -1
                Java — 2–1
                Java — 2147483648
                Java — 1, -2
                Java — 1,
                Java — 1–2–3
                неполная запись
                """;
        var result = SubjectIndex.verify(index, text, List.of(new PageRange(0, text.length())),
                List.of(new SubjectIndex.Occurrence(1, 0, 4), new SubjectIndex.Occurrence(2, 5, 8),
                        new SubjectIndex.Occurrence(3, 9, 27), new SubjectIndex.Occurrence(4, 28, text.length())),
                () -> {});
        assertEquals(4, result.recognized());
        assertEquals(4, result.confirmed());
        assertEquals(8, result.unchecked());
        assertEquals(Set.of(1L, 2L, 3L, 4L), result.conceptIds());
    }

    @Test void requiresWholeMentionWithinOnePage() {
        String text = "JavaScript Java Git";
        var pages = List.of(new PageRange(0, 13), new PageRange(13, 16), new PageRange(16, 19));
        var mentions = List.of(new SubjectIndex.Occurrence(1, 0, 4),
                new SubjectIndex.Occurrence(2, 0, 10), new SubjectIndex.Occurrence(3, 11, 15),
                new SubjectIndex.Occurrence(4, 16, 19));
        var result = SubjectIndex.verify("Java — 1–3\nGit — 2\nGit — 3\nJavaScript — 1", text, pages,
                mentions, () -> {});
        assertEquals(2, result.notFound());
        assertEquals(List.of(new SubjectIndex.Evidence("git", 3), new SubjectIndex.Evidence("javascript", 1)),
                result.evidence());
        assertEquals(Set.of(2L, 4L), result.conceptIds());
    }

    @Test void tracksFinalIdsAndSuppressesAmbiguousSpelling() {
        String text = "Java Java Git";
        var pages = List.of(new PageRange(0, 5), new PageRange(5, 13));
        var mentions = List.of(new SubjectIndex.Occurrence(11, 0, 4),
                new SubjectIndex.Occurrence(12, 5, 9), new SubjectIndex.Occurrence(13, 10, 13));
        var onePage = SubjectIndex.verify("Java — 1\nJava — 1\nGit — 2", text, pages, mentions, () -> {});
        assertEquals(3, onePage.confirmed());
        assertEquals(2, onePage.terms());
        assertEquals(Set.of(11L, 13L), onePage.conceptIds());
        var ambiguous = SubjectIndex.verify("Java — 1\nJava — 2\nGit — 2", text, pages, mentions, () -> {});
        assertEquals(3, ambiguous.confirmed());
        assertEquals(Set.of(13L), ambiguous.conceptIds());
        var range = SubjectIndex.verify("Java — 1–2", text, pages, mentions, () -> {});
        assertEquals(1, range.confirmed());
        assertTrue(range.conceptIds().isEmpty());
    }

    @Test void invalidMapCannotConfirmAndTheIndexCanBeCancelled() {
        var invalid = SubjectIndex.verify("Java — 1", "Java", List.of(new PageRange(0, 5)),
                List.of(new SubjectIndex.Occurrence(1, 0, 4)), () -> {});
        assertFalse(invalid.paginationAvailable());
        assertEquals(1, invalid.unchecked());
        String longIndex = "Java — 1–2147483647\n".repeat(10_000) + "x".repeat(8000);
        var longResult = SubjectIndex.verify(longIndex, "Java", List.of(new PageRange(0, 4)),
                List.of(new SubjectIndex.Occurrence(1, 0, 4)), () -> {});
        assertEquals(10_000, longResult.confirmed());
        assertEquals(1, longResult.unchecked());
        assertEquals(1, longResult.evidence().size());
        var calls = new AtomicInteger();
        assertThrows(CancellationException.class, () -> SubjectIndex.verify(longIndex, "Java", List.of(),
                List.of(), () -> {
                    if (calls.incrementAndGet() == 20) throw new CancellationException();
                }));
    }
}
