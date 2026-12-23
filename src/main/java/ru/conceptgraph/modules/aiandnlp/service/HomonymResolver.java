package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.shared.EntityType;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Выбор значения омонима по контексту: «Сходня» — река или город.
 * Сравнивает контекст вхождения с заголовками и описаниями статей.
 */
public class HomonymResolver {

    /**
     * Один вариант значения.
     *
     * @param title   заголовок статьи («Сходня (река)»)
     * @param snippet первые два абзаца статьи
     * @param length  объём статьи в символах (-1, если неизвестно)
     */
    public record Meaning(String title, String snippet, int length, boolean disambiguation) {
        public Meaning(String title, String snippet, int length) {
            this(title, snippet, length, false);
        }

        public Meaning(String title, String snippet) {
            this(title, snippet, -1);
        }

        public boolean disambiguation() {
            return disambiguation || normalize(title).endsWith(" (значения)");
        }

        public String url() {
            return "https://ru.wikipedia.org/wiki/"
                    + URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8).replace("%2F", "/");
        }
    }

    /** Выбранное значение и его оценка (сколько общих слов с предложением) */
    public record Choice(Meaning meaning, int score) {
    }

    private static final Set<String> STOP_WORDS = Set.of(
            "это", "этот", "который", "которая", "также", "после", "через", "между",
            "более", "около", "было", "были", "будет", "году", "года", "своей", "своих",
            "без", "где", "для", "его", "или", "как", "она", "они", "под", "при", "что"
    );

    /**
     * @return единственная статья с лучшей положительной оценкой или null
     */
    public Choice choose(String word, String sentence, List<Meaning> candidates) {
        Set<String> context = stems(sentence);
        context.removeAll(stems(word));

        Choice best = null;
        boolean tied = false;
        for (Meaning candidate : candidates) {
            if (candidate.disambiguation()) continue;
            Set<String> words = stems(candidate.title() + " " + candidate.snippet());
            words.retainAll(context);
            int score = words.size();
            if (score == 0) continue;
            if (best == null || score > best.score()) {
                best = new Choice(candidate, score);
                tied = false;
            } else if (score == best.score()) {
                tied = true;
            }
        }
        return tied ? null : best;
    }

    /**
     * Учитывает точный заголовок и заголовки того же понятия с уточнениями.
     * Страницы значений указывают на неоднозначность и исключаются при выборе статьи.
     */
    public static List<Meaning> matchingCandidates(String word, List<Meaning> meanings) {
        List<Meaning> result = new ArrayList<>();
        String key = RussianMorphology.stemKey(word);
        for (Meaning meaning : meanings) {
            String title = meaning.title();
            int qualifier = title.lastIndexOf(" (");
            String name = qualifier >= 0 && title.endsWith(")") ? title.substring(0, qualifier) : title;
            if (RussianMorphology.stemKey(name).equals(key)) {
                result.add(meaning);
            }
        }
        return result;
    }

    static boolean hasExactTitle(String word, Meaning meaning) {
        return RussianMorphology.stemKey(meaning.title()).equals(RussianMorphology.stemKey(word));
    }

    /** Тип по уточнению в скобках: «Орёл (река)» -> GEOGRAPHY, «Орёл (город)» -> GEOGRAPHY */
    public static EntityType typeHint(String title) {
        int open = title.indexOf('(');
        int close = title.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        for (String word : title.substring(open + 1, close).split("[^\\p{L}-]+")) {
            EntityType type = EntityDictionaries.lookup(word);
            if (type != null) {
                return type;
            }
        }
        return null;
    }

    private static String normalize(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    /**
     * Приводит слова к основе и сравнивает до пяти букв: «станции» и «станция» -> «станц».
     */
    private Set<String> stems(String text) {
        Set<String> result = new HashSet<>();
        if (text == null) {
            return result;
        }
        for (String word : normalize(text).split("[^\\p{L}]+")) {
            if (word.length() < 3 || STOP_WORDS.contains(word)) {
                continue;
            }
            String stem = RussianMorphology.stemKey(word);
            result.add(stem.length() > 5 ? stem.substring(0, 5) : stem);
        }
        return result;
    }
}
