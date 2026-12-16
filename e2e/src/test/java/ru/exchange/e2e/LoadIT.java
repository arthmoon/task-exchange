package ru.exchange.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Замер производительности: 20 одновременно работающих пользователей на реестре из 5000 заданий.
 * Профиль описан в docs/performance.md. Запускается переменной LOAD=true на стенде, поднятом
 * с SEED_TASKS=5000 и SEED_USERS=20.
 */
class LoadIT {
    private static final int INITIATORS = 16;
    private static final int OPERATORS = 3;
    private static final int OBSERVERS = 1;
    private static final Duration DURATION = Duration.ofSeconds(Long.parseLong(Stack.env("LOAD_SECONDS", "60")));
    /** Пауза между действиями одного пользователя: человек читает экран, интерфейс опрашивает сервер раз в 3 с. */
    private static final long THINK_MS = Long.parseLong(Stack.env("LOAD_THINK_MS", "1000"));

    private final Map<String, ConcurrentLinkedQueue<Long>> timings = new ConcurrentHashMap<>();
    private final AtomicInteger errors = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> errorSamples = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<UUID> created = new ConcurrentLinkedQueue<>();

    private JsonNode call(String name, String method, String path, String login, Object body, int... ok) {
        long start = System.nanoTime();
        Stack.Response r;
        try {
            r = Stack.app(method, path, login, body);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            errorSamples.add(name + ": " + e.getMessage());
            return null;
        }
        timings.computeIfAbsent(name, k -> new ConcurrentLinkedQueue<>()).add((System.nanoTime() - start) / 1_000_000);
        int[] expected = ok.length == 0 ? new int[] {200} : ok;
        if (Arrays.stream(expected).noneMatch(s -> s == r.status())) {
            errors.incrementAndGet();
            errorSamples.add(name + ": HTTP " + r.status());
            return null;
        }
        return r.body();
    }

    private void pause() throws InterruptedException {
        Thread.sleep(THINK_MS / 2 + ThreadLocalRandom.current().nextLong(THINK_MS));
    }

    /** Инициатор: в основном смотрит реестр и карточки, иногда создаёт задание, изредка открывает отчёт. */
    private void initiator(String login, long until) throws InterruptedException {
        var rnd = ThreadLocalRandom.current();
        while (System.currentTimeMillis() < until) {
            int dice = rnd.nextInt(100);
            if (dice < 55) {
                JsonNode page = call("Инициатор: реестр своих заданий", "GET", "/api/tasks?page=" + rnd.nextInt(5)
                        + "&size=20", login, null);
                if (page != null && page.path("items").size() > 0 && rnd.nextBoolean()) {
                    String id = page.path("items").get(rnd.nextInt(page.path("items").size())).path("id").asString();
                    call("Инициатор: карточка задания", "GET", "/api/tasks/" + id, login, null);
                    call("Инициатор: история задания", "GET", "/api/tasks/" + id + "/events", login, null);
                }
            } else if (dice < 70) {
                call("Инициатор: фильтр и поиск", "GET", "/api/tasks?status=COMPLETED&q=" + (1 + rnd.nextInt(300)),
                        login, null);
            } else if (dice < 85) {
                JsonNode t = call("Инициатор: создание задания", "POST", "/api/tasks", login,
                        Map.of("requestKey", UUID.randomUUID().toString(), "kind", "PAYMENT", "recipient",
                                "Нагрузка " + rnd.nextInt(1000), "amount", 10 + rnd.nextInt(5000), "comment", ""), 201);
                if (t != null) {
                    created.add(UUID.fromString(t.path("id").asString()));
                }
            } else if (dice < 95) {
                call("Инициатор: только где нужно действие", "GET", "/api/tasks?attention=true", login, null);
            } else {
                call("Инициатор: отчёт", "GET", "/api/report", login, null);
            }
            pause();
        }
    }

    /** Оператор и наблюдатель: то, что интерфейс опрашивает постоянно, плюс реестр и карточки всех заданий. */
    private void staff(String login, boolean operator, long until) throws InterruptedException {
        var rnd = ThreadLocalRandom.current();
        while (System.currentTimeMillis() < until) {
            call("Оператор: состояние канала", "GET", "/api/ops/channel", login, null);
            int dice = rnd.nextInt(100);
            if (dice < 30) {
                call("Оператор: проблемы заданий", "GET", "/api/ops/problems?state=CURRENT", login, null);
            } else if (dice < 60) {
                JsonNode page = call("Оператор: все задания", "GET", "/api/tasks?page=" + rnd.nextInt(250)
                        + "&size=20", login, null);
                if (page != null && page.path("items").size() > 0) {
                    String id = page.path("items").get(rnd.nextInt(page.path("items").size())).path("id").asString();
                    call("Оператор: карточка и журнал обмена", "GET", "/api/tasks/" + id + "/exchange", login, null);
                    if (operator && rnd.nextInt(4) == 0) {
                        call("Оператор: сверка задания", "POST", "/api/ops/tasks/" + id + "/reconcile", login, null);
                    }
                }
            } else if (dice < 75) {
                call("Оператор: поиск по получателю", "GET", "/api/tasks?q=%D0%9A%D0%BE%D0%BD%D1%82%D1%80%D0%B0%D0%B3"
                        + "%D0%B5%D0%BD%D1%82%20" + (1 + rnd.nextInt(300)), login, null);
            } else if (dice < 90) {
                call("Оператор: сводка", "GET", "/api/summary", login, null);
            } else {
                call("Оператор: отчёт по всем", "GET", "/api/report", login, null);
            }
            pause();
        }
    }

