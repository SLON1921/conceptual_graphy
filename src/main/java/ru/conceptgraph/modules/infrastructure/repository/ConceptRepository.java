package ru.conceptgraph.modules.infrastructure.repository;

import java.sql.*;

import ru.conceptgraph.shared.EntityType;
import ru.conceptgraph.shared.Edge;
import java.util.List;

/**
 * Репозиторий инфраструктурного слоя для управления данными в СУБД PostgreSQL.
 * Обеспечивает высокопроизводительную пакетную обработку, транзакционную целостность
 * и мапинг типов данных Java на кастомные перечисления СУБД.
 *
 * @author Рома (Разработчик Б)
 * @version 1.1
 * @since Этап 1
 */
public class ConceptRepository {
    /**
     * Сохраняет метаданные обрабатываемого файла в таблицу 'documents'.
     * При совпадении ключа обновляет имя, размер и время разбора, сохраняя ID.
     *
     * @param name Название файла с расширением (например, "report.pdf").
     * @param path Уникальный ключ документа: нормализованный путь JavaFX или {@code upload:<UUID>}.
     * @param size Физический размер файла в байтах.
     * @return Сгенерированный или существующий числовой ID документа (первичный ключ).
     * @throws SQLException Если произошло критическое падение сессии или структуры БД.
     */
    public static Long saveDocument(String name, String path, Long size) throws SQLException {
        try (Connection conn = ConnectionPool.getConnection()) {
            return saveDocument(conn, name, path, size);
        }
    }

    public static Long saveDocument(Connection conn, String name, String path, Long size) throws SQLException {
        String sql = "INSERT INTO documents (name, path, size) VALUES (?, ?, ?) " +
                "ON CONFLICT (path) DO UPDATE SET name=EXCLUDED.name, size=EXCLUDED.size, parsed_at = CURRENT_TIMESTAMP RETURNING id";

        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {

            pstmt.setString(1, name);
            pstmt.setString(2, path);
            pstmt.setLong(3, size);

            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        throw new SQLException("Ошибка сохранения документа в БД:" + path);
    }

    /**
     * Сохраняет уникальный очищенный термин в справочник понятий 'concepts'.
     * Автоматически мапит Java Enum на тип concept_type внутри PostgreSQL.
     * При совпадении значения обновляет тип и возвращает ID существующей записи.
     *
     * @param value Очищенное слово (понятие), найденное в тексте.
     * @param type Категория сущности, ограниченная строгим перечислением Java.
     * @return Уникальный числовой ID понятия из базы данных.
     * @throws SQLException При нарушении ограничений целостности СУБД.
     */
    public static Long saveConcept(String value, EntityType type) throws SQLException {
        try (Connection conn = ConnectionPool.getConnection()) {
            return saveConcept(conn, value, type);
        }
    }

    public static Long saveConcept(Connection conn, String value, EntityType type) throws SQLException {
        String sql = "INSERT INTO concepts (value, type) VALUES (?, ?::concept_type) " +
                "ON CONFLICT (value) DO UPDATE SET type = EXCLUDED.type RETURNING id";

        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {

            pstmt.setString(1, value);
            pstmt.setString(2, type.name());

            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        throw new SQLException("Ошибка сохранения понятия в БД:" + value);
    }

    /**
     * Регистрирует точную символьную координату вхождения слова в документ.
     * Если данное слово на этой же позиции в документе уже записано, запрос игнорируется.
     *
     * @param documentId Числовой ID документа из таблицы 'documents'.
     * @param conceptId Числовой ID слова из справочника 'concepts'.
     * @param position Смещение от начала извлечённого основного текста в единицах UTF-16.
     * @throws SQLException При падении сетевого соединения с PostgreSQL.
     */
    public static void saveOccurrences(Long documentId, Long conceptId, int position) throws SQLException {
        try (var connection = ConnectionPool.getConnection(); var batch = occurrences(connection)) {
            addOccurrence(batch, documentId, conceptId, position);
            batch.executeBatch();
        }
    }

    public static PreparedStatement occurrences(Connection conn) throws SQLException {
        return conn.prepareStatement("INSERT INTO occurrences (document_id, concept_id, position) VALUES (?, ?, ?) "
                + "ON CONFLICT (document_id, concept_id, position) DO NOTHING");
    }

    public static void addOccurrence(PreparedStatement batch, long document, long concept, int position)
            throws SQLException {
        batch.setLong(1, document);
        batch.setLong(2, concept);
        batch.setInt(3, position);
        batch.addBatch();
    }

    public static void clearPositions(Connection conn, long document) throws SQLException {
        try (var statement = conn.prepareStatement("DELETE FROM occurrences WHERE document_id = ?")) {
            statement.setLong(1, document);
            statement.executeUpdate();
        }
    }

    @FunctionalInterface
    public interface Transaction<T> {
        T execute(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface ConnectionProvider {
        /** Выдаёт соединение по запросу репозитория. Закрывает его вызывающая сторона. */
        Connection getConnection() throws SQLException;
    }

    public static <T> T inTransaction(Transaction<T> operation) throws SQLException {
        return inTransaction(ConnectionPool::getConnection, operation);
    }

    /**
     * Берёт одно соединение перед callback и закрывает после завершения транзакции.
     * Callback использует его для всех связанных записей. Результат возвращается после commit.
     * При сбое callback или commit выполняется попытка rollback, ошибка отката добавляется к исходной.
     *
     * @param connections поставщик соединения с PostgreSQL
     * @param operation операции над общим соединением без автоматической фиксации
     * @throws SQLException при ошибке JDBC
     */
    public static <T> T inTransaction(ConnectionProvider connections, Transaction<T> operation) throws SQLException {
        try (var connection = connections.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = operation.execute(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    /**
     * Пакетно записывает рёбра в отдельной транзакции.
     * При совпадении пары ID обновляет вес. При сохранении целого графа используется
     * перегрузка с соединением из общей транзакции.
     *
     * @param edges Список параметризованных объектов-рекордов ребер графа связей.
     * @throws SQLException При падении транзакции (автоматически вызывает rollback).
     */
    public static void saveGraphEdges(List<Edge> edges) throws SQLException {
        inTransaction(conn -> {
            saveGraphEdges(conn, edges);
            return null;
        });
    }

    public static void saveGraphEdges(Connection conn, List<Edge> edges) throws SQLException {
        String sql = "INSERT INTO graph_edges (source_concept_id, target_concept_id, weight) VALUES (?, ?, ?) " +
                "ON CONFLICT (source_concept_id, target_concept_id) DO UPDATE SET weight = EXCLUDED.weight;";

        try (var statement = conn.prepareStatement(sql)) {
            int pending = 0;
            for (Edge edge : edges) {
                statement.setLong(1, edge.sourceConceptId());
                statement.setLong(2, edge.targetConceptId());
                statement.setDouble(3, edge.weight());
                statement.addBatch();
                if (++pending == 1000) {
                    statement.executeBatch();
                    pending = 0;
                }
            }
            if (pending > 0) statement.executeBatch();
        }
    }
}
