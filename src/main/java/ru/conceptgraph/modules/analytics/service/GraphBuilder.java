package ru.conceptgraph.modules.analytics.service;

import ru.conceptgraph.shared.Edge;

import java.util.*;


public class GraphBuilder {

    /** Индекс слова в основном тексте одного документа, начиная с нуля. */
    public record OccurrenceInfo(Long conceptId, int wordIndex) {}

    /**
     * Суммирует вклады пар вхождений внутри одного документа. Вклад равен {@code 1 / (1 + distance)}
     * и усиливается, если оба понятия подтверждены указателем. Конвейер нормализует веса
     * после суммирования по документам, чтобы сохранить общий масштаб.
     *
     * @param documentId         ID обрабатываемого документа
     * @param occurrences        Список всех вхождений понятий в данном документе
     * @param wordThresholdN     Максимальная разность индексов слов включительно, допускается расстояние ноль
     * @param indexConceptIds    Набор ID понятий, которые были одновременно обнаружены в вырезанном «Предметном указателе»
     * @param boostFactor        Коэффициент динамического усиления веса (например, 1.5 или 2.0) для элементов из предметного указателя
     * @return Список построенных и взвешенных ребер графа
     */
    public List<Edge> buildGraph(Long documentId,
                                 List<OccurrenceInfo> occurrences,
                                 int wordThresholdN,
                                 Set<Long> indexConceptIds,
                                 double boostFactor) {

        if (occurrences == null || occurrences.size() < 2) {
            return Collections.emptyList();
        }

        List<OccurrenceInfo> sortedOccurrences = new ArrayList<>(occurrences);
        sortedOccurrences.sort(Comparator.comparingInt(OccurrenceInfo::wordIndex));

        // Карта для агрегации весов между парами вершин (чтобы не дублировать ребра A->B и B->A)
        // Ключ: уникальный идентификатор пары (комбинация меньшего и большего ID)
        Map<String, EdgeAccumulator> edgeMap = new HashMap<>();

        // После выхода за порог все следующие позиции для occA тоже будут за окном.
        for (int i = 0; i < sortedOccurrences.size(); i++) {
            OccurrenceInfo occA = sortedOccurrences.get(i);

            for (int j = i + 1; j < sortedOccurrences.size(); j++) {
                OccurrenceInfo occB = sortedOccurrences.get(j);

                long distance = (long) occB.wordIndex() - occA.wordIndex();
                if (distance > wordThresholdN) break;
                if (occA.conceptId().equals(occB.conceptId())) continue;

                double baseWeight = 1.0 / (1.0 + distance);
                if (indexConceptIds != null && indexConceptIds.contains(occA.conceptId())
                        && indexConceptIds.contains(occB.conceptId())) {
                    baseWeight *= boostFactor;
                }

                long minId = Math.min(occA.conceptId(), occB.conceptId());
                long maxId = Math.max(occA.conceptId(), occB.conceptId());
                String pairKey = minId + "_" + maxId;
                edgeMap.computeIfAbsent(pairKey, k -> new EdgeAccumulator(minId, maxId)).addWeight(baseWeight);
            }
        }

        List<Edge> finalEdges = new ArrayList<>();
        for (EdgeAccumulator acc : edgeMap.values()) {
            finalEdges.add(new Edge(acc.sourceId, acc.targetId, acc.totalWeight));
        }

        return finalEdges;
    }


    private static class EdgeAccumulator {
        final long sourceId;
        final long targetId;
        double totalWeight;

        EdgeAccumulator(long sourceId, long targetId) {
            this.sourceId = sourceId;
            this.targetId = targetId;
            this.totalWeight = 0.0;
        }

        void addWeight(double weight) {
            this.totalWeight += weight;
        }
    }
}
