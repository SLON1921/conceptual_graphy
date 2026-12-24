package ru.conceptgraph.server;

import org.apache.tika.Tika;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import ru.conceptgraph.modules.aiandnlp.service.AnalysisService;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@RestController
public class AnalysisController {
    private static final Logger LOG = LoggerFactory.getLogger(AnalysisController.class);
    private static final Set<String> HTML_TYPES = Set.of("text/html", "application/xhtml+xml");
    private static final AnalysisService.Progress PROGRESS = new AnalysisService.Progress() {
        @Override public void textExtracted(int done, int total) {}
        @Override public void searchStarted() {}
        @Override public void log(String line) { LOG.debug("{}", line); }
    };

    private final DataSource dataSource;
    private final Path uploadDirectory;

    public AnalysisController(DataSource dataSource,
                              @Value("${conceptgraph.upload-directory:${java.io.tmpdir}}") Path uploadDirectory) {
        this.dataSource = dataSource;
        this.uploadDirectory = uploadDirectory.toAbsolutePath();
    }

    /**
     * Синхронно анализирует непустую multipart-часть {@code file} в формате HTML или PDF.
     * Возвращает граф после подтверждения транзакции. Для каждой прошедшей проверку
     * загрузки создаётся новый ключ документа, даже если содержимое уже загружалось.
     *
     * @throws IOException при сбое работы с временным файлом
     */
    @PostMapping(path = "/api/analyses", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AnalysisResponse analyze(@RequestParam("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Файл пуст");
        }
        String name = displayName(file.getOriginalFilename());
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        Set<String> expectedTypes = switch (extension) {
            case "html", "htm" -> HTML_TYPES;
            case "pdf" -> Set.of("application/pdf");
            default -> throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Допустимы HTML и PDF");
        };
        // Расширение задаёт допустимые MIME-типы. Tika проверяет байты независимо от заголовка части.
        Path temporaryFile = Files.createTempFile(uploadDirectory, "conceptgraph-upload-", "." + extension);
        try {
            file.transferTo(temporaryFile);
            try (var input = Files.newInputStream(temporaryFile)) {
                if (!expectedTypes.contains(new Tika().detect(input))) {
                    throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                            "Содержимое файла не соответствует формату HTML или PDF");
                }
            }
            UUID id = UUID.randomUUID();
            // Ссылка на метод позволяет взять соединение из пула при записи графа.
            var result = AnalysisService.forUploads(dataSource::getConnection)
                    .analyzeUpload(temporaryFile, name, id, PROGRESS);
            if (result == null || !result.savedToDb()) {
                LOG.warn("Сохранение графа не подтверждено");
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Не удалось сохранить граф");
            }
            return AnalysisResponse.from(id, result);
        } finally {
            // Имя для отображения и ключ документа не зависят от пути временной копии.
            Files.deleteIfExists(temporaryFile);
        }
    }

    private static String displayName(String original) {
        String name = original == null ? "" : original.replace('\\', '/');
        name = Normalizer.normalize(name.substring(name.lastIndexOf('/') + 1), Normalizer.Form.NFC)
                .replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
        int dot = name.lastIndexOf('.');
        if (dot <= 0) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Допустимы HTML и PDF");
        }
        if (name.codePointCount(0, name.length()) > 255) {
            int extensionLength = name.codePointCount(dot, name.length());
            if (extensionLength >= 255) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Допустимы HTML и PDF");
            }
            name = name.substring(0, name.offsetByCodePoints(0, 255 - extensionLength)) + name.substring(dot);
        }
        return name;
    }
}
