package ru.exchange.emulator;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Настройки сбоев хранятся в базе эмулятора и переживают перезапуск. */
@Repository
public class FaultRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public FaultRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Faults get() {
        return json.readValue(jdbc.sql("select faults from settings where id = 1").query(String.class).single(),
                Faults.class);
    }

    public void put(Faults f) {
        jdbc.sql("update settings set faults = ? where id = 1").param(json.writeValueAsString(f)).update();
    }

    /** Снимает признак «следующее сообщение повреждено»; возвращает true, если он был установлен. */
    @Transactional
    public boolean takeGarbageMessage() {
        Faults f = json.readValue(
                jdbc.sql("select faults from settings where id = 1 for update").query(String.class).single(),
                Faults.class);
        if (!f.garbageMessage) {
            return false;
        }
        f.garbageMessage = false;
        put(f);
        return true;
    }

    /**
     * Сбои запроса для очередного обращения. Если задан счётчик, он уменьшается,
     * и после последнего обращения сбои запроса выключаются сами.
     */
    @Transactional
    public Faults takeForRequest() {
        Faults f = json.readValue(
                jdbc.sql("select faults from settings where id = 1 for update").query(String.class).single(),
                Faults.class);
        if (f.anyRequestFault() && f.remaining > 0) {
            Faults next = json.readValue(json.writeValueAsString(f), Faults.class);
            next.remaining--;
            if (next.remaining == 0) {
                next.unavailable = next.accessDenied = next.contractBroken = next.loseResponse = false;
                next.hangSeconds = 0;
                next.garbageResponse = next.rejectContent = next.rejectTechnical = false;
            }
            put(next);
        }
        return f;
    }
}