    private static long percentile(long[] sorted, double p) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)];
    }

    @Test
    void twentyConcurrentUsersOnFiveThousandTasks() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("LOAD")), "замер включается переменной LOAD=true");
        assertThat(Stack.reachable()).as("приложение и эмулятор должны быть запущены").isTrue();
        long total = Stack.app("GET", "/api/tasks?size=1", "operator1", null).body().path("total").asLong();
        assertThat(total).as("реестр должен быть наполнен: запустите стенд с SEED_TASKS=5000").isGreaterThanOrEqualTo(5000);
        Stack.scenario("normal");

        List<String> initiators = new ArrayList<>();
        for (int i = 1; i <= INITIATORS; i++) {
            initiators.add("load" + i);
        }
        // вход выполняется заранее: он не входит в замер повседневной работы
        initiators.forEach(Stack::token);
        List<String> staffUsers = List.of("operator1", "operator1", "operator1", "manager1");
        staffUsers.forEach(Stack::token);

        long started = System.currentTimeMillis();
        long until = started + DURATION.toMillis();
        try (var pool = Executors.newFixedThreadPool(INITIATORS + OPERATORS + OBSERVERS)) {
            for (String login : initiators) {
                pool.submit(() -> {
                    initiator(login, until);
                    return null;
                });
            }
            for (int i = 0; i < staffUsers.size(); i++) {
                String login = staffUsers.get(i);
                boolean operator = i < OPERATORS;
                pool.submit(() -> {
                    staff(login, operator, until);
                    return null;
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(DURATION.toSeconds() + 60, TimeUnit.SECONDS)).isTrue();
        }
        double seconds = (System.currentTimeMillis() - started) / 1000.0;

        // все созданные под нагрузкой задания должны дойти до результата, каждое — ровно одним исполнением
        Awaitility.await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofSeconds(1)).until(() ->
                Stack.emulator("GET", "/admin/stats", null).body().path("state_RECEIVED").asLong(0) == 0
                        && Stack.app("GET", "/api/summary", "operator1", null).body().path("byStatus")
                        .path("SENDING").asLong() == 0);
        JsonNode stats = Stack.emulator("GET", "/admin/stats", null).body();
        long notCompleted = created.stream().filter(id -> !"COMPLETED".equals(Stack.status(id))).count();

        StringBuilder report = new StringBuilder();
        report.append(String.format(Locale.ROOT, "Пользователей: %d (инициаторов %d, операторов %d, наблюдателей %d), "
                        + "длительность %.0f с, пауза между действиями %d–%d мс, заданий в реестре на старте: %d%n%n",
                INITIATORS + OPERATORS + OBSERVERS, INITIATORS, OPERATORS, OBSERVERS, seconds, THINK_MS / 2,
                THINK_MS / 2 + THINK_MS, total));
        report.append("| Действие | Запросов | Медиана, мс | 95 %, мс | 99 %, мс | Максимум, мс |\n|---|---:|---:|---:|---:|---:|\n");
        long all = 0;
        long worstP95 = 0;
        List<long[]> everything = new ArrayList<>();
        for (String name : timings.keySet().stream().sorted().toList()) {
            long[] sorted = timings.get(name).stream().mapToLong(Long::longValue).sorted().toArray();
            everything.add(sorted);
            all += sorted.length;
            worstP95 = Math.max(worstP95, percentile(sorted, 0.95));
            report.append(String.format(Locale.ROOT, "| %s | %d | %d | %d | %d | %d |%n", name, sorted.length,
                    percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99),
                    sorted[sorted.length - 1]));
        }
        long[] merged = everything.stream().flatMapToLong(Arrays::stream).sorted().toArray();
        report.append(String.format(Locale.ROOT, "| **Все запросы** | %d | %d | %d | %d | %d |%n%n", all,
                percentile(merged, 0.50), percentile(merged, 0.95), percentile(merged, 0.99),
                merged[merged.length - 1]));
        report.append(String.format(Locale.ROOT, "Запросов в секунду: %.1f. Ошибок: %d. Создано заданий: %d, из них не "
                        + "дошло до «Выполнено»: %d. Операций, исполненных более одного раза (по данным эмулятора): %d.%n",
                all / seconds, errors.get(), created.size(), notCompleted,
                stats.path("executedMoreThanOnce").asLong()));
        // вывод в UTF-8 независимо от настроек окружения, в котором запущен замер
        new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                java.nio.charset.StandardCharsets.UTF_8).println("\n===== Результат замера =====\n" + report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "load-report.md"), report.toString());

        assertThat(errors.get()).as("ошибки под нагрузкой: " + errorSamples.stream().limit(5).toList()).isZero();
        assertThat(notCompleted).as("задания, созданные под нагрузкой, должны быть выполнены").isZero();
        assertThat(stats.path("executedMoreThanOnce").asLong()).isZero();
        // критерий: 95 % запросов любого вида укладываются в полсекунды — работа ощущается мгновенной
        assertThat(worstP95).as("95-й процентиль самого медленного вида запросов, мс").isLessThan(500);
    }
}
