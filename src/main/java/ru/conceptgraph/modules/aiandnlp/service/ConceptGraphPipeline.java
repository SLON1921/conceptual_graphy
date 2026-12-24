package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.core.errors.AppExceptionHandler;
import ru.conceptgraph.modules.analytics.service.GraphBuilder;
import ru.conceptgraph.modules.infrastructure.repository.ConceptRepository;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.shared.ConceptEntity;
import ru.conceptgraph.shared.Edge;
import ru.conceptgraph.shared.EntityType;
import ru.conceptgraph.shared.PageRange;

import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/**
 * Общий конвейер JavaFX и HTTP. Из извлечённого текста получает понятия, имена и даты,
 * при включённой Wikipedia уточняет значения и строит рёбра по расстоянию между словами.
 *
 * <p>Понятия склеиваются по всем документам сразу: одно слово в разных падежах и в разных
 * файлах — один узел графа.</p>
 */
public class ConceptGraphPipeline {

    /** Вход конвейера. {@code path} — ключ хранения, {@code size} — размер файла в байтах. */
    public record DocumentInput(String name, String path, long size, String text, String index, String bibliography,
                                List<PageRange> pages, boolean hasIndex) {
        public DocumentInput {
            pages = List.copyOf(pages);
        }

        public DocumentInput(String name, String path, long size, String text, String index, String bibliography) {
            this(name, path, size, text, index, bibliography, List.of(), index != null && !index.isEmpty());
        }

        public DocumentInput(String name, String path, long size, String text) {
            this(name, path, size, text, "", "");
        }
    }

    /** Итог по одному документу для вкладки «Документы» */
    public record DocumentReport(String name, String path, int chars, int mentions, int persons,
                                 int dates, long millis) {
    }

    /** Дата, найденная в документе */
    public record DateFound(String document, DateExtractor.DateMention date) {
    }

    /**
     * Результат анализа.
     *
     * @param nodes       уникальные понятия (узлы графа); startChar/endChar — первое вхождение
     * @param frequency   сколько раз понятие встретилось во всех документах (по ID узла)
     * @param edges       рёбра графа между ID узлов
     * @param documents   отчёт по каждому документу
     * @param dates       все найденные даты
     * @param errors      ошибки этого запуска (БД, Википедия, построение рёбер)
     * @param stageMillis время по этапам, мс
     * @param savedToDb   true при подтверждённой записи с ID из PostgreSQL, иначе ID локальные (1..n)
     * @param inputs      сами документы с текстом (нужны смысловому графу)
     * @param mentions    все вхождения понятий: где именно в тексте стоит каждое
     */
    public record Result(List<ConceptEntity> nodes,
                         Map<Long, Integer> frequency,
                         List<Edge> edges,
                         List<DocumentReport> documents,
                         List<DateFound> dates,
                         List<String> errors,
                         Map<String, Long> stageMillis,
                         boolean savedToDb,
                         List<DocumentInput> inputs,
                         List<NodeMention> mentions,
                         Map<Long, WikipediaClient.WikiData> articles,
                         WikipediaRecognition wikipedia) {
        public Result(List<ConceptEntity> nodes, Map<Long, Integer> frequency, List<Edge> edges,
                      List<DocumentReport> documents, List<DateFound> dates, List<String> errors,
                      Map<String, Long> stageMillis, boolean savedToDb, List<DocumentInput> inputs,
                      List<NodeMention> mentions, Map<Long, WikipediaClient.WikiData> articles) {
            this(nodes, frequency, edges, documents, dates, errors, stageMillis, savedToDb, inputs, mentions,
                    articles, WikipediaRecognition.DISABLED);
        }

        public Result(List<ConceptEntity> nodes, Map<Long, Integer> frequency, List<Edge> edges,
                      List<DocumentReport> documents, List<DateFound> dates, List<String> errors,
                      Map<String, Long> stageMillis, boolean savedToDb, List<DocumentInput> inputs,
                      List<NodeMention> mentions) {
            this(nodes, frequency, edges, documents, dates, errors, stageMillis, savedToDb, inputs, mentions, Map.of());
        }
    }

    /** Вхождение узла. {@code doc} — индекс в inputs, {@code start} — смещение UTF-16 в основном тексте. */
    public record NodeMention(long nodeId, int doc, int start) {
    }

