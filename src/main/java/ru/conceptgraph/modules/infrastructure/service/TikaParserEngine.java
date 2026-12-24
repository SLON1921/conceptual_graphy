package ru.conceptgraph.modules.infrastructure.service;

import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.PagedText;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.apache.tika.sax.WriteOutContentHandler;
import org.apache.tika.sax.XHTMLContentHandler;
import org.xml.sax.Attributes;
import ru.conceptgraph.shared.Document;
import ru.conceptgraph.shared.PageRange;
import ru.conceptgraph.modules.aiandnlp.service.FileParser;
import java.io.File;


import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import ru.conceptgraph.modules.aiandnlp.service.SupportedFormats;

public class TikaParserEngine implements FileParser {

    private static final Pattern HEADING = Pattern.compile(
            "(?imu)^\\h*(?:(предметный\\h+указатель|индекс)|список\\h+литературы|библиографический\\h+список)\\h*:?\\h*$");

    /** Извлечённые разделы. Диапазоны физических страниц относятся к {@code main} и измеряются в UTF-16. */
    public record Sections(String main, String index, String bibliography, List<PageRange> pages, boolean hasIndex) {
        public Sections {
            pages = List.copyOf(pages);
        }

        public Sections(String main, String index, String bibliography) {
            this(main, index, bibliography, List.of(), index != null && !index.isEmpty());
        }
    }

    private static final class PdfPages extends WriteOutContentHandler {
        private final StringWriter text;
        private final Metadata metadata;
        private final List<PageRange> pages = new ArrayList<>();
        private int depth;
        private int pageStart = -1;

        PdfPages(StringWriter text, Metadata metadata) {
            super(text);
            this.text = text;
            this.metadata = metadata;
        }

        @Override
        public void startElement(String uri, String name, String qName, Attributes attributes) {
            if (depth++ == 0 && XHTMLContentHandler.XHTML.equals(uri) && "div".equals(name)
                    && "page".equals(attributes.getValue("class"))
                    && "application/pdf".equals(metadata.get(Metadata.CONTENT_TYPE))) {
                pageStart = text.getBuffer().length();
            }
        }

        @Override
        public void endElement(String uri, String name, String qName) {
            if (--depth == 0 && pageStart >= 0) {
                pages.add(new PageRange(pageStart, text.getBuffer().length()));
                pageStart = -1;
            }
        }

        List<PageRange> validated() {
            // Tika 2.9.2 выдаёт верхнеуровневый div для каждой физической страницы, включая пустые.
            Integer count = metadata.getInt(PagedText.N_PAGES);
            if (depth != 0 || count == null || pages.size() != count
                    || metadata.get(TikaCoreProperties.TIKA_META_EXCEPTION_WARNING) != null) {
                return List.of();
            }
            return pages;
        }
    }

    public List<Document> parseDirectory(String rootDirPath) throws IOException {
        List<Document> parsedDocuments = new ArrayList<>();
        Path rootPath = Paths.get(rootDirPath);

        if (!Files.exists(rootPath) || !Files.isDirectory(rootPath)) {
            throw new IllegalArgumentException("Указанный путь не существует или не является директорией: " + rootDirPath);
        }

        Files.walkFileTree(rootPath, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String fileName = file.getFileName().toString();
                if (SupportedFormats.isSupported(file.toFile())) {
                    try {
                        String rawText = parseFile(file);
                        parsedDocuments.add(new Document(null, fileName, file.toAbsolutePath().toString(), rawText));
                    } catch (Exception e) {
                        System.err.printf("[ОШИБКА] Не удалось распарсить файл %s: %s%n", fileName, e.getMessage());
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                System.err.printf("[КРИТИЧЕСКАЯ ОШИБКА] Нет доступа к файлу %s: %s%n", file, exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });

        return parsedDocuments;
    }

    public String parseFile(Path filePath) throws Exception {
        return parseSections(filePath).main();
    }

    /**
     * Извлекает текст через Apache Tika и сохраняет его исходные смещения до границы первого раздела.
     * Физические страницы возвращаются для PDF, если разметка и метаданные согласованы.
     *
     * @throws Exception при ошибке чтения, разбора или несоответствии MIME для расширения PDF
     */
    public Sections parseSections(Path filePath) throws Exception {
        AutoDetectParser parser = new AutoDetectParser();
        Metadata metadata = new Metadata();
        StringWriter text = new StringWriter();
        PdfPages pages = new PdfPages(text, metadata);
        BodyContentHandler handler = new BodyContentHandler(pages);
        ParseContext context = new ParseContext();

        try (InputStream stream = new BufferedInputStream(Files.newInputStream(filePath))) {
            parser.parse(stream, handler, metadata, context);
            String mime = metadata.get(Metadata.CONTENT_TYPE);
            if (filePath.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")
                    && (mime == null || !mime.startsWith("application/pdf"))) {
                throw new IOException("Некорректный PDF");
            }
            return splitSections(text.toString(), pages.validated());
        }
    }

    /**
     * Отделяет указатель и библиографию по известным заголовкам на отдельных строках.
     * Основной текст — неизменённый префикс перед первым заголовком или весь текст при его отсутствии.
     */
    public static Sections splitSections(String text) {
        return splitSections(text, List.of());
    }

    private static Sections splitSections(String text, List<PageRange> pages) {
        var matcher = HEADING.matcher(text);
        if (!matcher.find()) return new Sections(text, "", "", pages, false);
        String main = text.substring(0, matcher.start());
        StringBuilder index = new StringBuilder(), bibliography = new StringBuilder();
        boolean next;
        boolean hasIndex = false;
        do {
            boolean indexHeading = matcher.group(1) != null;
            hasIndex |= indexHeading;
            var target = indexHeading ? index : bibliography;
            int start = matcher.end();
            next = matcher.find();
            target.append(text, start, next ? matcher.start() : text.length());
        } while (next);
        // Сохраняем физическую нумерацию страниц, включая страницы без основного текста.
        var mainPages = pages.stream().map(p -> new PageRange(
                Math.min(p.start(), main.length()), Math.min(p.end(), main.length()))).toList();
        return new Sections(main, index.toString(), bibliography.toString(), mainPages, hasIndex);
    }

    @Override
    public String extractText(File file) {
        try {
            return parseFile(file.toPath());
        } catch (Exception e) {
            throw new IllegalArgumentException("Ошибка извлечения текста из " + file.getName(), e);
        }
    }
}
