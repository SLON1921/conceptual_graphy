package ru.conceptgraph.modules.aiandnlp.service;

import java.util.Locale;

/** Итоги уточнения за один анализ. Попадания и промахи относятся к постоянному кэшу. */
public record WikipediaRecognition(boolean enabled, int selected, int noCandidates, int ambiguous,
                                   int budgetSkipped, int sourceFailed, int bibliographySelected,
                                   int detailErrors, Traffic traffic) {
    public record Traffic(int searchHttp, int detailsHttp, int searchHits, int searchMisses,
                          int detailHits, int detailMisses, int readErrors, int writeErrors) {
        static final Traffic EMPTY = new Traffic(0, 0, 0, 0, 0, 0, 0, 0);

        Traffic since(Traffic start, int articleWriteErrors) {
            return new Traffic(searchHttp - start.searchHttp, detailsHttp - start.detailsHttp,
                    searchHits - start.searchHits, searchMisses - start.searchMisses,
                    detailHits - start.detailHits, detailMisses - start.detailMisses,
                    readErrors - start.readErrors, writeErrors - start.writeErrors + articleWriteErrors);
        }
    }

    static final WikipediaRecognition DISABLED = new WikipediaRecognition(false, 0, 0, 0, 0, 0, 0, 0, Traffic.EMPTY);

    public int total() {
        return selected + noCandidates + ambiguous + budgetSkipped + sourceFailed;
    }

    String summary() {
        if (!enabled) return "[Wikipedia] Wikipedia выключена";
        String share = total() == 0 ? "" : String.format(Locale.ROOT, " (%.1f%% от %d вхождений)",
                100.0 * selected / total(), total());
        return "[Wikipedia] Вхождений " + total() + ", выбрано " + selected + share
                + ", из них по библиографии " + bibliographySelected + ", без кандидатов " + noCandidates
                + ", неоднозначных " + ambiguous + ", пропущено из-за бюджета " + budgetSkipped
                + ", сбой источника " + sourceFailed + ", ошибок подробностей " + detailErrors;
    }

    String cacheSummary() {
        return "[Wikipedia] HTTP поиск " + traffic.searchHttp + ", подробности " + traffic.detailsHttp
                + ", кэш поиска попаданий " + traffic.searchHits + ", промахов " + traffic.searchMisses
                + ", кэш подробностей попаданий " + traffic.detailHits + ", промахов " + traffic.detailMisses
                + ", WIKI_CACHE_READ " + traffic.readErrors + ", WIKI_CACHE_WRITE " + traffic.writeErrors;
    }

    static final class Counts {
        int selected;
        int noCandidates;
        int ambiguous;
        int budgetSkipped;
        int sourceFailed;
        int bibliographySelected;
        int detailErrors;
        int articleWriteErrors;

        WikipediaRecognition result(Traffic traffic) {
            return new WikipediaRecognition(true, selected, noCandidates, ambiguous, budgetSkipped,
                    sourceFailed, bibliographySelected, detailErrors, traffic);
        }
    }
}