    /** Одно вхождение понятия в документ */
    private record Mention(int doc, String surface, EntityType type, int start, int end) {
    }

    /** Все вхождения одного понятия */
    private static final class Group {
        final List<Mention> mentions = new ArrayList<>();
        String fixedValue;       // для людей и омонимов значение задано заранее
        EntityType fixedType;
        HomonymResolver.Meaning meaning; // статья Википедии для wiki_cache (если нашлась)
        boolean meaningFromSearchOnly; // библиография использует уже загруженный фрагмент статьи
        ConceptEntity node;      // итоговый узел
    }

    /** Связь создаётся, если понятия стоят не дальше этого числа слов друг от друга */
    private static final int EDGE_WORD_THRESHOLD = 10;
    private static final double INDEX_BOOST_FACTOR = 1.5;

    private final OpenNlpEngine nlpEngine;
    private final GraphBuilder graphBuilder = new GraphBuilder();
    private final AppExceptionHandler exceptionHandler;
    private final ConceptRepository.ConnectionProvider connections;
    private final Consumer<String> log;
    private final PersonExtractor personExtractor = new PersonExtractor();
    private final DateExtractor dateExtractor = new DateExtractor();
    private final HomonymResolver homonymResolver = new HomonymResolver();
    private MeaningSource meaningSource;

    private List<String> errors;
    private java.util.function.BooleanSupplier cancelled = () -> false;

    ConceptGraphPipeline withCancellation(java.util.function.BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        return this;
    }

    private void checkCancelled() {
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
    }

    public ConceptGraphPipeline(OpenNlpEngine nlpEngine,
                                AppExceptionHandler exceptionHandler,
                                Consumer<String> log) {
        this(nlpEngine, exceptionHandler, log, ConnectionPool::getConnection);
    }

    ConceptGraphPipeline(OpenNlpEngine nlpEngine, AppExceptionHandler exceptionHandler,
                         Consumer<String> log, ConceptRepository.ConnectionProvider connections) {
        this.nlpEngine = nlpEngine;
        this.exceptionHandler = exceptionHandler;
        this.log = log;
        this.connections = connections;
    }

    /** Включает выбор значений омонимов (например, new WikipediaMeaningSource()); null — выключить */
    public ConceptGraphPipeline withMeaningSource(MeaningSource meaningSource) {
        this.meaningSource = meaningSource;
        return this;
    }

    public Result process(String name, String path, long size, String text) {
        return processAll(List.of(new DocumentInput(name, path, size, text)));
    }

