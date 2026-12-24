# HTTP API ConceptGraph

[К README](../README.md)

## Загрузка документа

`POST http://127.0.0.1:8080/api/analyses` принимает `multipart/form-data` с обязательной файловой частью `file`. Допустимы расширения `.html`, `.htm` и `.pdf` без учёта регистра. Контроллер сверяет MIME, определённый Apache Tika по байтам, с разрешённым для расширения. HTML допускает `text/html` или `application/xhtml+xml`, PDF — `application/pdf`.

Лимит файла — `5MB` (5 242 880 байт). Лимит всего multipart-запроса, включая заголовки частей и границы, — `5184KB` (5 308 416 байт). Настройки входят в [conceptgraph-server.properties](../src/main/resources/conceptgraph-server.properties). Сервер по умолчанию слушает loopback.

Контроллер берёт базовое имя файла, нормализует Unicode в NFC, удаляет управляющие и форматирующие символы и при необходимости сокращает имя до 255 кодовых точек с сохранением расширения. Для анализа используется отдельная временная копия. Контроллер удаляет её в `finally`, в том числе при отказе после копирования.

```powershell
curl.exe -i -F "file=@data/input/test.html" http://127.0.0.1:8080/api/analyses
```

## Ответ

Иллюстративный JSON для документа с двумя понятиями. ID, координаты и счётчики в примере условные.

```json
{
  "document": {
    "id": "09cccc31-3766-4906-831b-450474565d75",
    "name": "example.html",
    "sizeBytes": 78,
    "textLength": 9
  },
  "nodes": [
    {"id": "41", "value": "Java", "type": "TECHNOLOGY", "startChar": 0, "endChar": 4, "frequency": 1},
    {"id": "42", "value": "Git", "type": "TECHNOLOGY", "startChar": 5, "endChar": 8, "frequency": 1}
  ],
  "edges": [
    {"id": "41:42", "sourceId": "41", "targetId": "42", "weight": 1.0, "label": "связан"}
  ],
  "occurrences": [
    {"documentId": "09cccc31-3766-4906-831b-450474565d75", "nodeId": "41", "position": 0},
    {"documentId": "09cccc31-3766-4906-831b-450474565d75", "nodeId": "42", "position": 5}
  ],
  "metrics": {"nodeCount": 2, "edgeCount": 1, "occurrenceCount": 2, "personCount": 0, "dateCount": 0}
}
```

| Поле | Значение |
| --- | --- |
| `document` | `id` — внешний UUID загрузки, `name` — очищенное имя, `sizeBytes` — размер файла в байтах, `textLength` — длина извлечённого основного текста в единицах UTF-16. |
| `nodes` | `id` — числовой ID понятия в PostgreSQL, представленный строкой. `value` — название, `type` — `TECHNOLOGY`, `PRODUCT`, `GEOGRAPHY` или `PERSON`. `startChar` и `endChar` — полуоткрытый диапазон первого вхождения в UTF-16, `frequency` — число вхождений понятия. |
| `edges` | `sourceId` и `targetId` ссылаются на узлы и задают неориентированную пару в порядке возрастания числовых ID. `id` имеет вид `sourceId:targetId`. `weight` — нормализованный вес по расстоянию, `label` — метка связи. |
| `occurrences` | `documentId` совпадает с UUID в `document`. `nodeId` ссылается на понятие. `position` — смещение UTF-16 с нуля в основном тексте. |
| `metrics` | Количество узлов, рёбер и вхождений в ответе, а также количество найденных упоминаний людей и дат по отчёту документа. |

Поля сверены с [`AnalysisResponse`](../src/main/java/ru/conceptgraph/server/AnalysisResponse.java). UUID выдаётся после проверки формата. Повторная загрузка тем же запросом получает новый UUID и новую строку `documents`. Общие понятия могут переиспользоваться по значению. Обработка и запись выполняются внутри запроса, `200` возвращается после подтверждения транзакции.

## Статусы

| HTTP | Условие |
| --- | --- |
| `200 OK` | Извлечён основной текст, граф рассчитан, транзакция записи подтверждена. |
| `400 Bad Request` | Отсутствует файловая часть `file`, файл пуст или Spring обнаружил некорректный multipart-запрос. |
| `413 Content Too Large` | Spring обнаружил превышение лимита файла или всего multipart-запроса. |
| `415 Unsupported Media Type` | Расширение отсутствует или запрещено, содержимое не соответствует допустимому формату либо запрос не удовлетворяет `consumes = multipart/form-data`. |
| `422 Unprocessable Content` | Загрузка прошла проверку формата, но основной текст пуст или чтение завершилось ошибкой. Например, у PDF распознаётся сигнатура, но Tika не может разобрать документ. |
| `503 Service Unavailable` | Сервис вернул `null` или запись графа не подтверждена. Сюда относятся сбои получения соединения и ошибки JDBC при записи. |

Ошибки, обработанные приложением, возвращаются в формате Spring `ProblemDetail` с HTTP-статусом и пояснением для клиента. Условия заданы в [`AnalysisController`](../src/main/java/ru/conceptgraph/server/AnalysisController.java) и [`AnalysisErrors`](../src/main/java/ru/conceptgraph/server/AnalysisErrors.java). Проверяемые HTTP-сценарии перечислены в [руководстве по разработке](DEVELOPMENT.md#карта-тестов).
