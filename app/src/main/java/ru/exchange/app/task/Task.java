package ru.exchange.app.task;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

public record Task(UUID id, long number, long ownerId, UUID operationId, String kind, String recipient,
                   BigDecimal amount, String comment, TaskStatus status, UUID retryOf, long externalSeq,
                   String reasonCategory, String reasonCode, String reasonMessage, String cancelNote,
                   OffsetDateTime acceptedAt, OffsetDateTime finishedAt, OffsetDateTime createdAt,
                   OffsetDateTime updatedAt) {

    public static final String COLUMNS = """
            t.id, t.number, t.owner_id, t.operation_id, t.kind, t.recipient, t.amount, t.comment, t.status,
            t.retry_of, t.external_seq, t.reason_category, t.reason_code, t.reason_message, t.cancel_note,
            t.accepted_at, t.finished_at, t.created_at, t.updated_at""";

    public static Task map(ResultSet rs, int n) throws SQLException {
        return new Task(rs.getObject("id", UUID.class), rs.getLong("number"), rs.getLong("owner_id"),
                rs.getObject("operation_id", UUID.class), rs.getString("kind"), rs.getString("recipient"),
                rs.getBigDecimal("amount"), rs.getString("comment"), TaskStatus.valueOf(rs.getString("status")),
                rs.getObject("retry_of", UUID.class), rs.getLong("external_seq"),
                rs.getString("reason_category"), rs.getString("reason_code"), rs.getString("reason_message"),
                rs.getString("cancel_note"), rs.getObject("accepted_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
