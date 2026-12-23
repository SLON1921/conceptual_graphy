package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.shared.PageRange;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class SubjectIndex {
    private static final int MAX_LINE_CHARS = 4096;
    private static final long AMBIGUOUS = 0;
    private static final long UNCONFIRMED = -1;
    private static final Pattern SEPARATOR = Pattern.compile("[–—]|(?<=\\h)-(?=\\h)");
    private static final Pattern PAGES = Pattern.compile("\\h*([0-9]+)(?:\\h*[-–—]\\h*([0-9]+))?\\h*");

    record Occurrence(long conceptId, int start, int end) {}
    record Evidence(String term, int page) {}
    record Result(boolean paginationAvailable, int recognized, int confirmed, int terms, int unchecked, int notFound,
                  List<Evidence> evidence, Set<Long> conceptIds) {}
    private record PageNumbers(int first, int last) {}
    private record Entry(String term, List<PageNumbers> pages) {}

    private static final class Matches {
        final TreeMap<Integer, Long> pages = new TreeMap<>();
        Long commonId;

        void add(int page, long id) {
            pages.merge(page, id, SubjectIndex::combineIds);
            commonId = commonId == null ? id : combineIds(commonId, id);
        }

        long matchingId(List<PageNumbers> ranges, long confirmedId) {
            if (commonId != AMBIGUOUS) return combineIds(commonId, confirmedId);
            long id = confirmedId;
            for (PageNumbers range : ranges) {
                for (long pageId : pages.subMap(range.first(), true, range.last(), true).values()) {
                    id = combineIds(id, pageId);
                    if (id == AMBIGUOUS) return id;
                }
            }
            return id;
        }
    }

    private SubjectIndex() {}

    static Result verify(String index, String text, List<PageRange> pages, List<Occurrence> occurrences,
                         Runnable checkCancelled) {
        boolean available = validMap(pages, text.length(), checkCancelled);
        Map<String, Matches> mentions = null;
        int recognized = 0, confirmed = 0, unchecked = 0, notFound = 0;
        Set<Evidence> evidence = new LinkedHashSet<>();
        Map<String, Long> termIds = new HashMap<>();
        var lines = index.lines().iterator();
        while (lines.hasNext()) {
            checkCancelled.run();
            String line = lines.next();
            if (line.isBlank()) continue;
            Entry entry = parse(line);
            if (entry == null) {
                unchecked++;
                continue;
            }
            recognized++;
            if (!available) {
                unchecked++;
                continue;
            }
            if (mentions == null) mentions = bySpelling(text, pages, occurrences, checkCancelled);
            Matches matches = mentions.get(entry.term());
            int page = matches == null ? 0 : firstMatchingPage(entry.pages(), matches);
            if (page == 0) {
                notFound++;
                continue;
            }
            confirmed++;
            evidence.add(new Evidence(entry.term(), page));
            long previousId = termIds.getOrDefault(entry.term(), UNCONFIRMED);
            if (previousId != AMBIGUOUS) {
                termIds.put(entry.term(), matches.matchingId(entry.pages(), previousId));
            }
        }
        Set<Long> confirmedIds = new HashSet<>(termIds.values());
        confirmedIds.remove(AMBIGUOUS);
        return new Result(available, recognized, confirmed, termIds.size(), unchecked, notFound,
                List.copyOf(evidence), Set.copyOf(confirmedIds));
    }

    private static long combineIds(long first, long second) {
        if (first == UNCONFIRMED) return second;
        return first == second || second == UNCONFIRMED ? first : AMBIGUOUS;
    }

    private static Entry parse(String line) {
        if (line.length() > MAX_LINE_CHARS) return null;
        var separator = SEPARATOR.matcher(line);
        if (!separator.find()) return null;
        String term = SectionTerms.normalize(line.substring(0, separator.start()));
        if (term.isEmpty() || term.codePoints().noneMatch(Character::isLetter)) return null;
        List<PageNumbers> pages = new ArrayList<>();
        for (String part : line.substring(separator.end()).split(",", -1)) {
            var matcher = PAGES.matcher(part);
            if (!matcher.matches()) return null;
            try {
                int first = Integer.parseInt(matcher.group(1));
                int last = matcher.group(2) == null ? first : Integer.parseInt(matcher.group(2));
                if (first < 1 || last < first) return null;
                pages.add(new PageNumbers(first, last));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new Entry(term, pages);
    }

    private static boolean validMap(List<PageRange> pages, int length, Runnable checkCancelled) {
        int previousEnd = 0;
        for (PageRange range : pages) {
            checkCancelled.run();
            if (range.start() < previousEnd || range.end() < range.start() || range.end() > length) return false;
            previousEnd = range.end();
        }
        return !pages.isEmpty();
    }

    private static Map<String, Matches> bySpelling(String text, List<PageRange> pages, List<Occurrence> occurrences,
                                                   Runnable checkCancelled) {
        Map<String, Matches> mentions = new HashMap<>();
        for (Occurrence occurrence : occurrences) {
            checkCancelled.run();
            int start = occurrence.start(), end = occurrence.end();
            if (start < 0 || end <= start || end > text.length() || end - start > MAX_LINE_CHARS
                    || !SectionTerms.hasBoundaries(text, start, end)) continue;
            int page = pageContaining(pages, start, end);
            if (page > 0) {
                String term = SectionTerms.normalize(text.substring(start, end));
                mentions.computeIfAbsent(term, key -> new Matches()).add(page, occurrence.conceptId());
            }
        }
        return mentions;
    }

    private static int pageContaining(List<PageRange> pages, int start, int end) {
        int low = 0, high = pages.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (pages.get(mid).end() <= start) low = mid + 1;
            else high = mid;
        }
        if (low == pages.size()) return 0;
        PageRange page = pages.get(low);
        return start >= page.start() && end <= page.end() ? low + 1 : 0;
    }

    private static int firstMatchingPage(List<PageNumbers> ranges, Matches matches) {
        for (PageNumbers range : ranges) {
            Integer page = matches.pages.ceilingKey(range.first());
            if (page != null && page <= range.last()) return page;
        }
        return 0;
    }
}
