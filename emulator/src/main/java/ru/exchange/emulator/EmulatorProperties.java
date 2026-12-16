package ru.exchange.emulator;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("emulator")
public record EmulatorProperties(String apiKey, String callbackUrl, String callbackKey, Duration executionDelay,
                                 boolean workersEnabled) {
}