    /**
     * Вычисляет граф в памяти, затем сохраняет документы, понятия, вхождения и рёбра
     * одной транзакцией. При ошибке JDBC возвращает граф с локальными ID.
     * Кэш выбранных статей обновляется после подтверждения записи графа.
     *
     * @throws CancellationException при обнаружении сигнала отмены
     */
    public synchronized Result processAll(List<DocumentInput> documents) {
        Instant selectedAt = Instant.now();
        var counts = new WikipediaRecognition.Counts();
        var wikiSource = meaningSource instanceof WikipediaMeaningSource wiki ? wiki : null;
        var initialTraffic = wikiSource == null ? WikipediaRecognition.Traffic.EMPTY : wikiSource.traffic();
        errors = new ArrayList<>();
        Map<String, Long> stageMillis = new LinkedHashMap<>();
        List<DocumentReport> reports = new ArrayList<>();
        List<DateFound> dates = new ArrayList<>();

        // 1. Люди, даты и существительные по каждому документу
        long t = System.currentTimeMillis();
        List<List<PersonExtractor.Raw>> detectedPersons = new ArrayList<>();
        for (DocumentInput doc : documents) {
            checkCancelled();
            detectedPersons.add(personExtractor.detect(doc.text()));
        }
        var personsByDocument = personExtractor.resolve(detectedPersons);

        Map<String, Group> groups = new LinkedHashMap<>();
        for (int d = 0; d < documents.size(); d++) {
            checkCancelled();
            long docStart = System.currentTimeMillis();
            DocumentInput doc = documents.get(d);
            String text = doc.text() == null ? "" : doc.text();

            List<PersonExtractor.PersonMention> persons = personsByDocument.get(d);
            List<DateExtractor.DateMention> docDates = dateExtractor.extractDates(text);
            List<ConceptEntity> nouns = nlpEngine.extractNouns(text, cancelled);
            var reserved = new java.util.BitSet();
            persons.forEach(p -> reserved.set(p.startChar(), p.endChar()));
            docDates.forEach(date -> reserved.set(date.startChar(), date.endChar()));

            for (PersonExtractor.PersonMention person : persons) {
                Group group = groups.computeIfAbsent("person:" + person.key(), k -> new Group());
                group.fixedValue = person.canonical();
                group.fixedType = EntityType.PERSON;
                group.mentions.add(new Mention(d, person.canonical(), EntityType.PERSON,
                        person.startChar(), person.endChar()));
            }
            int nounCount = 0;
            for (ConceptEntity noun : nouns) {
                // Части имён («Михаил», «Ломоносов») и дат («октября», «году») уже учтены целиком
                if (reserved.get(noun.startChar())) {
                    continue;
                }
                groups.computeIfAbsent("word:" + RussianMorphology.stemKey(noun.value()), k -> new Group())
                        .mentions.add(new Mention(d, noun.value(), noun.type(), noun.startChar(), noun.endChar()));
                nounCount++;
            }
            for (DateExtractor.DateMention date : docDates) {
                dates.add(new DateFound(doc.name(), date));
            }

            reports.add(new DocumentReport(doc.name(), doc.path(), text.length(), nounCount + persons.size(),
                    persons.size(), docDates.size(), System.currentTimeMillis() - docStart));
            log.accept(doc.name() + ": слов " + nounCount + ", людей " + persons.size() + ", дат " + docDates.size());
        }
        stageMillis.put("Извлечение (OpenNLP, люди, даты)", System.currentTimeMillis() - t);

        // 2. Омонимы: разные значения одного слова становятся разными узлами
        if (meaningSource != null) {
            t = System.currentTimeMillis();
            groups = splitHomonyms(groups, documents, counts);
            stageMillis.put("Омонимы (Википедия)", System.currentTimeMillis() - t);
        }
        log.accept("Уникальных понятий: " + groups.size());

        // 3. Значение и тип каждого узла (словари, люди, омонимы)
        t = System.currentTimeMillis();
        for (Group group : groups.values()) {
            group.node = buildNode(group);
        }
        stageMillis.put("Тип понятий (словари)", System.currentTimeMillis() - t);

        // Сначала полный граф на локальных ID. После commit заменяем все ID одновременно.
        Map<String, Long> localIds = new LinkedHashMap<>();
        for (Group group : groups.values()) {
            long id = localIds.computeIfAbsent(group.node.value(), key -> localIds.size() + 1L);
            group.node = withId(group.node, id);
        }
        t = System.currentTimeMillis();
        var wikiEvidence = meaningSource == null ? null : new WikiEdgeEvidence(nlpEngine, cancelled, this::checkCancelled);
        List<Edge> edges = buildEdges(groups, documents, wikiEvidence);
        stageMillis.put("Рёбра графа", System.currentTimeMillis() - t);

        t = System.currentTimeMillis();
        checkCancelled();
        var persisted = saveToDatabase(groups, documents, edges);
        boolean savedToDb = persisted != null;
        if (savedToDb) {
            for (Group group : groups.values()) {
                group.node = withId(group.node, persisted.ids().get(group.node.id()));
            }
            edges = persisted.edges();
        }
        stageMillis.put("База данных", System.currentTimeMillis() - t);

        Map<Long, WikipediaClient.WikiData> articles = new HashMap<>();
        var recognition = WikipediaRecognition.DISABLED;
        if (meaningSource != null) {
            t = System.currentTimeMillis();
            saveWikiCache(groups, articles, savedToDb, wikiEvidence, counts, selectedAt);
            var traffic = wikiSource == null ? WikipediaRecognition.Traffic.EMPTY : wikiSource.traffic();
            recognition = counts.result(traffic.since(initialTraffic, counts.articleWriteErrors));
            log.accept(recognition.cacheSummary());
            log.accept(wikiEvidence.summary());
            if (wikiEvidence.failed() > 0) {
                logError("[Подтверждение Wikipedia] Не удалось проверить фрагменты: " + wikiEvidence.failed());
            }
            wikiEvidence.example().ifPresent(e -> log.accept("[Подтверждение Wikipedia] Пример (локальные ID "
                    + e.pair().first() + "–" + e.pair().second() + ", документ №" + (e.document() + 1)
                    + ", источник ID " + e.sourceId() + "): " + e.url() + ", существительное «" + e.noun() + "»"));
            stageMillis.put("Кэш Википедии", System.currentTimeMillis() - t);
        }
        log.accept(recognition.summary());

        // Два разных ключа могут дать одно значение в БД (value UNIQUE) — тогда это один узел
        Map<Long, ConceptEntity> nodesById = new LinkedHashMap<>();
        Map<Long, Integer> frequency = new HashMap<>();
        for (Group group : groups.values()) {
            nodesById.putIfAbsent(group.node.id(), group.node);
            frequency.merge(group.node.id(), group.mentions.size(), Integer::sum);
        }
        List<ConceptEntity> nodes = new ArrayList<>(nodesById.values());

        List<NodeMention> mentions = new ArrayList<>();
        for (Group group : groups.values()) {
            for (Mention mention : group.mentions) {
                mentions.add(new NodeMention(group.node.id(), mention.doc(), mention.start()));
            }
        }

        return new Result(nodes, frequency, edges, reports, dates, errors, stageMillis, savedToDb,
                List.copyOf(documents), mentions, Map.copyOf(articles), recognition);
    }

