package ru.conceptgraph.modules.aiandnlp.service;

import java.util.Arrays;

/** Индексация слов в исходном основном тексте для графа расстояний. */
final class WordPositions {
    private static final int CANCELLATION_INTERVAL = 4096;
    static final int NO_WORD = -1;

    private WordPositions() {
        System.out.println("kjnkjnn");
    }

    /**
     * Слово состоит из букв и цифр Unicode с комбинируемыми знаками и внутренними дефисами или апострофами.
     * «дата-центр» и «O’Connor» занимают по одному индексу, «А.В.» и «29.02» — по два.
     *
     * @param text извлечённый основной текст, включая слова, не ставшие узлами
     * @param sortedOffsets смещения UTF-16 в неубывающем порядке
     * @param checkCancelled проверка отмены, вызываемая периодически во время сканирования
     * @return индекс слова с нуля для каждого смещения, {@link #NO_WORD} вне начала буквы или цифры
     */
    static int[] indicesAt(String text, int[] sortedOffsets, Runnable checkCancelled) {
        int[] indices = new int[sortedOffsets.length];
        Arrays.fill(indices, NO_WORD);
        int nextOffset = 0;
        int wordIndex = -1;
        int previousCheck = -CANCELLATION_INTERVAL;
        boolean inWord = false;
        for (int offset = 0; offset < text.length() && nextOffset < sortedOffsets.length;) {
            if (offset - previousCheck >= CANCELLATION_INTERVAL) {
                checkCancelled.run();
                previousCheck = offset;
            }
            int point = text.codePointAt(offset);
            int next = offset + Character.charCount(point);
            boolean letterOrDigit = isLetterOrDigit(point);
            if (letterOrDigit && !inWord) wordIndex++;
            inWord = letterOrDigit || (inWord && (isMark(point)
                    || (isConnector(point) && next < text.length() && isLetterOrDigit(text.codePointAt(next)))));

            while (nextOffset < sortedOffsets.length && sortedOffsets[nextOffset] <= offset) {
                if (sortedOffsets[nextOffset] == offset && letterOrDigit) indices[nextOffset] = wordIndex;
                nextOffset++;
            }
            offset = next;
        }
        return indices;
    }

    private static boolean isLetterOrDigit(int point) {
        return Character.isLetterOrDigit(point) && point != 'ʼ';
    }

    private static boolean isConnector(int point) {
        return point == '-' || point == '‐' || point == '‑' || point == '\'' || point == '’' || point == 'ʼ';
    }

    private static boolean isMark(int point) {
        int type = Character.getType(point);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }
}
