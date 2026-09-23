package com.wishket.scoredemo.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 만료 경계 판정 등 시간 의존 로직이 테스트 가능하도록 Clock을 주입한다. */
@Configuration
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
