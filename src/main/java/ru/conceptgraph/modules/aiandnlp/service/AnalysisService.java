package ru.conceptgraph.modules.aiandnlp.service;

import ru.conceptgraph.core.errors.AppExceptionHandler;
import ru.conceptgraph.modules.infrastructure.repository.ConceptRepository;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.modules.infrastructure.service.TikaParserEngine;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Общий сервис чтения файлов и построения графа для JavaFX и HTTP.
 * Каждый запуск в окне и каждый HTTP-запрос получают свой экземпляр с флагом отмены.
 */
public class AnalysisService {

    /** Уведомления вызываются в потоке, выполняющем анализ. Окно передаёт их в поток JavaFX. */
    public interface Progress {
        /** Из файла извлечён текст: done из total */
        void textExtracted(int done, int total);

        /** Текст готов, начинается поиск понятий и связей */
        void searchStarted();

        /** Строка для журнала */
        void log(String line);
    }

    private final Supplier<MeaningSource> sources;
    private final ConceptRepository.ConnectionProvider connections;
    private final AppExceptionHandler exceptionHandler;

    public AnalysisService() { this(WikipediaMeaningSource::new); }

    AnalysisService(Supplier<MeaningSource> sources) {
        this(sources, ConnectionPool::getConnection, new AppExceptionHandler());
    }

    /** Создаёт сервис одного запроса с поставщиком JDBC-соединений сервера. */
    public static AnalysisService forUploads(ConceptRepository.ConnectionProvider connections) {
        return new AnalysisService(() -> { throw new IllegalStateException("Wikipedia is unavailable for uploads"); },
                connections, null);
    }

    private AnalysisService(Supplier<MeaningSource> sources, ConceptRepository.ConnectionProvider connections,
                            AppExceptionHandler exceptionHandler) {
        this.sources = sources;
        this.connections = connections;
        this.exceptionHandler = exceptionHandler;
    }

    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** Запрашивает кооперативную остановку в очередной точке проверки флага. */
    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Запускать в фоновом потоке: может идти долго.
     *
     * @return результат или {@code null}, если анализ отменили
     * @throws NoReadableDocumentsException если ни из одного файла не извлечён основной текст
     */
    public ConceptGraphPipeline.Result analyze(List<File> files, boolean useWikipedia, Progress progress) {
        if (isCancelled()) return null;
        return analyzeFiles(files.stream().map(f -> f.toPath().toAbsolutePath().normalize().toFile()).distinct()
                .map(f -> new SourceFile(f, f.getName(), f.getAbsolutePath())).toList(), useWikipedia, progress);
    }

    /**
     * Анализирует один временный файл без Wikipedia по общему пути анализа.
     * Ключ {@code upload:<UUID>} хранится в {@code documents.path} и переживает удаление файла.
     *
     * @throws NoReadableDocumentsException если основной текст пуст или чтение завершилось ошибкой
     */
    public ConceptGraphPipeline.Result analyzeUpload(Path file, String displayName, UUID id, Progress progress) {
        return analyzeFiles(List.of(new SourceFile(file.toFile(), displayName, "upload:" + id)), false, progress);
    }

    private record SourceFile(File file, String name, String storageKey) {}

    public static final class NoReadableDocumentsException extends IllegalArgumentException {
        private NoReadableDocumentsException() {
            super("Нет документов с доступным текстом");
        }
    }

    private ConceptGraphPipeline.Result analyzeFiles(List<SourceFile> files, boolean useWikipedia, Progress progress) {
        if (isCancelled()) return null;
        List<String> skipped = new ArrayList<>();

        // 1. Текст из файлов; между файлами можно отменить
        List<ConceptGraphPipeline.DocumentInput> documents = new ArrayList<>();
        TikaParserEngine parser = new TikaParserEngine();
        for (int i = 0; i < files.size(); i++) {
            if (cancelled.get()) {
                return null;
            }
            SourceFile source = files.get(i);
            File file = source.file();
            try {
                var parts = parser.parseSections(file.toPath());
                if (parts.main().isBlank()) {
                    skipped.add(source.name() + ": нет основного текста");
                } else {
                    documents.add(new ConceptGraphPipeline.DocumentInput(source.name(), source.storageKey(),
                            file.length(), parts.main(), parts.index(), parts.bibliography(), parts.pages(),
                            parts.hasIndex()));
                }
            } catch (Exception e) {
                skipped.add(source.name() + ": ошибка чтения (" + e.getClass().getSimpleName() + ")");
            }
            progress.textExtracted(i + 1, files.size());
        }
        if (isCancelled()) return null;
        skipped.forEach(progress::log);
        if (documents.isEmpty()) throw new NoReadableDocumentsException();
        progress.log("Текст извлечён: " + documents.size() + " док.");

        // Оба входа передают извлечённые разделы в один конвейер.
        progress.searchStarted();
        ConceptGraphPipeline pipeline = new ConceptGraphPipeline(
                new OpenNlpEngine(),
                exceptionHandler,
                progress::log,
                connections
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
