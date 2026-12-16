package ru.exchange.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import ru.exchange.app.auth.Role;
import ru.exchange.app.auth.UserRepository;
import ru.exchange.app.task.TaskRepository;

/** Демонстрационные пользователи и, по запросу, наполнение реестра для замеров производительности. */
@Component
public class DemoData implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DemoData.class);

    private final UserRepository users;
    private final TaskRepository tasks;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final Environment env;

    public DemoData(UserRepository users, TaskRepository tasks, PasswordEncoder encoder, AppProperties props,
                    Environment env) {
        this.users = users;
        this.tasks = tasks;
        this.encoder = encoder;
        this.props = props;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!props.demo().users()) {
            return;
        }
        String hash = encoder.encode("demo");
        users.insertIfAbsent("initiator1", "Анна Иванова (инициатор)", Role.INITIATOR, hash);
        users.insertIfAbsent("initiator2", "Борис Петров (инициатор)", Role.INITIATOR, hash);
        users.insertIfAbsent("operator1", "Вера Соколова (оператор)", Role.OPERATOR, hash);
        users.insertIfAbsent("manager1", "Глеб Орлов (руководитель)", Role.OBSERVER, hash);
        users.insertIfAbsent("ops1", "Дина Котова (эксплуатация)", Role.OBSERVER, hash);
        // дополнительные инициаторы и наполнение реестра — для воспроизводимых замеров производительности
        int extraUsers = env.getProperty("SEED_USERS", Integer.class, 0);
        for (int i = 1; i <= extraUsers; i++) {
            users.insertIfAbsent("load" + i, "Нагрузочный пользователь " + i, Role.INITIATOR, hash);
        }
        long need = env.getProperty("SEED_TASKS", Integer.class, 0) - tasks.count();
        if (need > 0) {
            tasks.seedFinished((int) need);
            log.info("Добавлено демонстрационных заданий: {}", need);
        }
    }
}
