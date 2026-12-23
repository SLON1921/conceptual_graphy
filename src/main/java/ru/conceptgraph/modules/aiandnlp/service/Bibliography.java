package ru.conceptgraph.modules.aiandnlp.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class Bibliography {
    private static final int MAX_SECTION_CHARS = 128 * 1024;
    private static final int MAX_RELATED_LINES = 16;
    private static final int MAX_CONTEXT_CHARS = 4096;
    private static final Pattern NUMBER = Pattern.compile("^\\h*(?:[0-9]+[.)]|\\[[0-9]+])\\h+");

    private final List<String> lines;

    private Bibliography(List<String> lines) {
        this.lines = lines;
    }

    static Bibliography parse(String text, Runnable checkCancelled) {
        if (text == null || text.length() > MAX_SECTION_CHARS) return new Bibliography(List.of());
        Set<String> entries = new LinkedHashSet<>();
        var lines = text.lines().iterator();
        while (lines.hasNext()) {
            checkCancelled.run();
            String entry = SectionTerms.normalize(NUMBER.matcher(lines.next()).replaceFirst(""));
            if (!entry.isEmpty()) entries.add(entry);
        }
        return new Bibliography(List.copyOf(entries));
    }

    String relatedContext(String term, Runnable checkCancelled) {
        StringBuilder context = new StringBuilder();
        int matches = 0;
        for (String line : lines) {
            checkCancelled.run();
            if (!SectionTerms.contains(line, term)) continue;
            if (++matches > MAX_RELATED_LINES || context.length() + 1 + line.length() > MAX_CONTEXT_CHARS) return "";
            context.append('\n').append(line);
        }
        return context.toString();
    }
}
