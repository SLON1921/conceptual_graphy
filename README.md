# ConceptGraph

ConceptGraph помогает исследователям и аналитикам находить понятия в документах и видеть, какие из них встречаются рядом. В JavaFX можно анализировать один файл или папку, исследовать граф, вхождения и статистику, сохранять граф в PNG и экспортировать понятия в CSV. По желанию можно уточнять омонимы через Wikipedia и строить смысловой граф через Ollama. Локальный REST API принимает один HTML или PDF и возвращает граф, вхождения и счётчики в JSON.

## Демонстрация приложения

### Понятийный граф

![Понятийный граф](docs/images/concept-graph.png)

### REST API

![Ответ REST API](docs/images/rest-api.png)

## Команда и распределение ответственности

ConceptGraph — командный технический проект студентов НИУ МИЭТ, направление «Программная инженерия».

Проект разработан командой из трёх человек.

### Роман Малинин — Java Backend Developer / Team Lead

- Проектирование архитектуры приложения и организация командной разработки.
- Распределение задач и координация интеграции модулей.
- Миграция серверной части на Spring Boot.
- Разработка REST API для анализа документов.
- Работа с PostgreSQL, JDBC, HikariCP и Flyway.
- Организация транзакционного сохранения результатов анализа.

GitHub: [riozaki1921](https://github.com/riozaki1921)

[Pull Request — миграция на Spring Boot](https://github.com/SLON1921/conceptual_graphy/pull/22)

## Окружение

- JDK 26 по [pom.xml](pom.xml). Сверьте версии в `java -version` и `mvn -version`.
- Maven или встроенный Maven IntelliJ IDEA.
- PostgreSQL с выделенной локальной БД и ролью, которой разрешены миграции Flyway и запись в эту БД. Ниже `5432` и `cg_local` — примеры порта и роли.

Из корня проекта в PowerShell выполните `mvn clean package`. В IntelliJ IDEA откройте проект как Maven-проект, установите JDK 26 в **Project Structure → Project SDK** и **Settings → Build, Execution, Deployment → Build Tools → Maven → Runner → JRE**. Откройте **Maven → Execute Maven Goal** и выполните `clean package`, если Maven запускается из IDE.

## JavaFX

1. Создайте `src/main/resources/application.properties` с локальными настройками. Файл исключён из Git и из итоговых JAR.

   ```properties
   db.url=jdbc:postgresql://127.0.0.1:5432/conceptgraph_desktop
   db.user=cg_local
   db.password=REPLACE_WITH_LOCAL_PASSWORD
   db.pool.max-size=4
   ```

2. Запустите конфигурацию **Application** с классом `ru.conceptgraph.modules.aiandnlp.view.AppLauncher`, classpath Maven-модуля проекта и JDK 26. Загрузчик проверит настройки, ресурсы OpenNLP и PostgreSQL, применит миграции и откроет окно.
3. Нажмите «Открыть папку» и выберите `data/input`. Выберите `test.html` в дереве и нажмите «Анализ файла» либо запустите «Анализ папки». Окно запускается отдельным процессом и вызывает сервис анализа напрямую.

## Spring Boot

После сборки запустите `target/conceptual_graph-1.0-SNAPSHOT-backend.jar` из PowerShell. В IntelliJ можно запустить `ru.conceptgraph.server.ConceptGraphServer` с JDK 26 и теми же переменными окружения в конфигурации запуска.

```powershell
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:5432/conceptgraph_backend'
$env:SPRING_DATASOURCE_USERNAME = 'cg_local'
$env:SPRING_DATASOURCE_PASSWORD = 'REPLACE_WITH_LOCAL_PASSWORD'
java -jar target/conceptual_graph-1.0-SNAPSHOT-backend.jar
```

В другом терминале из корня проекта выполните контрольный запрос. Можно подставить путь к [test.html](data/input/test.html) или к собственному небольшому HTML с текстом.

```powershell
curl.exe -i -F "file=@data/input/test.html" http://127.0.0.1:8080/api/analyses
```

Ожидается HTTP `200` с `document.id` и полями `nodes`, `edges`, `occurrences`, `metrics`. Запись можно проверить в `documents` по ключу `upload:<document.id>` и сверить число вхождений с ответом. Порядок проверки описан в [руководстве по разработке](docs/DEVELOPMENT.md#ручная-проверка).

## Документация

- [Архитектура и карта кода](docs/ARCHITECTURE.md)
- [HTTP API и примеры](docs/API.md)
- [Сборка, настройки и проверки](docs/DEVELOPMENT.md)
