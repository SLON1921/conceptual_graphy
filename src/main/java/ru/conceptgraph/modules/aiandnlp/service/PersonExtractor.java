package ru.conceptgraph.modules.aiandnlp.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Находит упоминания людей и разрешает неполные записи по именам текущей коллекции.
 */
public class PersonExtractor {

    /**
     * Одно упоминание человека в тексте.
     *
     * @param canonical общее имя для всех записей этого человека («Михаил Ломоносов»)
     * @param key       ключ группировки после разрешения инициалов
     */
    public record PersonMention(String text, String canonical, String key, int startChar, int endChar) {
    }

    private static final String UPPER = "[А-ЯЁ]";
    private static final String WORD = UPPER + "[а-яё]+";
    private static final String SURNAME = UPPER + "[а-яё]{2,}(?:-" + UPPER + "[а-яё]+)?";
    private static final String PATRONYMIC = UPPER + "[а-яё]+(?:ич(?:а|у|ем|е|ом)?|(?:вн|ичн)(?:а|ы|е|у|ой|ою))";

    // М. Ломоносов / М.В. Ломоносов / М. В. Ломоносов
    private static final Pattern INITIALS_SURNAME = Pattern.compile(
            "(?<![\\p{L}])(" + UPPER + ")\\.\\s?(?:(" + UPPER + ")\\.\\s?)?(" + SURNAME + ")");
    // Ломоносов М.В. / Ломоносов М. В.
    private static final Pattern SURNAME_INITIALS = Pattern.compile(
            "(?<![\\p{L}])(" + SURNAME + ")\\s(" + UPPER + ")\\.(?:\\s?(" + UPPER + ")\\.)?");
    // Михаил Ломоносов / Михаил Васильевич Ломоносов (имя проверяется по словарю)
    private static final Pattern NAME_SURNAME = Pattern.compile(
            "(?<![\\p{L}])(" + WORD + ")\\s+(?:(" + PATRONYMIC + ")\\s+)?(" + SURNAME + ")");

    // Типичные окончания фамилий: Петров, Ковалева, Пушкин, Достоевский, Толстая
    private static final Pattern SURNAME_SUFFIX = Pattern.compile(
            ".*(ов|ев|ёв|ин|ын|ск|цк)(а|ой|у|ым|ом|е|ых|ий|ая|ого|ой)?$|.*(ский|цкий|ская|цкая)$");
    // У фамилий этого типа сохраняем суффикс фамилии: Ломоносов / Ломоносова.
    private static final Pattern POSSESSIVE_SURNAME = Pattern.compile("(.+(?:ов|ев|ёв|ин|ын))(?:а|у|ым|ом|е|ой|ою)?");

    private record Name(String firstName, String firstInitial, String patronymic, String secondInitial, String surname) {
        String familyKey() {
            Matcher inflected = POSSESSIVE_SURNAME.matcher(surname);
            String family = inflected.matches() ? inflected.group(1).toLowerCase(Locale.ROOT).replace('ё', 'е')
                    : RussianMorphology.stemKey(surname);
            return family + "|" + firstInitial;
        }

        // Сравниваем записи с совпадающими ключом фамилии и первым инициалом.
        boolean refines(Name other) {
            boolean addsDetail = (other.firstName == null && firstName != null)
                    || (other.secondInitial == null && secondInitial != null)
                    || (other.patronymic == null && patronymic != null);
            return addsDetail
                    && (other.firstName == null || other.firstName.equals(firstName))
                    && (other.secondInitial == null || other.secondInitial.equals(secondInitial))
                    && (other.patronymic == null || other.patronymic.equals(patronymic));
        }

        String canonical() {
            if (firstName != null) {
                return firstName + (patronymic == null ? " " : " " + patronymic + " ") + surname;
            }
            return firstInitial + "." + (secondInitial == null ? "" : secondInitial + ".") + " " + surname;
        }
    }

    record Raw(String text, int start, int end, Name name) {
    }

    public List<PersonMention> extractPersons(String text) {
        return resolve(List.of(detect(text))).getFirst();
    }

    List<Raw> detect(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        List<Raw> raws = new ArrayList<>();

        Matcher m = NAME_SURNAME.matcher(text);
        while (m.find()) {
            String first = m.group(1);
            String surname = m.group(3);
            // «Иван Пётр» — два имени, а «Иван Петров» — имя и фамилия (у «Петров» основа как у «Пётр»)
            if (EntityDictionaries.isFirstName(first)
                    && (!EntityDictionaries.isFirstName(surname) || SURNAME_SUFFIX.matcher(surname).matches())) {
                String patronymic = m.group(2);
                raws.add(new Raw(m.group(), m.start(), m.end(), new Name(first, first.substring(0, 1), patronymic,
                        patronymic == null ? null : patronymic.substring(0, 1), surname)));
            }
        }
        m = INITIALS_SURNAME.matcher(text);
        while (m.find()) {
            raws.add(new Raw(m.group(), m.start(), m.end(), new Name(null, m.group(1), null, m.group(2), m.group(3))));
        }
        m = SURNAME_INITIALS.matcher(text);
        while (m.find()) {
            raws.add(new Raw(m.group(), m.start(), m.end(), new Name(null, m.group(2), null, m.group(3), m.group(1))));
        }

        // Пересекающиеся находки: оставляем более длинную
        raws.sort(Comparator.comparingInt(Raw::start).thenComparing(r -> -(r.end() - r.start())));
        List<Raw> mentions = new ArrayList<>();
        int lastEnd = -1;
        for (Raw raw : raws) {
            if (raw.start() >= lastEnd) {
                mentions.add(raw);
                lastEnd = raw.end();
            }
        }

        return mentions;
    }

    List<List<PersonMention>> resolve(List<List<Raw>> documents) {
        Map<String, Set<Name>> families = new HashMap<>();
        for (var document : documents) {
            for (Raw raw : document) {
                families.computeIfAbsent(raw.name().familyKey(), k -> new HashSet<>()).add(raw.name());
            }
        }

        Map<Name, String> labels = new HashMap<>();
        for (var family : families.values()) {
            for (Name name : family) {
                var candidates = family.stream().filter(candidate -> candidate.refines(name)).toList();
                // Промежуточная запись не конкурирует с полным именем, которое её уточняет.
                var best = candidates.stream()
                        .filter(candidate -> candidates.stream().noneMatch(other -> other.refines(candidate)))
                        .limit(2).toList();
                labels.put(name, (best.size() == 1 ? best.getFirst() : name).canonical());
            }
        }

        return documents.stream().map(document -> document.stream().map(raw -> {
            String canonical = labels.get(raw.name());
            // Локальные и постоянные ID графа используют то же значение.
            return new PersonMention(raw.text(), canonical, canonical, raw.start(), raw.end());
        }).toList()).toList();
    }
}
