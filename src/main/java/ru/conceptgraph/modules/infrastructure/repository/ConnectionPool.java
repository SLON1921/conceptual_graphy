package ru.conceptgraph.modules.infrastructure.repository;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import java.sql.Connection;
import java.sql.SQLException;

import static ru.conceptgraph.core.config.AppConfig.*;

/**
 * Компонент инфраструктурного слоя для управления пулом соединений с БД PostgreSQL.
 * Реализует высокопроизводительное управление подключениями с помощью библиотеки HikariCP
 * и автоматически управляет миграциями схемы базы данных через Flyway.
 *
 * Пул публикуется после проверки подключения и миграций в SystemPreloader.
 *
 * @author Рома (Разработчик Б — Инфраструктура и БД)
 * @version 1.1
 * @since Этап 1
 */
public class ConnectionPool {

    /** Экземпляр источника данных HikariCP, разделяемый между всеми потоками приложения */
    private static volatile HikariDataSource dataSource;

    /** Приватный конструктор для предотвращения создания экземпляров утилитарного класса */
    private ConnectionPool() {}

    public static synchronized void initialize() {
        if (dataSource != null && !dataSource.isClosed()) return;
        HikariDataSource pool = null;
        try {
            HikariConfig config = new HikariConfig();

            // Основные параметры авторизации в БД
            config.setJdbcUrl(getDbUrl());
            config.setUsername(getDbUsername());
            config.setPassword(getDbPassword());


            // Настройка размеров пула
            config.setMaximumPoolSize(getMaxPoolSize());
            config.setMinimumIdle(2);

            // Настройка таймаутов (в миллисекундах)
            config.setIdleTimeout(30000);        // 30 секунд удержания простаивающего соединения
            config.setConnectionTimeout(20000);   // 20 секунд ожидания свободного соединения из пула

            config.addDataSourceProperty("reWriteBatchedInserts", "true");

            pool = new HikariDataSource(config);
            String expected = System.getProperty("conceptgraph.testDatabase");
            if (expected != null) {
                try (var connection = pool.getConnection();
                     var query = connection.createStatement();
                     var row = query.executeQuery("SELECT current_database(), inet_server_addr() IN ('127.0.0.1', '::1')")) {
                    if (!row.next() || !expected.equals(row.getString(1)) || !row.getBoolean(2)) {
                        throw new SQLException("Не подтверждена локальная тестовая БД");
                    }
                }
            }
            System.out.println("[HikariCP] Пул соединений с PostgreSQL успешно запущен.");

            System.out.println("[Flyway] Проверка и применение миграций базы данных...");
            Flyway flyway = Flyway.configure()
                    .dataSource(pool)
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(false)
                    .load();
            flyway.migrate();
            dataSource = pool;
            System.out.println("[Flyway] Миграции успешно применены. База данных актуальна.");
        } catch (Exception | LinkageError e) {
            if (pool != null) pool.close();
            throw new IllegalStateException("Ошибка подключения PostgreSQL или миграции Flyway ("
                    + e.getClass().getSimpleName() + ")", e);
        }
    }

    public static Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Пул соединений не был инициализирован!");
        }
        return dataSource.getConnection();
    }

    /**
     * Возвращает прямой экземпляр источника данных HikariDataSource.
     * Требуется для интеграции со сторонними библиотеками миграции или тестирования (Flyway).
     *
     * @return Текущий экземпляр {@link HikariDataSource}
     */
    public static HikariDataSource getDataSource(){
        return dataSource;
    }

    /**
     * Корректно останавливает пул соединений HikariCP и закрывает все активные
     * физические подключения к PostgreSQL, предотвращая утечки ресурсов.
     */
    public static synchronized void shutdown(){
        if (dataSource != null) {
            dataSource.close();
            System.out.println("[HikariCP] Пул соединений успешно остановлен.");
        }
    }
}
