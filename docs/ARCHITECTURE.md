# Архитектура ConceptGraph

[К README](../README.md)

```text
AppLauncher → MainApplication → MainWindow.runAnalysis → AnalysisService.analyze ─┐
                                                                                  ├→ AnalysisService.analyzeFiles
ConceptGraphServer → AnalysisController.analyze → AnalysisService.analyzeUpload ──┘               ↓
                                                                                         TikaParserEngine
                                                                                                  ↓
                                                    PostgreSQL ← ConceptRepository ← ConceptGraphPipeline
                                                                                                  ↓
                                                                                   showResult (JavaFX)
                                                                                   AnalysisResponse.from (HTTP)
```

## Карта кода

Все пакеты ниже расположены под `ru.conceptgraph`.

| Задача | Пакет | Класс и метод |
| --- | --- | --- |
| Запустить окно, проверить ресурсы и БД | `core.preloader`, `modules.aiandnlp.view` | [`AppLauncher.main`](../src/main/java/ru/conceptgraph/modules/aiandnlp/view/AppLauncher.java) → [`MainApplication.main`](../src/main/java/ru/conceptgraph/MainApplication.java), [`SystemPreloader.checkReadiness`](../src/main/java/ru/conceptgraph/core/preloader/SystemPreloader.java) |
| Выбрать папку или файл, запустить анализ и отобразить результат | `modules.aiandnlp.view` | [`MainWindow.openFolder`, `analyzeFolder`, `analyzeFile`, `runAnalysis`, `showResult`](../src/main/java/ru/conceptgraph/modules/aiandnlp/view/MainWindow.java) |
| Запустить REST, проверить загрузку и собрать JSON | `server` | [`ConceptGraphServer.main`](../src/main/java/ru/conceptgraph/server/ConceptGraphServer.java), [`AnalysisController.analyze`](../src/main/java/ru/conceptgraph/server/AnalysisController.java), [`AnalysisResponse.from`](../src/main/java/ru/conceptgraph/server/AnalysisResponse.java) |
| Подготовить входы и извлечь разделы | `modules.aiandnlp.service`, `modules.infrastructure.service` | [`AnalysisService.analyze`, `analyzeUpload`, `analyzeFiles`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/AnalysisService.java), [`TikaParserEngine.parseSections`](../src/main/java/ru/conceptgraph/modules/infrastructure/service/TikaParserEngine.java) |
| Выделить понятия, имена и даты | `modules.aiandnlp.service` | [`ConceptGraphPipeline.processAll`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/ConceptGraphPipeline.java), [`OpenNlpEngine.extractNouns`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/OpenNlpEngine.java), [`PersonExtractor.detect`, `resolve`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/PersonExtractor.java), [`DateExtractor.extractDates`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/DateExtractor.java) |
| Перевести позиции в индексы слов и построить рёбра | `modules.aiandnlp.service`, `modules.analytics.service` | [`WordPositions.indicesAt`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/WordPositions.java), [`GraphBuilder.buildGraph`](../src/main/java/ru/conceptgraph/modules/analytics/service/GraphBuilder.java), `ConceptGraphPipeline.buildEdges` |
| Выбрать статью и проверить кэш | `modules.aiandnlp.service` | `ConceptGraphPipeline.splitHomonyms`, [`HomonymResolver.choose`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/HomonymResolver.java), [`WikipediaMeaningSource.findMeanings`, `details`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/WikipediaMeaningSource.java), [`WikiCacheRepository.findSearch`, `findDetails`, `save`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/WikiCacheRepository.java) |
| Получить смысловой граф и сравнить рёбра | `modules.aiandnlp.service.ollama` | [`SemanticGraphEngine.build`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/ollama/SemanticGraphEngine.java), [`GraphComparison.combine`](../src/main/java/ru/conceptgraph/modules/aiandnlp/service/ollama/GraphComparison.java) |
| Записать граф одной транзакцией | `modules.infrastructure.repository` | `ConceptGraphPipeline.saveToDatabase`, [`ConceptRepository.inTransaction`](../src/main/java/ru/conceptgraph/modules/infrastructure/repository/ConceptRepository.java) |
| Представить результат | `shared`, `modules.aiandnlp.view` | Типы [`ConceptEntity`](../src/main/java/ru/conceptgraph/shared/ConceptEntity.java) и [`Edge`](../src/main/java/ru/conceptgraph/shared/Edge.java), [`GraphView.computeLayout`, `setResult`](../src/main/java/ru/conceptgraph/modules/aiandnlp/view/GraphView.java), [`ResultTabs.show`](../src/main/java/ru/conceptgraph/modules/aiandnlp/view/ResultTabs.java) |

