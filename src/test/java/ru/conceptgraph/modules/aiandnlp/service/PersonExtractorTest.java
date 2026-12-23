package ru.conceptgraph.modules.aiandnlp.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PersonExtractorTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Александр Васильевич Суворов;Александр Петрович Суворов | Александр Васильевич Суворов;Александр Петрович Суворов
            А.В. Суворов;А.П. Суворов | А.В. Суворов;А.П. Суворов
            Александр Васильевич Суворов;А.В. Суворов;Суворов А.В. | Александр Васильевич Суворов;Александр Васильевич Суворов;Александр Васильевич Суворов
            Александр Васильевич Суворов;Александр Петрович Суворов;А.Суворов | Александр Васильевич Суворов;Александр Петрович Суворов;А. Суворов
            Александр Васильевич Суворов;Александр Викторович Суворов;А.В. Суворов | Александр Васильевич Суворов;Александр Викторович Суворов;А.В. Суворов
            Александр Суворов;А.Суворов;Суворов А. | Александр Суворов;Александр Суворов;Александр Суворов
            Александр Суворов;Алексей Суворов;А.Суворов | Александр Суворов;Алексей Суворов;А. Суворов
            Александр Суворов;Александр Васильевич Суворов;А.Суворов | Александр Васильевич Суворов;Александр Васильевич Суворов;Александр Васильевич Суворов
            Александр Суворов;Александр Васильевич Суворов;Александр Викторович Суворов;А.Суворов | Александр Суворов;Александр Васильевич Суворов;Александр Викторович Суворов;А. Суворов
            М.В. Ломоносова;Михаил Васильевич Ломоносов | Михаил Васильевич Ломоносов;Михаил Васильевич Ломоносов
            Александр Суворов;А.П. Суворов | Александр Суворов;А.П. Суворов
            Александр Васильевич Суворов;А.П. Суворов | Александр Васильевич Суворов;А.П. Суворов
            А. Суворов;А.В. Суворов;А.П. Суворов | А. Суворов;А.В. Суворов;А.П. Суворов
            """)
    void preservesIdentityAndSpans(String surfaces, String canonicalNames) {
        List<String> expected = List.of(canonicalNames.split(";"));
        String[] parts = surfaces.split(";");
        String input = "  " + Arrays.stream(parts).map(part -> part.endsWith(".") ? part : part + ".")
                .collect(Collectors.joining(" ")) + "  ";
        var mentions = new PersonExtractor().extractPersons(input);
        assertEquals(expected, mentions.stream().map(PersonExtractor.PersonMention::canonical).toList());
        assertEquals(expected.stream().distinct().count(), mentions.stream().map(PersonExtractor.PersonMention::key)
                .distinct().count());
        int next = 0;
        for (int i = 0; i < parts.length; i++) {
            var mention = mentions.get(i);
            int start = input.indexOf(parts[i], next);
            assertEquals(start, mention.startChar());
            assertEquals(start + parts[i].length(), mention.endChar());
            assertEquals(parts[i], input.substring(mention.startChar(), mention.endChar()));
            assertEquals(parts[i], mention.text());
            for (int j = 0; j < i; j++) {
                assertEquals(expected.get(j).equals(expected.get(i)), mentions.get(j).key().equals(mention.key()));
            }
            next = mention.endChar();
        }
    }
}
