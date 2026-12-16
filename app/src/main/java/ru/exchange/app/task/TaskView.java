package ru.exchange.app.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Задание, как его видит пользователь. displayStatus отличается от status только значением DELAYED. */
public record TaskView(UUID id, long number, String kind, String recipient, BigDecimal amount, String comment,
                       String status, String displayStatus, String statusLabel, boolean actionRequired,
                       String hint, String ownerLogin, String ownerName, OffsetDateTime createdAt,
                       OffsetDateTime updatedAt, OffsetDateTime finishedAt, String reasonCategory,
                       String reasonMessage, String cancelNote, Link retryOf, List<Link> retriedBy,
                       boolean canCancel, boolean canRetry, Exchange exchange) {

    public record Link(UUID id, long number, String statusLabel) {
    }

    /** Сведения об обмене — только для оператора и наблюдателя. */
    public record Exchange(UUID operationId, long externalSeq, String deliveryKind, String deliveryState,
                           int attempts, OffsetDateTime nextAttemptAt, String lastError,
                           boolean channelBlocked) {
    }
}
