package ru.exchange.app.task;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Доступ к истории заданий. */
@Repository
public class TaskEventRepository {
    public record Event(OffsetDateTime at, String actor, String type, String message, boolean technical) {
    }

    private final JdbcClient jdbc;

    public TaskEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID taskId, String actor, String type, String message, boolean visibleToInitiator) {
        jdbc.sql("insert into task_event (task_id, actor, type, message, public) values (?, ?, ?, ?, ?)")
                .params(taskId, actor, type, message, visibleToInitiator).update();
    }

    /** Одна запись в историю каждого задания, ожидающего отправки. */
    public void insertForWaitingTasks(String actor, String type, String message, boolean visibleToInitiator) {
        jdbc.sql("""
                        insert into task_event (task_id, actor, type, message, public)
                        select task_id, ?, ?, ?, ? from delivery where state = 'PENDING'
                        """)
                .params(actor, type, message, visibleToInitiator).update();
    }

    public List<Event> list(UUID taskId, boolean publicOnly) {
        return jdbc.sql("select at, actor, type, message, public from task_event where task_id = ? "
                        + (publicOnly ? "and public " : "") + "order by id")
                .param(taskId)
                .query((rs, n) -> new Event(rs.getObject("at", OffsetDateTime.class), rs.getString("actor"),
                        rs.getString("type"), rs.getString("message"), !rs.getBoolean("public")))
                .list();
    }
}
