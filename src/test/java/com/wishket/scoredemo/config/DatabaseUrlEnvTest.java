package com.wishket.scoredemo.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

class DatabaseUrlEnvTest {

    private final DatabaseUrlEnvironmentPostProcessor processor =
            new DatabaseUrlEnvironmentPostProcessor();

    private StandardEnvironment envWith(String url) {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("DATABASE_URL", url)));
        return env;
    }

    @Test
    void postgresUrlIsConvertedToJdbcDatasource() {
        var env = envWith("postgresql://score:s3cret@db.example.com:5432/score-demo");
        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://db.example.com:5432/score-demo");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("score");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("s3cret");
    }

    @Test
    void postgresSchemeAliasIsAlsoAccepted() {
        var env = envWith("postgres://u:p@host:5432/db");
        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://host:5432/db");
    }

    @Test
    void explicitDatasourceUrlWins() {
        var env = envWith("postgresql://u:p@host:5432/db");
        env.getPropertySources().addFirst(new MapPropertySource("explicit",
                Map.of("spring.datasource.url", "jdbc:postgresql://other:5432/x")));
        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://other:5432/x");
    }

    @Test
    void missingDatabaseUrlIsIgnored() {
        var env = new StandardEnvironment();
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url")).isNull();
    }

    @Test
    void blankDatabaseUrlIsIgnored() {
        var env = envWith("   ");
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url")).isNull();
    }

    @Test
    void nonPostgresSchemeIsIgnored() {
        var env = envWith("mysql://u:p@host:3306/db");
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url")).isNull();
    }

    @Test
    void missingHostIsIgnored() {
        var env = envWith("postgresql:///db");
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url")).isNull();
    }

    @Test
    void queryStringAndDefaultPortArePreserved() {
        var env = envWith("postgresql://u:p@host/db?sslmode=require");
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://host/db?sslmode=require");
    }

    @Test
    void userWithoutPasswordLeavesPasswordUnset() {
        var env = envWith("postgresql://u@host:5432/db");
        processor.postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://host:5432/db");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("u");
        assertThat(env.getProperty("spring.datasource.password")).isNull();
    }
}
