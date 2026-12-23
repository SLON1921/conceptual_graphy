package ru.conceptgraph.modules.aiandnlp.service;

import opennlp.tools.postag.POSModel;
import opennlp.tools.postag.POSTaggerME;
import opennlp.tools.tokenize.SimpleTokenizer;
import opennlp.tools.util.Span;
import ru.conceptgraph.shared.ConceptEntity;
import ru.conceptgraph.shared.EntityType;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class OpenNlpEngine {

    private final POSTaggerME posTagger;

    public OpenNlpEngine() {
        // Загрузка модели через стандартный механизм ресурсов Maven
        try (InputStream modelStream = getClass().getResourceAsStream("/opennlp-models/ru-pos.bin")) {
            if (modelStream == null) {
                throw new java.io.FileNotFoundException("Файл ru-pos.bin не найден в resources/opennlp-models/");
            }
            POSModel model = new POSModel(modelStream);
            this.posTagger = new POSTaggerME(model);
            System.out.println("[Успех]: Лингвистическая модель ru-pos.bin успешно загружена из ресурсов");
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось загрузить модель OpenNLP ru-pos.bin", e);
        }
    }

    /**
     * Метод принимает текст документа, разбивает, находит существительные и вычисляет их позиции.
     */
    public List<ConceptEntity> extractNouns(String rawText) {
        List<ConceptEntity> concepts = new ArrayList<>();

        if (rawText == null || rawText.isBlank()) {
            return concepts;
        }

        return extractNouns(rawText, () -> false);
    }

    List<ConceptEntity> extractNouns(String text, java.util.function.BooleanSupplier cancelled) {
        List<ConceptEntity> concepts = new ArrayList<>();
        for (int from = 0; from < text.length();) {
            if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            int to = Math.min(from + 4096, text.length());
            if (to < text.length()) {
                int boundary = to;
                while (boundary > from && !Character.isWhitespace(text.charAt(boundary - 1))) boundary--;
                if (boundary > from) to = boundary;
            }
            extractBlock(text.substring(from, to), from, concepts);
            from = to;
        }
        return concepts;
    }

    private void extractBlock(String cleanedText, int offset, List<ConceptEntity> concepts) {
        SimpleTokenizer tokenizer = SimpleTokenizer.INSTANCE;

        // Получаем спаны — они сразу содержат и само слово и его первый/последний символы в тексте
        Span[] tokenSpans = tokenizer.tokenizePos(cleanedText);

        // Переводим спаны в массив обычных строк-слов для ПОСтеггера
        String[] tokens = Span.spansToStrings(tokenSpans, cleanedText);

        // Если модель загружена — определяем части речи
        if (tokens.length > 0) {
            String[] tags = posTagger.tag(tokens);

            for (int i = 0; i < tokens.length; i++) {
                String word = tokens[i];
                String tag = tags[i];

                // В корпусах Universal Dependencies существительные обозначаются тегом "NOUN" или "PROPN"
                if ("NOUN".equalsIgnoreCase(tag) || "PROPN".equalsIgnoreCase(tag)
                        || (RussianMorphology.isLatin(word) && Character.isUpperCase(word.charAt(0)))) {
                    if (word.length() > 2) {
                        int startChar = tokenSpans[i].getStart();
                        int endChar = tokenSpans[i].getEnd();

                        boolean sentenceStart = isSentenceStart(cleanedText, startChar);

                        // Склеивание слов через дефис («дата-центр»)
                        if (i < tokens.length - 2 && "-".equals(tokens[i + 1])) {
                            String nextTag = tags[i + 2];
                            if ("NOUN".equalsIgnoreCase(nextTag) || "PROPN".equalsIgnoreCase(nextTag)) {
                                word = word + "-" + tokens[i + 2];
                                endChar = tokenSpans[i + 2].getEnd();
                                i += 2; // Пропускаем дефис и вторую часть слова
                            }
                        }

                        // Слово в начале предложения пишется с большой буквы по правилам,
                        // поэтому обычное существительное там приводим к нижнему регистру
                        String value = word;
                        if (sentenceStart && !RussianMorphology.isLatin(word) && "NOUN".equalsIgnoreCase(tag)
                                && !RussianMorphology.isAbbreviation(word)) {
                            value = word.toLowerCase();
                        }

                        // Падеж не трогаем: форму для узла выбирает конвейер по всем вхождениям,
                        // а группирует их по RussianMorphology.stemKey
                        EntityType type = determineEntityType(value, sentenceStart);

                        ConceptEntity concept = new ConceptEntity(value, type, offset + startChar, offset + endChar);

                        // Добавляем в список
                        concepts.add(concept);
                    }
                }
            }
        }
    }

    private static final int MAX_SENTENCE_LENGTH = 400;

    /**
     * Возвращает предложение, в котором стоит слово с позициями [startChar, endChar).
     * Границы предложения: точка, ! ? или перевод строки. Длинные куски обрезаются вокруг слова.
     * Нужен, чтобы отправлять в Ollama контекст слова, а не весь документ.
     */
    public static String sentenceAround(String text, int startChar, int endChar) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int start = Math.max(0, Math.min(startChar, text.length()));
        int end = Math.max(start, Math.min(endChar, text.length()));

        int from = sentenceStartOf(text, start);
        int to = end;
        while (to < text.length() && !isSentenceBoundary(text.charAt(to))) {
            to++;
        }
        if (to < text.length()) {
            to++; // захватываем сам знак конца предложения
        }

        if (to - from > MAX_SENTENCE_LENGTH) {
            int half = MAX_SENTENCE_LENGTH / 2;
            from = Math.max(from, start - half);
            to = Math.min(to, end + half);
        }
        return text.substring(from, to).replaceAll("\\s+", " ").trim();
    }

    /** Позиция начала предложения, в котором стоит символ position */
    public static int sentenceStartOf(String text, int position) {
        int from = Math.max(0, Math.min(position, text.length()));
        while (from > 0 && !isSentenceBoundary(text.charAt(from - 1))) {
            from--;
        }
        return from;
    }

    private static boolean isSentenceBoundary(char c) {
        return c == '.' || c == '!' || c == '?' || c == '\n' || c == '\r';
    }

    /** Первое слово текста, строки или слово после . ! ? (пробелы и кавычки перед словом пропускаем) */
    private static boolean isSentenceStart(String text, int startChar) {
        int i = startChar - 1;
        while (i >= 0 && (text.charAt(i) == ' ' || text.charAt(i) == '\t'
                || text.charAt(i) == '"' || text.charAt(i) == '«' || text.charAt(i) == '(')) {
            i--;
        }
        if (i < 0) {
            return true;
        }
        char c = text.charAt(i);
        return c == '.' || c == '!' || c == '?' || c == '…' || c == '\n' || c == '\r' || c == ':';
    }

    /**
     * Тип понятия без Ollama: словари из resources/dictionaries, потом правила по написанию.
     * Людей по именам находит PersonExtractor, здесь PERSON только для слов-ролей («профессор», «автор»).
     */
    static EntityType determineEntityType(String word, boolean sentenceStart) {
        EntityType fromDictionary = EntityDictionaries.lookup(word);
        if (fromDictionary != null) {
            return fromDictionary;
        }
        // Латиница в русском тексте — почти всегда технологии и продукты: Java, Python, TensorFlow, Git
        if (RussianMorphology.isLatin(word)) {
            return EntityType.TECHNOLOGY;
        }
        boolean capitalized = Character.isUpperCase(word.charAt(0));
        if (capitalized && !sentenceStart && EntityDictionaries.looksLikeToponym(word)) {
            return EntityType.GEOGRAPHY;
        }
        // Остальное (организации, предметы, понятия) — PRODUCT: другого типа в схеме БД пока нет
        return EntityType.PRODUCT;
    }
}
