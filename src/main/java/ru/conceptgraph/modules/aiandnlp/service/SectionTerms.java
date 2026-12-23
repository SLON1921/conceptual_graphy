package ru.conceptgraph.modules.aiandnlp.service;

import java.util.Locale;
import java.util.regex.Pattern;

final class SectionTerms {
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");

    private SectionTerms() {}

    static String normalize(String text) {
        return WHITESPACE.matcher(text.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" ").strip();
    }

    static boolean hasBoundaries(String text, int start, int end) {
        return (start == 0 || !touchesToken(text, start, true))
                && (end == text.length() || !touchesToken(text, end, false));
    }

    static boolean contains(String text, String term) {
        if (term.isEmpty()) return false;
        for (int start = text.indexOf(term); start >= 0; start = text.indexOf(term, start + 1)) {
            if (hasBoundaries(text, start, start + term.length())) return true;
        }
        return false;
    }

    private static boolean isTokenCharacter(int ch) {
        int type = Character.getType(ch);
        return (Character.isLetterOrDigit(ch) && ch != 'ʼ') || ch == '_'
                || type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    private static boolean touchesToken(String text, int boundary, boolean before) {
        int adjacent = before ? text.codePointBefore(boundary) : text.codePointAt(boundary);
        if (isTokenCharacter(adjacent)) return true;
        if ("-‐‑'’ʼ".indexOf(adjacent) < 0) return false;
        return before ? boundary > 1 && isTokenCharacter(text.codePointBefore(boundary - 1))
                : boundary + 1 < text.length() && isTokenCharacter(text.codePointAt(boundary + 1));
    }
}
