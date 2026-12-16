package ru.exchange.app.task;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** История задания: значимые изменения, действия людей и системы. */
@Component
public class History {
    public static final String SYSTEM = "система";
    public static final String EXTERNAL = "внешняя система";

    private final TaskEventRepository events;

    public History(TaskEventRepository events) {
        this.events = events;
    }

    /** Запись, видимая инициатору. */
    public void add(UUID taskId, String actor, String type, String message) {
        events.insert(taskId, actor, type, message, true);
    }

    /** Техническая запись: видна оператору и наблюдателю. */
    public void technical(UUID taskId, String actor, String type, String message) {
        events.insert(taskId, actor, type, message, false);
    }

    /** Запись в историю каждого задания, ожидающего отправки (сбой канала и его восстановление). */
    public void addForWaitingTasks(String type, String message) {
        events.insertForWaitingTasks(SYSTEM, type, message);
    }
}
