package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.core.errors.AppExceptionHandler;
import ru.conceptgraph.modules.infrastructure.service.TikaParserEngine;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Анализ файлов без окна: текст из файлов, потом понятия, типы, БД и связи.
 * Здесь нет JavaFX: что показать на экране, решает окно через Progress.
 */
public class AnalysisService {

    /** Что окно хочет узнавать по ходу анализа. Методы вызываются из фонового потока. */
    public interface Progress {
        /** Из файла извлечён текст: done из total */
        void textExtracted(int done, int total);

        /** Текст готов, начинается поиск понятий и связей */
        void searchStarted();

        /** Строка для журнала */
        void log(String line);
    }

    private final java.util.function.Supplier<MeaningSource> sources;

    public AnalysisService() { this(WikipediaMeaningSource::new); }

    AnalysisService(java.util.function.Supplier<MeaningSource> sources) {
        this.sources = sources;
    }

    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** Попросить остановиться: анализ прервётся между файлами или после поиска понятий */
    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Запускать в фоновом потоке: может идти долго.
     *
     * @return результат или null, если анализ отменили
     */
    public ConceptGraphPipeline.Result analyze(List<File> files, boolean useWikipedia, Progress progress) {
        if (isCancelled()) return null;
        files = files.stream().map(f -> f.toPath().toAbsolutePath().normalize().toFile()).distinct().toList();
        List<String> skipped = new ArrayList<>();

        // 1. Текст из файлов; между файлами можно отменить
        List<ConceptGraphPipeline.DocumentInput> documents = new ArrayList<>();
        TikaParserEngine parser = new TikaParserEngine();
        for (int i = 0; i < files.size(); i++) {
            if (cancelled.get()) {
                return null;
            }
            File file = files.get(i);
            try {
                var parts = parser.parseSections(file.toPath());
                if (parts.main().isBlank()) {
                    skipped.add(file.getName() + ": нет основного текста");
                } else {
                    documents.add(new ConceptGraphPipeline.DocumentInput(file.getName(), file.getAbsolutePath(),
                            file.length(), parts.main(), parts.index(), parts.bibliography(), parts.pages(),
                            parts.hasIndex()));
                }
            } catch (Exception e) {
                skipped.add(file.getName() + ": ошибка чтения (" + e.getClass().getSimpleName() + ")");
            }
            progress.textExtracted(i + 1, files.size());
        }
        if (isCancelled()) return null;
        skipped.forEach(progress::log);
        if (documents.isEmpty()) throw new IllegalArgumentException("Нет документов с доступным текстом");
        progress.log("Текст извлечён: " + documents.size() + " док.");

        // 2. Понятия, типы, БД и связи
        progress.searchStarted();
        ConceptGraphPipeline pipeline = new ConceptGraphPipeline(
                new OpenNlpEngine(),
                new AppExceptionHandler(),
                progress::log
        ).withCancellation(this::isCancelled).withMeaningSource(useWikipedia ? sources.get() : null);
        try {
            var result = pipeline.processAll(documents);
            result.errors().addAll(skipped);
            return isCancelled() ? null : result;
        } catch (java.util.concurrent.CancellationException e) {
            return null;
        }
    }

    /** Те же файлы, что берёт FolderScanner: все поддерживаемые, включая вложенные папки */
    public static List<File> supportedFiles(File folder) {
        List<File> out = new ArrayList<>();
        collectSupported(folder, out);
        return out;
    }

    public static boolean skipEntry(File child) {
        return child.isHidden() || child.getName().startsWith(".") || child.getName().startsWith("~$")
                || java.nio.file.Files.isSymbolicLink(child.toPath());
    }

    private static void collectSupported(File folder, List<File> out) {
        File[] children = folder.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (skipEntry(child)) continue;
            if (child.isDirectory()) {
                collectSupported(child, out);
            } else if (SupportedFormats.isSupported(child)) {
                out.add(child);
            }
        }
    }
}
