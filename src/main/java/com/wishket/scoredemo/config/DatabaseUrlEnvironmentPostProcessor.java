package com.wishket.scoredemo.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

/**
 * PaaS 스타일의 DATABASE_URL(postgres://user:pass@host:port/db)을
 * Spring의 spring.datasource.* 프로퍼티로 변환한다.
 * spring.datasource.url이 이미 설정되어 있으면 건드리지 않는다.
 */
public class DatabaseUrlEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        String url = env.getProperty("DATABASE_URL");
        if (url == null || url.isBlank() || env.containsProperty("spring.datasource.url")) {
            return;
        }

        URI uri = URI.create(url.replaceFirst("^postgres(ql)?://", "postgresql://"));
        if (!"postgresql".equals(uri.getScheme()) || uri.getHost() == null) {
            return;
        }

        String jdbcUrl = "jdbc:postgresql://" + uri.getHost()
                + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                + (uri.getPath() != null ? uri.getPath() : "")
                + (uri.getQuery() != null ? "?" + uri.getQuery() : "");

        Map<String, Object> props = new HashMap<>();
        props.put("spring.datasource.url", jdbcUrl);
        if (uri.getUserInfo() != null) {
            String[] ui = uri.getUserInfo().split(":", 2);
            props.put("spring.datasource.username", ui[0]);
            if (ui.length > 1) {
                props.put("spring.datasource.password", ui[1]);
            }
        }
        env.getPropertySources().addLast(new MapPropertySource("databaseUrl", props));
    }
}
