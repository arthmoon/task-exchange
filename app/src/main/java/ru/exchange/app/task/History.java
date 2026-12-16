package ru.exchange.app.task;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** История задания: значимые изменения, действия людей и системы. */
@Component
public class History {
    public static final String SYSTEM = "система";
    public static final String EXTERNAL = "внешняя система";

    private final JdbcClient jdbc;

    public History(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Запись, видимая инициатору. */
    public void add(UUID taskId, String actor, String type, String message) {
        insert(taskId, actor, type, message, true);
    }

    /** Техническая запись: видна оператору и наблюдателю. */
    public void technical(UUID taskId, String actor, String type, String message) {
        insert(taskId, actor, type, message, false);
    }

    private void insert(UUID taskId, String actor, String type, String message, boolean pub) {
        jdbc.sql("insert into task_event (task_id, actor, type, message, public) values (?, ?, ?, ?, ?)")
                .params(taskId, actor, type, message, pub)
                .update();
    }
}