    // ---------------------------------------------------------------- омонимы

    private Map<String, Group> splitHomonyms(Map<String, Group> groups, List<DocumentInput> documents,
                                             WikipediaRecognition.Counts counts) {
        Map<String, Group> result = new LinkedHashMap<>();
        Map<Integer, Bibliography> bibliographies = new HashMap<>();
        for (Map.Entry<String, Group> entry : groups.entrySet()) {
            checkCancelled();
            Group group = entry.getValue();
            if (group.fixedType == EntityType.PERSON) {
                result.put(entry.getKey(), group);
                continue;
            }
            String word = mostFrequentSurface(group);
            List<HomonymResolver.Meaning> meanings;
            try {
                meanings = meaningSource.findMeanings(word);
            } catch (CancellationException e) {
                throw e;
            } catch (RuntimeException e) {
                if (e instanceof WikipediaClient.BudgetExceededException) counts.budgetSkipped += group.mentions.size();
                else if (e instanceof WikipediaClient.ArticleNotFoundException) counts.noCandidates += group.mentions.size();
                else counts.sourceFailed += group.mentions.size();
                logWikipediaProblem(e);
                result.put(entry.getKey(), group);
                continue;
            }
            var candidates = HomonymResolver.matchingCandidates(word, meanings);
            if (candidates.isEmpty()) {
                counts.noCandidates += group.mentions.size();
                errors.add("[Нет статьи] " + word);
                result.put(entry.getKey(), group);
                continue;
            }
            if (candidates.size() == 1 && !candidates.getFirst().disambiguation()
                    && HomonymResolver.hasExactTitle(word, candidates.getFirst())) {
                group.meaning = candidates.getFirst();
                counts.selected += group.mentions.size();
                result.put(entry.getKey(), group);
                continue;
            }
            // Значение выбираем для каждого вхождения по его предложению
            Group unresolved = new Group();
            Map<Integer, Map<String, String>> relatedByDocument = new HashMap<>();
            for (Mention mention : group.mentions) {
                checkCancelled();
                var document = documents.get(mention.doc());
                String sentence = OpenNlpEngine.sentenceAround(document.text(), mention.start(), mention.end());
                HomonymResolver.Choice choice = homonymResolver.choose(word, sentence, candidates);
                boolean fromBibliography = false;
                String bibliographyText = document.bibliography();
                if (choice == null && bibliographyText != null && !bibliographyText.isEmpty()) {
                    var bibliography = bibliographies.computeIfAbsent(mention.doc(), d ->
                            Bibliography.parse(bibliographyText, this::checkCancelled));
                    var related = relatedByDocument.computeIfAbsent(mention.doc(), d -> new HashMap<>());
                    String context = related.computeIfAbsent(SectionTerms.normalize(mention.surface()),
                            term -> bibliography.relatedContext(term, this::checkCancelled));
                    if (!context.isEmpty()) {
                        var fallback = homonymResolver.choose(word, sentence + context, candidates);
                        if (fallback != null && exactArticleTerm(word, fallback.meaning().title())) {
                            choice = fallback;
                            fromBibliography = true;
                            counts.bibliographySelected++;
                        }
                    }
                }
                if (choice == null) {
                    counts.ambiguous++;
                    unresolved.mentions.add(mention);
                    result.putIfAbsent(entry.getKey(), unresolved);
                    continue;
                }
                String title = choice.meaning().title();
                counts.selected++;
                Group meaningGroup = result.computeIfAbsent(entry.getKey() + "#" + title, k -> new Group());
                meaningGroup.fixedValue = title;
                meaningGroup.fixedType = HomonymResolver.typeHint(title);
                meaningGroup.meaningFromSearchOnly = fromBibliography
                        && (meaningGroup.meaning == null || meaningGroup.meaningFromSearchOnly);
                meaningGroup.meaning = choice.meaning();
                meaningGroup.mentions.add(mention);
            }
            if (!unresolved.mentions.isEmpty()) {
                errors.add("[Неопределённое значение] " + word);
                String unresolvedValue = mostFrequentSurface(unresolved);
                Group resolved = result.get(entry.getKey() + "#" + unresolvedValue);
                if (resolved != null) {
                    // Значение узла уникально и в локальном графе, и в БД.
                    resolved.fixedValue = unresolvedValue + " (статья Википедии)";
                }
            }
        }
        return result;
    }