## От файла до понятий

В JavaFX `openFolder` обходит папку в виртуальном потоке, затем публикует дерево через `Platform.runLater`. При анализе папки `AnalysisService.supportedFiles` рекурсивно собирает поддерживаемые файлы, пропуская скрытые и служебные записи и символические ссылки. Для одного файла берётся выбранный элемент дерева. `runAnalysis` создаёт сервис для текущего запуска. Рабочий поток получает список файлов, анализирует их и рассчитывает раскладку графа. Уведомления о ходе работы и вызов `showResult` выполняются в потоке JavaFX через `Platform.runLater`.

Контроллер Spring проверяет расширение и фактический MIME, создаёт временную копию, затем вызывает `AnalysisService.analyzeUpload`. Оба входа сходятся в `analyzeFiles`. Флаг отмены принадлежит экземпляру сервиса. В окне он проверяется между файлами и на этапах конвейера. HTTP обрабатывает запрос синхронно.

Apache Tika извлекает текст. `TikaParserEngine.parseSections` ищет на отдельных строках заголовки «Предметный указатель», «Индекс», «Список литературы» и «Библиографический список». До первого заголовка остаётся основной текст, последующие блоки относятся к своим разделам. Диапазоны страниц PDF доступны при согласованной разметке Tika и числе физических страниц. При отсечении разделов границы диапазонов ограничиваются длиной основного текста с сохранением нумерации.

`OpenNlpEngine` использует русскую POS-модель и словари. Конвейер объединяет формы существительных по морфологической основе, извлекает имена и даты отдельными обработчиками и исключает существительные, начинающиеся внутри уже учтённых имён и дат. Люди становятся узлами типа `PERSON`, даты сохраняются в отчёте. Объединение понятий выполняется по всем входным документам.

Координата вхождения — смещение UTF-16 с нуля в извлечённом основном тексте. Она используется для выделения фрагментов, в HTTP и в `occurrences.position`. `WordPositions.indicesAt` переводит начало вхождения в индекс слова с нуля. В счёт входят все слова, включая слова без узлов графа. Пунктуация может разделять слова, внутренний дефис или апостроф может сохранять слово целым. Вхождения без индекса остаются в результате анализа и пропускаются при построении рёбер.

## Граф и внешние источники

`GraphBuilder.buildGraph` сортирует вхождения одного документа и рассматривает разность индексов от 0 до 10 включительно. Петли отбрасываются. Ключ неориентированной пары строится из меньшего и большего ID. Вклад каждой пары вхождений равен `1 / (1 + расстояние)`. Если `SubjectIndex.verify` подтвердил оба понятия в указателе по физическим страницам, вклад умножается на `1.5`. `ConceptGraphPipeline.buildEdges` суммирует веса пары по документам и делит каждый итог на максимальный вес графа. Так порог отображения в окне работает на общей шкале от 0 до 1.

При включённой Wikipedia поиск даёт кандидатов, а `splitHomonyms` выбирает значение по контексту предложения. Однозначный точный заголовок можно выбрать сразу. Для неоднозначных случаев дополнительно проверяется контекст подходящей записи библиографии. При отсутствии уверенного выбора сохраняется исходная группа вхождений. `WikiEdgeEvidence` проверяет уже построенные пары по фрагментам выбранных статей. Подтверждённое ребро получает вес `1.0` и метку «подтверждено Wikipedia». Максимальное ребро обычного графа также получает `1.0` после нормализации, с обычной меткой «связан».

