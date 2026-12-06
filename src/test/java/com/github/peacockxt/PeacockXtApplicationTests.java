package com.github.peacockxt;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PeacockXtApplicationTests extends AbstractIntegrationTest {

    /**
     * Verifies the full Spring Boot application context boots against Testcontainers
     * (MySQL 8.4 seeded with Database.sql, Redis, RabbitMQ, and MinIO/Silo).
     *
     * <p><b>Request / Input:</b> None (context startup + seed row count queries on MySQL).</p>
     * <p><b>Expected Output:</b> Context loads cleanly; {@code user} table contains 30 seeded rows,
     * {@code team} contains 10 seeded rows, {@code event} contains 47 seeded rows without {@code number_attend}.</p>
     */
    @Test
    void contextLoadsAndSeedDatabaseIsReady() {
        Integer users = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `user`", Integer.class);
        Integer teams = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `team`", Integer.class);
        Integer events = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `event`", Integer.class);

        assertThat(users).isEqualTo(30);
        assertThat(teams).isEqualTo(10);
        assertThat(events).isEqualTo(47);
    }
}
