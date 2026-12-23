package ru.conceptgraph.modules.aiandnlp.service;

import java.util.List;
import ru.conceptgraph.modules.infrastructure.service.WikipediaClient;

/**
 * Откуда брать варианты значений слова для HomonymResolver.
 * Основная реализация — WikipediaMeaningSource; в тестах можно подставить свой список.
 *
 * Сам файл ничего не делает, в нём только описание одного метода: «дай мне по слову список значений».
 * Реальную работу выполняет WikipediaMeaningSource: он ходит в Википедию и возвращает
 */
public interface MeaningSource {

    /**
     * @return варианты в порядке популярности; пустой список, если вариантов нет или источник недоступен
     */
    List<HomonymResolver.Meaning> findMeanings(String word);

    /** Число ссылок в статье (для wiki_cache); -1, если источник этого не умеет */
    default int countLinks(String title) {
        return -1;
    }

    default WikipediaClient.WikiData details(HomonymResolver.Meaning meaning) {
        return new WikipediaClient.WikiData(meaning.url(), meaning.snippet(), countLinks(meaning.title()), -1);
    }
}
