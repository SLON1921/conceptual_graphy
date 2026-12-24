# Разработка и проверки

[К README](../README.md)

## Сборка и локальные настройки

Из корня проекта в PowerShell с JDK 26 выполните:

```powershell
java -version
mvn -version
mvn clean package
mvn clean test "-DfailIfNoTests=true"
```

При несовпадении JDK выставьте `JAVA_HOME` на установленную JDK 26 и поместите её `bin` в начало `PATH`. Если `mvn` отсутствует в `PATH`, выберите встроенный Maven IntelliJ IDEA и JDK 26 в Maven Runner. В окне **Maven → Execute Maven Goal** указываются цели и параметры без префикса `mvn`, например `clean package`. Сборка создаёт `target/conceptual_graph-1.0-SNAPSHOT.jar` и исполняемый Spring Boot JAR `target/conceptual_graph-1.0-SNAPSHOT-backend.jar`.

JavaFX загружает `application.properties` из classpath. Обязательные свойства `db.url`, `db.user`, `db.password` и `db.pool.max-size` описаны в [README](../README.md#javafx). Для смыслового режима доступны `ollama.url` (по умолчанию `http://localhost:11434`) и `ollama.model` (по умолчанию `llama3`). Выбор в диалоге «Модель Ollama» имеет приоритет над свойством модели. Для проверки основного графа флажок Wikipedia можно оставить снятым и работать в режиме «Граф: по расстоянию».

Spring загружает [`conceptgraph-server.properties`](../src/main/resources/conceptgraph-server.properties) и параметры из окружения. Используйте `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`. Для своего порта задайте `SERVER_PORT`. Параметр `conceptgraph.upload-directory` указывает на существующий доступный для записи каталог. По умолчанию приложение использует `java.io.tmpdir`.

## Ручная проверка

1. Подготовьте пустую локальную БД для пробного запуска, укажите её параметры в выбранном режиме и выполните шаги из [README](../README.md).
2. В JavaFX проанализируйте `data/input/test.html` из дерева файлов. Проверьте появление графа и отчёта, а также статус «БД: сохранено». Для проверки отдельных форматов можно выбрать файлы из той же папки.
3. Для Spring Boot отправьте запрос из README, проверьте `200`, UUID и соответствие `metrics` размерам массивов. В `psql`, подключённом к той же тестовой БД, подставьте UUID из ответа:

   ```sql
   SELECT d.name, count(o.id) AS occurrences
   FROM documents d LEFT JOIN occurrences o ON o.document_id = d.id
   WHERE d.path = 'upload:09cccc31-3766-4906-831b-450474565d75'
   GROUP BY d.id;
   ```

4. Сверьте результат с `document.name` и `metrics.occurrenceCount`. При повторном запросе проверьте новый UUID и наличие обеих записей по их ключам. Применённые миграции можно проверить в `flyway_schema_history` по успешным версиям `1` и `2`.

## Автоматические проверки

Обычный `mvn clean test` выполняет набор `*Test`. Смотрите итог Surefire и отчёты в `target/surefire-reports`. Условие `@BeforeAll` в `AnalysisHttpTest` при отсутствии `CG_SPRING_IT_URL` прерывает весь контейнер тестов. Surefire может показать для класса `Tests run: 0, Skipped: 0`. Успешный HTTP-прогон должен показать три выполненных теста класса и ноль пропусков. Классы `*IT` выбираются явно через `-Dtest`.

### HTTP и Spring Boot

Создайте отдельную локальную БД с точным именем `conceptgraph_spring01_it`. Роли теста нужны права на создание схемы и запись. Тест допускает URL только вида `jdbc:postgresql://127.0.0.1:<порт>/conceptgraph_spring01_it`. Он проверяет имя и адрес через `current_database()` и `host(inet_server_addr())` до запуска Flyway. Для каждого прогона создаётся отдельная схема `it_…`, HTTP-сервер получает свободный порт, файл сохраняется в тестовом временном каталоге.

```powershell
$env:CG_SPRING_IT_URL = 'jdbc:postgresql://127.0.0.1:5432/conceptgraph_spring01_it'
$env:CG_SPRING_IT_USER = 'cg_test'
$env:CG_SPRING_IT_PASSWORD = 'REPLACE_WITH_TEST_PASSWORD'
mvn test "-Dtest=AnalysisHttpTest" "-DfailIfNoTests=true"
```

Чтобы выполнить обычные тесты и HTTP-интеграцию при сборке, с этими же переменными запустите `mvn clean package`.

### JDBC, миграции, кэш и контрольный корпус

Для `PostgresIT` и `WikipediaCacheIT` используйте отдельные пустые локальные БД с именами по шаблону `conceptgraph_stab_test_[a-z0-9_]{1,39}`. Укажите адрес и учётные данные тестового PostgreSQL в локальном `application.properties` и задайте `db.pool.max-size` не меньше 2 для проверки блокировок. `AppConfig` принимает для тестов JDBC-адрес только с `localhost` или `127.0.0.1`, с необязательным портом и без параметров URL. Свойство `conceptgraph.testDatabase` меняет имя БД в этом адресе. Проверка JDBC подтверждает имя и loopback-адрес перед миграцией. По завершении верните локальную конфигурацию запуска, если использовали временные параметры.

```powershell
mvn test "-Dtest=PostgresIT" "-Dconceptgraph.testDatabase=conceptgraph_stab_test_jdbc"
mvn test "-Dtest=WikipediaCacheIT" "-Dconceptgraph.testDatabase=conceptgraph_stab_test_wiki_v0"
mvn test "-Dtest=WikipediaCacheIT" "-Dconceptgraph.testDatabase=conceptgraph_stab_test_wiki_v1" "-Dconceptgraph.seedV1=true"
```

Первый прогон кэша проверяет миграцию пустой БД. Прогон с `conceptgraph.seedV1=true` в другой пустой БД применяет V1, записывает строку старого кэша и проверяет её после применения V2. Wikipedia в тесте представлена локальным HTTP-стендом.

`ControlDocumentsIT` запускается без инициализации пула и с отключённой Wikipedia. Нужны исторические контрольные `river.html` и `nested/city.pdf` из локального набора CG-11/CG-12. По умолчанию они ищутся в `CG_CHECK/input`, можно указать распакованный каталог.

```powershell
mvn test "-Dtest=ControlDocumentsIT" "-Dconceptgraph.controlInput=CG_CHECK/input"
```

При наличии эталонного SHA-256 передайте его через `-Dconceptgraph.controlGraphSha256=<значение>`. Для ручной проверки на чистом клоне используйте HTML из `data/input`.

### Карта тестов

| Что проверяется | Класс и метод | Условие успеха |
| --- | --- | --- |
| Расстояние, порог и накопление веса | [`GraphBuilderTest.accumulatesRepeatedPairsAtExactWordDistances`, `shouldNotCreateEdgeOutsideThreshold`](../src/test/java/ru/conceptgraph/modules/analytics/GraphBuilderTest.java) | Вклады повторных пар складываются, пары за порогом исключаются. |
| UTF-16 и индексы слов | [`WordPositionsTest.mapsUtf16OffsetsInUnicodeWordsAndNames`, `countsWordsThatAreNotGraphNodes`](../src/test/java/ru/conceptgraph/modules/aiandnlp/service/WordPositionsTest.java) | Unicode-координаты дают ожидаемые индексы, расстояние учитывает промежуточные слова. |
| Разделы и страницы PDF | [`DocumentSectionsTest.physicalPdfPagesAreClippedAtFirstSection`](../src/test/java/ru/conceptgraph/modules/aiandnlp/service/DocumentSectionsTest.java) | Границы физических страниц ограничены длиной основного текста. |
| HTTP и запись | [`AnalysisHttpTest.returnsAndPersistsGraph`](../src/test/java/ru/conceptgraph/server/AnalysisHttpTest.java) | `200`, UUID и корректные ссылки на узлы, имя и число записанных вхождений совпадают, V1/V2 применены, кэш Wiki и каталог загрузок пусты. |
| Валидация HTTP | [`AnalysisHttpTest.rejectsInvalidUploadsAndCleansUp`](../src/test/java/ru/conceptgraph/server/AnalysisHttpTest.java) | Пустой файл даёт `400`, запрещённое расширение и подмена PDF дают `415`, повреждённый PDF — `422`, превышение размера — `413`, временных файлов нет. |
| Откат HTTP | [`AnalysisHttpTest.rollsBackGraphIfEdgeWriteFails`](../src/test/java/ru/conceptgraph/server/AnalysisHttpTest.java) | Искусственный запрет записи ребра даёт `503`. Число строк во всех четырёх таблицах графа остаётся прежним. |
| Повторный запуск и откат JDBC | [`PostgresIT.repeatThenChange`, `concurrentAnalysisOfOnePath`, `repeatedUpdateRollsBackExistingPositions`, `occurrenceFailure`, `edgeFailure`](../src/test/java/ru/conceptgraph/modules/aiandnlp/service/PostgresIT.java) | Повтор заменяет вхождения, конкурентный анализ согласован, сбой обновления сохраняет прежний размер и позиции, сбой вставки оставляет граф только в памяти. |
| Миграции и постоянный кэш | [`WikipediaCacheIT.migrateRestartAndExercisePersistentCache`](../src/test/java/ru/conceptgraph/modules/aiandnlp/service/WikipediaCacheIT.java) | V1/V2 успешны, старые значения читаются после миграции, после перезапуска есть попадания без HTTP, просроченные или повреждённые записи обходятся. |
| Регрессия на HTML и PDF | [`ControlDocumentsIT.htmlAndPdfWithoutWikipedia`](../src/test/java/ru/conceptgraph/modules/aiandnlp/service/ControlDocumentsIT.java) | Получено 25 узлов, 34 вхождения, 92 ребра без меток Wikipedia. При переданном эталоне совпадает SHA-256 графа. |

## Диагностика

| Симптом | Что проверить |
| --- | --- |
| `invalid target release: 26` | Версию JDK в выводе `mvn -version` или настройку JRE в Maven Runner. |
| JavaFX сообщает об отсутствии runtime | Main class должен быть `AppLauncher`, в classpath нужны зависимости Maven-модуля. |
| Прелоадер сообщает об отсутствии `application.properties` | Файл должен попасть в classpath из `src/main/resources`. Проверьте четыре обязательных свойства. |
| Ошибка подключения или Flyway | Проверьте адрес, порт, имя БД, роль и её права. Для первого прогона используйте пустую БД. При ошибке контрольной суммы проверьте историю миграций в выбранной БД. |
| `422` на PDF | Проверьте, извлекается ли основной текст. У скана без текстового слоя или повреждённого PDF Tika может не получить текст. |
| `503` после отправки файла | Проверьте доступность PostgreSQL и журнал сервера, включая сообщение о неподтверждённой записи и SQLState, если он имеется. |
| Ollama не отвечает | Проверьте адрес экземпляра, список установленных моделей и модель, выбранную в окне. |

## Измерения производительности

Для сравнения производительности отдельно фиксируйте версию проекта, формат и размер входа в байтах, JDK и параметры JVM, подключение PostgreSQL, состояние Wikipedia и Ollama, время и память. Исторический прогон синтетического TXT до 50 МБ описан в локальном отчёте стабилизации `CG_CHECK/REPORT.md` для `fix/stabilize-conceptgraph`, исходный SHA `8535c116`. В нём измерялся локальный `AnalysisService` без пула PostgreSQL, Wikipedia и Ollama. Для ручной проверки REST действует предел из [HTTP-контракта](API.md#загрузка-документа).
