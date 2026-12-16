package ru.exchange.app.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import ru.exchange.app.exchange.ExternalSystem;

/** Подменяет порт внешней системы управляемой реализацией. */
@TestConfiguration
public class FakeExternalSystemConfig {
    @Bean
    @Primary
    ExternalSystem fakeExternalSystem() {
        return new FakeExternalSystem();
    }
}
