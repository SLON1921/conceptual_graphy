package ru.conceptgraph.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

@SpringBootApplication
public class ConceptGraphServer {
    public static void main(String[] args) {
        application().run(args);
    }

    static SpringApplication application() {
        var application = new SpringApplication(ConceptGraphServer.class);
        application.setDefaultProperties(Map.of("spring.config.name", "conceptgraph-server"));
        return application;
    }
}
