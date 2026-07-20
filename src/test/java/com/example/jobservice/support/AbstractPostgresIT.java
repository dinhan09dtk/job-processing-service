package com.example.jobservice.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for Postgres-backed integration tests. The container is started once
 * in a static initializer and never stopped explicitly (Ryuk reaps it at JVM exit) -
 * the "singleton container" pattern. Letting {@code @Testcontainers}/{@code @Container}
 * manage the field instead would stop the (shared, static) container after the first
 * subclass's tests finish, leaving every later test class unable to connect.
 *
 * <p>Because the container (and its data) is shared across every test class in the
 * same JVM fork, each test starts from an empty {@code jobs} table so assertions
 * never see leftover rows from another test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractPostgresIT {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    static {
        POSTGRES.start();
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void disableDockerCompose(DynamicPropertyRegistry registry) {
        registry.add("spring.docker.compose.enabled", () -> "false");
    }

    @BeforeEach
    void cleanJobsTable() {
        jdbcTemplate.update("TRUNCATE TABLE jobs");
    }
}
