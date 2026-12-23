package ru.conceptgraph.modules.analytics.service;

import ru.conceptgraph.shared.Edge;
import ru.conceptgraph.modules.analytics.shared.QualityMetrics;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;


public class QualityEvaluator {
    private record Pair(long low, long high) {}

    private static Set<Pair> pairs(Collection<Edge> edges) {
        Set<Pair> result = new HashSet<>();
        for (Edge edge : edges) {
            long a = edge.sourceConceptId(), b = edge.targetConceptId();
            result.add(new Pair(Math.min(a, b), Math.max(a, b)));
        }
        return result;
    }


    /**
     * Вычисляет Precision, Recall и F1-Score на основе сравнения
     * графа системы и золотого стандарта (эталона).
     *
     * @param systemEdges Ребра, сгенерированные программой
     * @param goldStandard Ребра, размеченные вручную (эталон)
     * @return Объект с рассчитанными метриками
     */

    public QualityMetrics evaluate(Collection<Edge> systemEdges, Collection<Edge> goldStandard) {
        if (goldStandard == null || goldStandard.isEmpty()) {
            return new QualityMetrics(0.0,0.0,0.0);
        }
        if (systemEdges == null || systemEdges.isEmpty()) {
            return new QualityMetrics(0.0,0.0,0.0);
        }

        Set<Pair> systemSet = pairs(systemEdges);
        Set<Pair> goldSet = pairs(goldStandard);

        long truePositives = systemSet.stream().filter(goldSet::contains).count();

        double precision = (double) truePositives / systemSet.size();
        double recall = (double) truePositives / goldSet.size();

        double f1Score = (precision+recall)>0
                ? 2*(precision*recall) / (precision+recall)
                :0.0;
        return new QualityMetrics(precision,recall,f1Score);
    }

}