    private static boolean exactArticleTerm(String word, String title) {
        int qualifier = title.lastIndexOf(" (");
        String base = qualifier >= 0 && title.endsWith(")") ? title.substring(0, qualifier) : title;
        return SectionTerms.normalize(word).equals(SectionTerms.normalize(base));
    }

    /** Кэш Википедии: выбранная статья для каждого понятия, у которого она нашлась */
    private void saveWikiCache(Map<String, Group> groups, Map<Long, WikipediaClient.WikiData> articles,
                               boolean savedToDb, WikiEdgeEvidence evidence, WikipediaRecognition.Counts counts,
                               Instant selectedAt) {
        for (Group group : groups.values()) {
            checkCancelled();
            var meaning = group.meaning;
            if (meaning == null) continue;
            var details = group.meaningFromSearchOnly ? null : selectedDetails(meaning, counts);
            List<String> nouns = evidence.selectedNouns(meaning);
            var data = details == null
                    ? new WikipediaClient.WikiData(meaning.url(), meaning.snippet(), -1, -1, List.of(), null, nouns, null)
                    : new WikipediaClient.WikiData(meaning.url(), meaning.snippet(), details.linksCount(),
                        details.wordsCount(), details.sources(), details.externalUrlsCount(), nouns, details.detailsFetchedAt());
            if (group.meaningFromSearchOnly && articles.containsKey(group.node.id())) continue;
            articles.put(group.node.id(), data);
            if (savedToDb) {
                try {
                    WikiCacheRepository.save(group.node.id(), data, selectedAt);
                } catch (SQLException e) {
                    counts.articleWriteErrors++;
                }
            }
        }
    }

    private WikipediaClient.WikiData selectedDetails(HomonymResolver.Meaning meaning, WikipediaRecognition.Counts counts) {
        try {
            var data = meaningSource.details(meaning);
            checkCancelled();
            if (data != null && meaning.url().equals(data.url())) return data;
            if (!errors.contains("[Википедия] WIKI_ARTICLE_MISMATCH")) logError("[Википедия] WIKI_ARTICLE_MISMATCH");
        } catch (CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            logWikipediaProblem(e);
        }
        counts.detailErrors++;
        return null;
    }

    private void logWikipediaProblem(Exception e) {
        String warning = switch (e) {
            case WikipediaClient.BudgetExceededException ignored -> "[Лимит Wikipedia] WIKI_BUDGET";
            case WikipediaClient.ArticleNotFoundException ignored -> "[Нет статьи] WIKI_ARTICLE_MISSING";
            default -> "[Википедия] WIKI_SOURCE_FAILURE";
        };
        if (!errors.contains(warning)) logError(warning);
    }

    private ConceptEntity buildNode(Group group) {
        Mention first = group.mentions.get(0);
        String value = group.fixedValue != null ? group.fixedValue : mostFrequentSurface(group);
        EntityType type = group.fixedType != null ? group.fixedType : bestType(group);
        return new ConceptEntity(value, type, first.start(), first.end());
    }

