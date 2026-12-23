package ru.conceptgraph.modules.aiandnlp.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ищет даты в тексте: «12.10.2026», «12 октября 2026 г.», «октябрь 2026», «1941 год», «в 1812 г.».
 */
public class DateExtractor {

    /** Найденная дата: как написано в тексте, в нормальном виде (2026-10-12 / 2026-10 / 1941) и позиции */
    public record DateMention(String text, String normalized, int startChar, int endChar) {
    }

    // Корни месяцев: «октябр» подходит под «октябрь», «октября», «октябре»
    private static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("январ", 1), Map.entry("феврал", 2), Map.entry("март", 3),
            Map.entry("апрел", 4), Map.entry("ма", 5), Map.entry("июн", 6),
            Map.entry("июл", 7), Map.entry("август", 8), Map.entry("сентябр", 9),
            Map.entry("октябр", 10), Map.entry("ноябр", 11), Map.entry("декабр", 12)
    );
    private static final String MONTH =
            "(январ[ьяе]|феврал[ьяе]|март[ае]?|апрел[ьяе]|ма[йяе]|июн[ьяе]|июл[ьяе]|август[ае]?|сентябр[ьяе]|октябр[ьяе]|ноябр[ьяе]|декабр[ьяе])";
    private static final String TOKEN_CHAR = "[\\p{L}\\p{M}\\p{Nd}]";
    private static final String TOKEN_START = "(?<!" + TOKEN_CHAR + ")";
    private static final String TOKEN_END = "(?!" + TOKEN_CHAR + ")";
    private static final String NUMBER_START = TOKEN_START + "(?<!\\p{Nd}[./])";
    private static final String NUMBER_END = TOKEN_END + "(?![./]\\p{Nd})";
    private static final String NUMBER = "(\\d++)";
    private static final String YEAR_WORD = "год[ау]?" + TOKEN_END;
    private static final String YEAR_SUFFIX = "(?:г\\.|" + YEAR_WORD + ")";
    // Три и более цифр после месяца считаем кандидатом в год. Более короткое число
    // становится кандидатом только с суффиксом, иначе оно может быть днём следующей даты.
    private static final String YEAR_CANDIDATE = "(?:\\d{3,}+|\\d{1,2}+(?=\\s*" + YEAR_SUFFIX + "))";
    private static final String YEAR_TAIL = "(?:\\s*" + YEAR_SUFFIX + "|" + NUMBER_END + ")";
    private static final int TEXT_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    // 12.10.2026, 1.5.1945, 12/10/2026
    private static final Pattern NUMERIC = Pattern.compile(
            NUMBER_START + NUMBER + "[./]" + NUMBER + "[./]" + NUMBER + NUMBER_END);
    // 12 октября 2026 г. / 9 мая 1945 года / 12 октября (без года)
    private static final Pattern DAY_MONTH_YEAR = Pattern.compile(
            NUMBER_START + NUMBER + "\\s+" + MONTH + TOKEN_END
                    + "(?:\\s+(" + YEAR_CANDIDATE + ")" + YEAR_TAIL + "|(?!\\s+" + YEAR_CANDIDATE + "))",
            TEXT_FLAGS);
    // октябрь 2026 / в мае 1945 г.
    private static final Pattern MONTH_YEAR = Pattern.compile(
            TOKEN_START + MONTH + "\\s+" + NUMBER + YEAR_TAIL, TEXT_FLAGS);
    // 1941 год / в 1812 г. / 2026 году — голое число без «год» не берём, это может быть что угодно
    private static final Pattern YEAR = Pattern.compile(
            NUMBER_START + "(\\d{3,4})\\s*(?:гг?\\.|" + YEAR_WORD + ")", TEXT_FLAGS);

    public List<DateMention> extractDates(String text) {
        List<DateMention> result = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return result;
        }

        // Порядок важен: сначала полные даты, потом короткие. Короткий шаблон не должен
        // ещё раз найти «2026 г.» внутри уже найденного «12 октября 2026 г.»
        var occupied = new java.util.BitSet();
        Matcher m = NUMERIC.matcher(text);
        while (m.find()) {
            int day = component(m.group(1));
            int month = component(m.group(2));
            if (isValid(day, month, m.group(3))) {
                add(result, occupied, m, String.format("%s-%02d-%02d", m.group(3), month, day));
            } else {
                occupied.set(m.start(), m.end());
            }
        }

        m = DAY_MONTH_YEAR.matcher(text);
        while (m.find()) {
            int day = component(m.group(1));
            int month = monthNumber(m.group(2));
            if (isValid(day, month, m.group(3))) {
                String year = m.group(3) != null ? m.group(3) : "????";
                add(result, occupied, m, String.format("%s-%02d-%02d", year, month, day));
            } else {
                occupied.set(m.start(), m.end());
            }
        }

        m = MONTH_YEAR.matcher(text);
        while (m.find()) {
            if (isValidYear(m.group(2))) {
                add(result, occupied, m, String.format("%s-%02d", m.group(2), monthNumber(m.group(1))));
            } else {
                occupied.set(m.start(), m.end());
            }
        }

        m = YEAR.matcher(text);
        while (m.find()) {
            String year = m.group(1);
            if (Integer.parseInt(year) > 0) add(result, occupied, m, year);
        }

        result.sort(Comparator.comparingInt(DateMention::startChar));
        return result;
    }

    /** Добавляет дату, если она не пересекается с уже найденной (более полной) */
    private void add(List<DateMention> result, java.util.BitSet occupied, Matcher m, String normalized) {
        int next = occupied.nextSetBit(m.start());
        if (next >= 0 && next < m.end()) return;
        occupied.set(m.start(), m.end());
        result.add(new DateMention(m.group(), normalized, m.start(), m.end()));
    }

    private int monthNumber(String word) {
        String lower = word.toLowerCase();
        // «ма» короче остальных корней, поэтому сначала ищем самый длинный подходящий корень
        String best = null;
        for (String root : MONTHS.keySet()) {
            if (lower.startsWith(root) && (best == null || root.length() > best.length())) {
                best = root;
            }
        }
        return best == null ? 0 : MONTHS.get(best);
    }

    private boolean isValid(int day, int month, String year) {
        if (year != null && !isValidYear(year)) return false;
        int y = year == null ? 2000 : Integer.parseInt(year);
        return month >= 1 && month <= 12 && java.time.YearMonth.of(y, month).isValidDay(day);
    }

    private static boolean isValidYear(String year) {
        return year.length() == 4 && !year.equals("0000");
    }

    private static int component(String digits) {
        return digits.length() <= 2 ? Integer.parseInt(digits) : 0;
    }
}
