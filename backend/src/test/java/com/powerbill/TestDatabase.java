package com.powerbill;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The PostgreSQL 17 + TimescaleDB container that every database test uses: the integration suites through
 * {@link IntegrationTestSupport} and the JPA slice tests directly. It starts once per JVM, and Testcontainers removes
 * it when the test run ends.
 */
public final class TestDatabase {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName
            .parse("timescale/timescaledb:latest-pg17"
                    + "@sha256:2f5e6969faa5cd7f4b075d65f124e30dc50d456b7b807e5c1acd9d51ba7df51c")
            .asCompatibleSubstituteFor("postgres"));

    static {
        POSTGRES.start();
    }

    private TestDatabase() {}

    /** Points the data source at the container, with the Core API's search path ({@code gridiq} first). */
    public static void register(DynamicPropertyRegistry config) {
        config.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "&currentSchema=gridiq,public");
        config.add("spring.datasource.username", POSTGRES::getUsername);
        config.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