Кандидаты кэшируются в памяти запуска и в `wiki_search_cache` по нормализованному запросу, пространству источника и версии формата. Подробности статьи ищутся отдельно по URL в `wiki_cache`. Для чтения обоих постоянных кэшей действует окно свежести 24 часа. При промахе, просроченной записи или ошибке чтения источник пытается обратиться к Wikipedia, пока позволяет бюджет запросов. Полные непустые наборы кандидатов в пределах лимитов кэша сохраняются после поиска. Подробности выбранной статьи записываются с привязкой к понятию после подтверждения транзакции графа. При ошибке внешнего источника основной анализ сохраняет доступные данные и предупреждения.

Смысловой режим окна запускает `SemanticGraphEngine.build` после получения основного результата. Ollama получает отрывки текста, список уже распознанных понятий для отрывка и накопленное краткое содержание текущего документа. Ответ проверяется по списку понятий, форме связей и весам. Неизвестные пары, петли и дубликаты внутри одного ответа отбрасываются. Из оборванного ответа могут быть извлечены целые пары для той же проверки. `GraphComparison.combine` считает общие и уникальные рёбра, а для общего графа усредняет веса двух графов, подставляя ноль за отсутствующее ребро.

REST использует только граф по расстоянию и локальный анализ текста. Первый серверный этап сохранил общее ядро и JDBC-репозиторий, чтобы использовать прежние правила выделения понятий, расчёта весов и записи в PostgreSQL. Его контракт — синхронный локальный запрос с результатом `200`. Очередь, `202`, прогресс, отмена серверной задачи, личная история и перевод JavaFX на REST относятся к планам следующих этапов.

## PostgreSQL

В JavaFX `SystemPreloader.checkReadiness` вызывает `ConnectionPool.initialize`. Приложение само создаёт `HikariDataSource`, вызывает Flyway и закрывает пул при остановке. В серверном процессе Spring Boot настраивает и закрывает свой `DataSource` с HikariCP и применяет миграции через автоконфигурацию Flyway. Контроллер передаёт `dataSource::getConnection` как поставщик. Репозиторий вызывает его при начале записи, после обработки текста и вычисления графа.

В `ConceptRepository.inTransaction` репозиторий получает одно соединение из пула и отключает автоматическую фиксацию. Callback в `saveToDatabase` записывает документы, заменяет их вхождения, обновляет понятия, добавляет вхождения и записывает рёбра на том же соединении. `commit()` фиксирует все эти операции перед возвратом результата. При исключении из callback или при сбое фиксации репозиторий пытается сделать `rollback()` и передаёт ошибку выше. В обоих случаях соединение закрывается. Локальные ID узлов и рёбер заменяются ID PostgreSQL после успешной записи. При ошибке JDBC окно может показать локальный граф, а HTTP отдаёт `503`. Операции с кэшем Wikipedia и журналом сбоев выполняются за пределами этой транзакции.

| Таблица | Что хранится |
| --- | --- |
| `documents` | Имя, размер и время обработки. Уникальный `path` хранит абсолютный нормализованный путь JavaFX или ключ `upload:<UUID>`. По прежнему пути переиспользуется ID и обновляются метаданные. |
| `concepts` | Общий справочник понятий. Совпадающее значение переиспользует ID и обновляет тип. |
| `occurrences` | Ссылки на документ и понятие, смещение UTF-16 в основном тексте. При повторном анализе того же пути набор вхождений заменяется в транзакции. |
| `graph_edges` | Общая таблица пар ID понятий и весов. При совпадении пары вес обновляется. Метка ребра входит в результат анализа. Связь между документом и понятием хранится через вхождения. |
| `wiki_cache` | Статья, выбранная для понятия, её URL, фрагмент, существительные, метрики, внешние ссылки и время выбора и получения подробностей. |
| `wiki_search_cache` | Кандидаты по ключу поиска и время получения. |

[`V1__Create_schema.sql`](../src/main/resources/db/migration/V1__Create_schema.sql) создаёт таблицы графа, исходный кэш Wikipedia, журнал `entity_failures`, ограничения и индексы. [`V2__Wikipedia_metadata_and_search_cache.sql`](../src/main/resources/db/migration/V2__Wikipedia_metadata_and_search_cache.sql) расширяет метаданные статей, добавляет индекс для выбора свежих подробностей по URL и заводит отдельный кэш кандидатов.
