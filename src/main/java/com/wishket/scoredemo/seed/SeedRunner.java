package com.wishket.scoredemo.seed;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** score.seed.enabled=true일 때 기동 시 샘플 시드를 실행한다(멱등). */
@Component
@ConditionalOnProperty(name = "score.seed.enabled", havingValue = "true")
public class SeedRunner implements ApplicationRunner {

    private final SeedService seedService;
    private final DemoDataSeeder demoDataSeeder;

    public SeedRunner(SeedService seedService, DemoDataSeeder demoDataSeeder) {
        this.seedService = seedService;
        this.demoDataSeeder = demoDataSeeder;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedService.run();
        demoDataSeeder.run();
    }
}
