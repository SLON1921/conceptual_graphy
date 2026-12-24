package ru.conceptgraph.server;

import ru.conceptgraph.modules.aiandnlp.service.ConceptGraphPipeline;
import ru.conceptgraph.shared.EntityType;

import java.util.List;
import java.util.UUID;

/** HTTP-представление графа одного загруженного документа после подтверждения записи. */
public record AnalysisResponse(Document document, List<Node> nodes, List<GraphEdge> edges,
                               List<Occurrence> occurrences, Metrics metrics) {
    /** Внешний UUID загрузки. Размер файла задан в байтах, длина основного текста — в единицах UTF-16. */
    public record Document(UUID id, String name, long sizeBytes, int textLength) {}
    /** ID понятия сериализуется строкой. Диапазон первого вхождения в UTF-16 полуоткрытый. */
    public record Node(String id, String value, EntityType type, int startChar, int endChar, int frequency) {}
    public record GraphEdge(String id, String sourceId, String targetId, double weight, String label) {}
    /** Позиция — смещение от начала извлечённого основного текста в единицах UTF-16. */
    public record Occurrence(UUID documentId, String nodeId, int position) {}
    public record Metrics(int nodeCount, int edgeCount, int occurrenceCount, int personCount, int dateCount) {}

    static AnalysisResponse from(UUID id, ConceptGraphPipeline.Result result) {
        var input = result.inputs().getFirst();
        var report = result.documents().getFirst();
        var document = new Document(id, input.name(), input.size(), report.chars());
        var nodes = result.nodes().stream().map(node -> new Node(Long.toString(node.id()), node.value(),
                node.type(), node.startChar(), node.endChar(), result.frequency().get(node.id()))).toList();
        var edges = result.edges().stream().map(edge -> {
            String source = Long.toString(edge.sourceConceptId());
            String target = Long.toString(edge.targetConceptId());
            return new GraphEdge(source + ":" + target, source, target, edge.weight(), edge.label());
        }).toList();
        var occurrences = result.mentions().stream()
                .map(mention -> new Occurrence(id, Long.toString(mention.nodeId()), mention.start())).toList();
        var metrics = new Metrics(nodes.size(), edges.size(), occurrences.size(), report.persons(), report.dates());
        return new AnalysisResponse(document, nodes, edges, occurrences, metrics);
    }
}
