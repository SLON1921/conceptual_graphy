package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DateExtractorTest {
    @ParameterizedTest
    @ValueSource(strings = {"На складе 2 майки и 3 маяка.", "В комнате 5 мартеновских печей.",
            "29.02.1900", "31.04.2024", "31 февраля 2026 года", "12 мая 20260 года", "12 мая 26 года",
            "31.04.2024 года", "29.02.20240 года", "123.02.2024 года", "код29.02.2024", "29.02.2024кг",
            "123 мая 2024 года", "12 мая 2026кг", "октябрь 20260 года", "в 2024 годовой ведомости"})
    void rejectsInvalidDatesAndPartialMatches(String text) {
        assertTrue(new DateExtractor().extractDates(text).isEmpty());
    }

    @Test
    void standaloneYearMustBePositiveAndCanHaveThreeDigits() {
        String text = "0000 год. 000 г. В 988 году.";
        assertEquals(List.of(new DateExtractor.DateMention("988 году", "988", text.indexOf("988"), text.length() - 1)),
                new DateExtractor().extractDates(text));
    }

    @Test
    void preservesFormatsAndOffsetsWithoutOverlaps() {
        String text = "  (3 мая 2024 года), 5 июня 2026 г.; 29.02.2024, 29 февраля; "
                + "октябрь 2026, в 2024 году; 5 июня 2026 году, октябрь 2026 году; "
                + "7/10/2026, 1812г., 1941 гг., 3 МАЯ 2024г., 7 мая 8 июня.";
        List<String> surfaces = List.of("3 мая 2024 года", "5 июня 2026 г.", "29.02.2024", "29 февраля",
                "октябрь 2026", "2024 году", "5 июня 2026 году", "октябрь 2026 году",
                "7/10/2026", "1812г.", "1941 гг.", "3 МАЯ 2024г.", "7 мая", "8 июня");
        var dates = new DateExtractor().extractDates(text);
        assertEquals(List.of("2024-05-03", "2026-06-05", "2024-02-29", "????-02-29", "2026-10", "2024",
                        "2026-06-05", "2026-10", "2026-10-07", "1812", "1941", "2024-05-03", "????-05-07", "????-06-08"),
                dates.stream().map(DateExtractor.DateMention::normalized).toList());
        int next = 0;
        for (int i = 0; i < surfaces.size(); i++) {
            var date = dates.get(i);
            String surface = surfaces.get(i);
            int start = text.indexOf(surface, next);
            assertEquals(start, date.startChar());
            assertEquals(start + surface.length(), date.endChar());
            assertEquals(surface, text.substring(date.startChar(), date.endChar()));
            assertEquals(surface, date.text());
            next = date.endChar();
        }
    }
}
