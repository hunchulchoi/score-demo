package com.wishket.scoredemo.cafe24;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class Cafe24Config {

    /** 테스트에서 MockRestServiceServer에 바인딩할 수 있도록 Builder를 빈으로 둔다. */
    @Bean
    RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }
}
