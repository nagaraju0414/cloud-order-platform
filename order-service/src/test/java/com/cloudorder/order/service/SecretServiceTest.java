package com.cloudorder.order.service;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SecretServiceTest {

    @Test
    void usesGcpProjectIdEnvironmentVariable() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new SystemEnvironmentPropertySource(
                            "testEnvironment",
                            Map.of("GCP_PROJECT_ID", "test-project")));
            context.register(SecretService.class);
            context.refresh();

            assertEquals(
                    "projects/test-project/secrets/order-service-secret/versions/latest",
                    context.getBean(SecretService.class).secretVersionName());
        }
    }

    @Test
    void defaultsToDeploymentProjectIdWhenNotConfigured() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(SecretService.class);
            context.refresh();

            assertEquals(
                    "projects/cloud-order-platform-517608/secrets/order-service-secret/versions/latest",
                    context.getBean(SecretService.class).secretVersionName());
        }
    }
}
