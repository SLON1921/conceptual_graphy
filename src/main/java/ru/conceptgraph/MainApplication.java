package ru.conceptgraph;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.stage.Stage;

import ru.conceptgraph.modules.infrastructure.repository.ConnectionPool;
import ru.conceptgraph.core.errors.AppExceptionHandler;
import ru.conceptgraph.core.preloader.SystemPreloader;
import ru.conceptgraph.modules.aiandnlp.view.MainWindow;

/**
 * Точка входа: SystemPreloader проверяет Java, настройки и PostgreSQL,
 * потом открывается главное окно. Само окно — в MainWindow.
 */
public class MainApplication extends Application {

    /**
     * Ждём, пока прелоадер пройдёт проверки: окно открывается только после них.
     * При ошибке прелоадер сам показывает сообщение и закрывает программу.
     */
    @Override
    public void init() throws InterruptedException {
        if (System.getProperty("javafx.preloader") != null) {
            // Окно прелоадера закроется раньше, чем откроется наше: без этого JavaFX решит, что окон нет, и выйдет
            Platform.setImplicitExit(false);
            SystemPreloader.awaitChecks();
        } else {
            SystemPreloader.checkReadiness();
        }
    }

    @Override
    public void start(Stage stage) {
        Thread.setDefaultUncaughtExceptionHandler(new AppExceptionHandler());
        new MainWindow(stage).show();
        Platform.setImplicitExit(true);
    }

    @Override
    public void stop() {
        ConnectionPool.shutdown();
    }

    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--self-test")) {
            if (!runSelfTests()) System.exit(1);
            return;
        }
        System.setProperty("javafx.preloader", SystemPreloader.class.getName());
        launch(args);
    }

    private static boolean runSelfTests(){
        try {
            org.junit.platform.launcher.LauncherDiscoveryRequest request =
                    org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request()
                            .selectors(org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage("ru.conceptgraph"))
                            .filters(org.junit.platform.engine.discovery.ClassNameFilter.includeClassNamePatterns(
                                    org.junit.platform.engine.discovery.ClassNameFilter.STANDARD_INCLUDE_PATTERN))
                            .build();

            org.junit.platform.launcher.Launcher launcher =
                    org.junit.platform.launcher.core.LauncherFactory.create();

            org.junit.platform.launcher.listeners.SummaryGeneratingListener listener =
                    new org.junit.platform.launcher.listeners.SummaryGeneratingListener();

            launcher.registerTestExecutionListeners(listener);

            // Выполнение тестов
            launcher.execute(request);

            org.junit.platform.launcher.listeners.TestExecutionSummary summary = listener.getSummary();

            // Логирование результатов в консоль разработчика
            System.out.printf("[SELF-TEST] Всего тестов запущено: %d%n", summary.getTestsStartedCount());
            System.out.printf("[SELF-TEST] Успешно: %d%n", summary.getTestsSucceededCount());
            System.out.printf("[SELF-TEST] Сбоев: %d%n", summary.getTestsFailedCount());

            if (summary.getTestsSucceededCount() == 0 || summary.getTotalFailureCount() != 0
                    || summary.getTestsAbortedCount() != 0 || summary.getContainersAbortedCount() != 0) {
                System.err.println("[SELF-TEST] Детализация ошибок выполнения тестов:");
                summary.printFailuresTo(new java.io.PrintWriter(System.err));
                return false;
            }
            return true;
        } catch (Exception e) {
            System.err.println("[SELF-TEST ERROR] Не удалось инициализировать JUnit движок: " + e.getMessage());
            return false;
        }
    }
}