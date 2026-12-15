package com.example.smartrec.health;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class WorkerControlHealthIndicatorContextTest {

    @Test
    void springCreatesProductionBeanWhenTestConstructorAlsoExists() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RestTemplateBuilder.class, () -> new RestTemplateBuilder());
            context.register(WorkerControlHealthIndicator.class);
            context.refresh();

            assertNotNull(context.getBean(WorkerControlHealthIndicator.class));
        }
    }
}
