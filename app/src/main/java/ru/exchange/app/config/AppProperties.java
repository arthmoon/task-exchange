package ru.exchange.app.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("exchange")
public record AppProperties(External external, Delivery delivery, Channel channel, Reconcile reconcile,
                            Auth auth, Demo demo) {

    public record External(String baseUrl, String apiKey, String callbackKey,
                           Duration connectTimeout, Duration requestTimeout) {
    }

    public record Delivery(boolean enabled, Duration pollInterval, int batchSize, Duration lease,
                           Duration backoffBase, Duration backoffMax, int stalledAfterAttempts) {
    }

    public record Channel(int unavailableAfterFailures, Duration probeInterval, Duration returnDeferredAfter) {
    }

    public record Reconcile(Duration resultOverdueAfter, Duration interval) {
    }

    public record Auth(Duration tokenTtl) {
    }

    public record Demo(boolean users) {
    }
}
