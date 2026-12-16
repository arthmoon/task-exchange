package ru.exchange.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Демонстрационные пользователи и, по запросу, наполнение реестра для замеров производительности. */
@Component
public class DemoData implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DemoData.class);

    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final Environment env;

    public DemoData(JdbcClient jdbc, PasswordEncoder encoder, AppProperties props, Environment env) {
        this.jdbc = jdbc;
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
        user("initiator1", "Анна Иванова (инициатор)", "INITIATOR", hash);
        user("initiator2", "Борис Петров (инициатор)", "INITIATOR", hash);
        user("operator1", "Вера Соколова (оператор)", "OPERATOR", hash);
        user("manager1", "Глеб Орлов (руководитель)", "OBSERVER", hash);
        user("ops1", "Дина Котова (эксплуатация)", "OBSERVER", hash);
        int users = env.getProperty("SEED_USERS", Integer.class, 0);
        for (int i = 1; i <= users; i++) {
            user("load" + i, "Нагрузочный пользователь " + i, "INITIATOR", hash);
        }
        int seed = env.getProperty("SEED_TASKS", Integer.class, 0);
        if (seed > 0) {
            seedTasks(seed);
        }
    }

    private void user(String login, String name, String role, String hash) {
        jdbc.sql("""
                        insert into app_user (login, password_hash, display_name, role) values (?, ?, ?, ?)
                        on conflict (login) do nothing
                        """)
                .params(login, hash, name, role).update();
    }

    /** Доводит число заданий до заданного: завершённые задания с историей, распределённые по инициаторам. */
    private void seedTasks(int target) {
        long existing = jdbc.sql("select count(*) from task").query(Long.class).single();
        long need = target - existing;
        if (need <= 0) {
            return;
        }
        jdbc.sql("""
                        with src as (
                            select g, gen_random_uuid() as id,
                                   (select id from app_user where role = 'INITIATOR'
                                    order by id offset (g % (select count(*) from app_user where role = 'INITIATOR'))
                                    limit 1) as owner,
                                   now() - make_interval(mins => (g * 7) % 40000) as created
                            from generate_series(1, ?) g),
                        ins as (
                            insert into task (id, owner_id, request_key, operation_id, kind, recipient, amount, comment,
                                              status, external_seq, accepted_at, finished_at, created_at, updated_at,
                                              reason_category, reason_code, reason_message)
                            select id, owner, 'seed-' || id, gen_random_uuid(),
                                   (array['PAYMENT', 'REPORT', 'RECONCILIATION', 'TRANSFER'])[1 + g % 4],
                                   'Контрагент ' || (1 + g % 300), round((100 + (g * 37) % 90000)::numeric, 2),
                                   'Демонстрационное задание',
                                   case when g % 20 = 0 then 'NOT_EXECUTED' when g % 33 = 0 then 'REJECTED'
                                        when g % 41 = 0 then 'CANCELLED' else 'COMPLETED' end,
                                   case when g % 33 = 0 then 0 else 2 end,
                                   created + interval '2 seconds', created + interval '30 seconds', created,
                                   created + interval '30 seconds',
                                   case when g % 20 = 0 or g % 33 = 0 then 'CONTENT' end,
                                   case when g % 20 = 0 then 'INSUFFICIENT_FUNDS' when g % 33 = 0 then 'INVALID_RECIPIENT' end,
                                   case when g % 20 = 0 then 'Недостаточно средств'
                                        when g % 33 = 0 then 'Получатель не найден' end
                            from src returning id, created),
                        del as (
                            insert into delivery (task_id, kind, state, attempts) select id, 'SUBMIT', 'DONE', 0 from ins)
                        insert into task_event (task_id, at, actor, type, message, public)
                        select id, created, 'демо', 'CREATED', 'Задание создано (демонстрационные данные).', true from ins
                        """)
                .param((int) need).update();
        log.info("Добавлено демонстрационных заданий: {}", need);
    }
}
