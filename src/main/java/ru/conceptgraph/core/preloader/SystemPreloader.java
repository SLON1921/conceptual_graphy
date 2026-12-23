package ru.conceptgraph.core.preloader;

import javafx.application.Platform;
import javafx.application.Preloader;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import ru.conceptgraph.core.config.AppConfig;
import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.modules.aiandnlp.service.OpenNlpEngine;
import java.util.concurrent.CountDownLatch;

public class SystemPreloader extends Preloader {

    private Stage preloaderStage;
    private ProgressBar progressBar;
    private Label statusLabel;

    /** Открывается, когда все проверки прошли: MainApplication ждёт его перед показом окна */
    private static final CountDownLatch CHECKS_PASSED = new CountDownLatch(1);

    public static void awaitChecks() throws InterruptedException {
        CHECKS_PASSED.await();
    }

    @Override
    public void start(Stage primaryStage) {
        this.preloaderStage = primaryStage;

        // Настройка легковесного UI без стандартных рамок ОС
        primaryStage.initStyle(StageStyle.UNDECORATED);

        progressBar = new ProgressBar(0.0);
        progressBar.setPrefWidth(350);

        statusLabel = new Label("Инициализация ядра системы...");
        statusLabel.setStyle("-fx-text-fill: #333333; -fx-font-size: 12px;");

        Label titleLabel = new Label("Понятийный Граф");
        titleLabel.setStyle("-fx-text-fill: #1E88E5; -fx-font-size: 20px; -fx-font-weight: bold;");

        VBox root = new VBox(15, titleLabel, progressBar, statusLabel);
        root.setAlignment(Pos.CENTER);
        root.setPadding(new Insets(20));
        root.setStyle("-fx-background-color: #FFFFFF; -fx-border-color: #D3D3D3; -fx-border-width: 1;");

        Scene scene = new Scene(root, 400, 180);
        primaryStage.setScene(scene);
        Platform.setImplicitExit(false);
        primaryStage.show();

        // Запуск сквозного тестирования окружения в фоновом потоке
        Thread validationThread = new Thread(this::runSystemChecks);
        validationThread.setDaemon(true);
        validationThread.start();
    }

    /**
     * Конвейер проверок готовности инфраструктуры
     */
    private void runSystemChecks() {
        try {
            // Шаг 1: Проверка версии Java Runtime Environment (JRE)
            updateProgress("Проверка версии JRE...", 0.2);
            validateJreVersion();
            updateProgress("Проверка настроек и OpenNLP...", 0.5);
            checkReadiness();
            updateProgress("Все системы готовы к работе", 1.0);

            // Закрытие прелоадера и переход к главному окну
            Platform.runLater(() -> preloaderStage.close());
            CHECKS_PASSED.countDown();

        } catch (Exception | LinkageError e) {
            Platform.runLater(() -> {
                showCriticalErrorAlert(e.getMessage());
                System.exit(1); // Блокировка дальнейшего запуска
            });
        }
    }

    /**
     * Валидация версии JRE
     */
    private void validateJreVersion() {
        String version = System.getProperty("java.version");
        int majorVersion = Runtime.version().feature();

        if (majorVersion < 26) {
            throw new IllegalStateException(
                    "Неподдерживаемая версия JRE: " + version + ". Требуется версия Java 26 или выше."
            );
        }
    }

    /**
     * Проверка структуры и наличия файла настроек application.properties
     */
    public static void checkReadiness() {
        AppConfig.loadProperties();
        if (SystemPreloader.class.getResource("/ru/conceptgraph/modules/aiandnlp/view/window.css") == null) {
            throw new IllegalStateException("Не найден window.css");
        }
        new OpenNlpEngine();
        ConnectionPool.initialize();
    }

    private void updateProgress(String status, double progress) {
        Platform.runLater(() -> {
            statusLabel.setText(status);
            progressBar.setProgress(progress);
        });
    }

    /**
     * Вывод модального окна в случае падения одной из проверок
     */
    private void showCriticalErrorAlert(String errorMessage) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Ошибка запуска приложения");
        alert.setHeaderText("Критический сбой окружения (SystemPreloader)");
        alert.setContentText(errorMessage);
        alert.showAndWait();
    }
}