    /** Форма слова для узла — та, что чаще всего встречается в тексте (при равенстве — первая) */
    private static String mostFrequentSurface(Group group) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Mention mention : group.mentions) {
            counts.merge(mention.surface(), 1, Integer::sum);
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return best;
    }

    /** Тип из словаря важнее PRODUCT «по умолчанию»: если хоть одно вхождение узнано — берём его */
    private static EntityType bestType(Group group) {
        for (Mention mention : group.mentions) {
            if (mention.type() != EntityType.PRODUCT) {
                return mention.type();
            }
        }
        return EntityType.PRODUCT;
    }

    // ---------------------------------------------------------------- рёбра

    private record EdgeMention(long nodeId, int start, int end, WikiEdgeEvidence.Article article) {}

    /**
     * Рёбра по каждому документу считает GraphBuilder (вес тем больше, чем ближе слова),
     * веса из разных документов складываются, потом делятся на максимум,
     * чтобы попасть в 0..1, как ждёт ползунок «Вес связи от» в окне.
     */
    private List<Edge> buildEdges(Map<String, Group> groups, List<DocumentInput> documents, WikiEdgeEvidence wiki) {
        Map<WikiEdgeEvidence.Pair, Double> weights = new LinkedHashMap<>();
        List<List<EdgeMention>> byDocument = new ArrayList<>();
        for (int d = 0; d < documents.size(); d++) byDocument.add(new ArrayList<>());
        for (Group group : groups.values()) {
            var article = wiki == null ? null : WikiEdgeEvidence.Article.selected(group.meaning);
            for (Mention mention : group.mentions) {
                if (wiki != null) checkCancelled();
                byDocument.get(mention.doc()).add(new EdgeMention(
                        group.node.id(), mention.start(), mention.end(), article));
            }
        }
        for (int d = 0; d < documents.size(); d++) {
            checkCancelled();
            var document = documents.get(d);
            var rawMentions = byDocument.get(d);
            var confirmed = confirmedIndexIds(document, rawMentions);
            var wikiDocument = wiki == null ? null : wiki.new Document(d);
            var occurrences = wordOccurrences(document, rawMentions, wikiDocument);
            if (wikiDocument != null) wikiDocument.collectUniqueForms();
            for (Edge edge : graphBuilder.buildGraph((long) d, occurrences, EDGE_WORD_THRESHOLD,
                    confirmed, INDEX_BOOST_FACTOR)) {
                var pair = WikiEdgeEvidence.Pair.of(edge);
                weights.merge(pair, edge.weight(), Double::sum);
                if (wikiDocument != null) wikiDocument.inspect(pair);
            }
        }

        double max = 0;
        for (double weight : weights.values()) {
            max = Math.max(max, weight);
        }
        List<Edge> edges = new ArrayList<>();
        for (var entry : weights.entrySet()) {
            if (wiki != null) checkCancelled();
            var pair = entry.getKey();
            double normalized = entry.getValue() / max;
            if (wiki != null && wiki.confirms(pair)) {
                edges.add(new Edge(pair.first(), pair.second(), 1.0, WikiEdgeEvidence.LABEL));
            } else {
                edges.add(new Edge(pair.first(), pair.second(), normalized));
            }
        }
        return edges;
    }

    private Set<Long> confirmedIndexIds(DocumentInput document, List<EdgeMention> mentions) {
        String prefix = "[Указатель] " + document.name() + " (" + document.path() + "): ";
        if (!document.hasIndex()) {
            log.accept(prefix + "отсутствует");
            return Set.of();
        }
        String text = document.text() == null ? "" : document.text();
        String index = document.index() == null ? "" : document.index();
        var result = SubjectIndex.verify(index, text, document.pages(),
                mentions.stream().map(mention -> new SubjectIndex.Occurrence(
                        mention.nodeId(), mention.start(), mention.end())).toList(), this::checkCancelled);
        log.accept(prefix + (result.paginationAvailable() ? "" : "пагинация недоступна, ")
                + (result.recognized() + result.unchecked() == 0 ? "пуст, " : "")
                + "распознано " + result.recognized() + ", подтверждено записей " + result.confirmed()
                + ", терминов " + result.terms() + ", непроверяемых " + result.unchecked()
                + ", не найдено " + result.notFound() + ", ID для усиления " + result.conceptIds().size());
        return result.conceptIds();
    }

    private List<GraphBuilder.OccurrenceInfo> wordOccurrences(DocumentInput document,
                                                               List<EdgeMention> mentions,
                                                               WikiEdgeEvidence.Document wiki) {
        mentions.sort(java.util.Comparator.comparingInt(EdgeMention::start));
        String text = document.text() == null ? "" : document.text();
        int[] offsets = mentions.stream().mapToInt(EdgeMention::start).toArray();
        int[] indices = WordPositions.indicesAt(text, offsets, this::checkCancelled);
        List<GraphBuilder.OccurrenceInfo> occurrences = new ArrayList<>(indices.length);
        int skipped = 0;
        int firstInvalidOffset = 0;
        for (int i = 0; i < indices.length; i++) {
            if (indices[i] == WordPositions.NO_WORD) {
                if (skipped++ == 0) firstInvalidOffset = offsets[i];
            } else {
                var mention = mentions.get(i);
                occurrences.add(new GraphBuilder.OccurrenceInfo(mention.nodeId(), indices[i]));
                if (wiki != null) wiki.addOccurrence(mention.nodeId(), mention.article(),
                        text, mention.start(), mention.end());
            }
        }
        if (skipped > 0) {
            logError("[Рёбра] " + document.name() + ": пропущено вхождений без индекса слова: " + skipped
                    + ", первое смещение " + firstInvalidOffset);
        }
        return occurrences;
    }

    // ---------------------------------------------------------------- БД

    private record Persisted(Map<Long, Long> ids, List<Edge> edges) {}

    private Persisted saveToDatabase(Map<String, Group> groups, List<DocumentInput> documents, List<Edge> edges) {
        if (documents.isEmpty()) return null;
        try {
            return ConceptRepository.inTransaction(connections, conn -> {
                // Сортировка документов и понятий задаёт общий порядок блокировок для пересекающихся наборов.
                Map<String, Long> documentIds = new HashMap<>();
                for (var doc : documents.stream().sorted(java.util.Comparator.comparing(DocumentInput::path)).toList()) {
                    checkCancelled();
                    long id = ConceptRepository.saveDocument(conn, doc.name(), doc.path(), doc.size());
                    ConceptRepository.clearPositions(conn, id);
                    documentIds.put(doc.path(), id);
                }
                Map<Long, Long> ids = new HashMap<>();
                try (var batch = ConceptRepository.occurrences(conn)) {
                    int pending = 0;
                    for (Group group : groups.values().stream()
                            .sorted(java.util.Comparator.comparing(g -> g.node.value())).toList()) {
                        checkCancelled();
                        var node = group.node;
                        long id = ConceptRepository.saveConcept(conn, node.value(), node.type());
                        ids.put(node.id(), id);
                        for (var mention : group.mentions) {
                            long doc = documentIds.get(documents.get(mention.doc()).path());
                            ConceptRepository.addOccurrence(batch, doc, id, mention.start());
                            if (++pending == 1000) {
                                checkCancelled();
                                batch.executeBatch();
                                pending = 0;
                            }
                        }
                    }
                    if (pending > 0) batch.executeBatch();
                }
                List<Edge> mapped = new ArrayList<>();
                for (var edge : edges) {
                    long a = ids.get(edge.sourceConceptId()), b = ids.get(edge.targetConceptId());
                    mapped.add(new Edge(Math.min(a, b), Math.max(a, b), edge.weight(), edge.label()));
                }
                ConceptRepository.saveGraphEdges(conn, mapped);
                checkCancelled();
                return new Persisted(ids, mapped);
            });
        } catch (java.sql.SQLException e) {
            String state = e.getSQLState();
            logError("[БД] Сохранение не подтверждено, ID локальные. "
                    + (state == null ? "Соединение недоступно" : "SQLState " + state));
            if (state != null && !state.startsWith("08") && exceptionHandler != null) {
                exceptionHandler.CatchTheFailure("SAVE_GRAPH", new java.sql.SQLException("SQLState " + state));
            }
            return null;
        }
    }

    private void logError(String message) {
        errors.add(message);
        log.accept(message);
    }

    private static ConceptEntity withId(ConceptEntity concept, Long id) {
        return new ConceptEntity(id, concept.value(), concept.type(), concept.startChar(), concept.endChar());
    }
}
