package ru.exchange.app.exchange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.exchange.app.config.AppProperties;

/** Расписание фоновой работы обмена: проба канала, возврат отложенных проблем, проход доставки. */
@Component
public class ExchangeScheduler {
    private static final Logger log = LoggerFactory.getLogger(ExchangeScheduler.class);

    private final DeliveryWorker worker;
    private final ChannelRecovery recovery;
    private final ChannelService channel;
    private final AppProperties props;

    public ExchangeScheduler(DeliveryWorker worker, ChannelRecovery recovery, ChannelService channel,
                             AppProperties props) {
        this.worker = worker;
        this.recovery = recovery;
        this.channel = channel;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${exchange.delivery.poll-interval}")
    public void tick() {
        if (!props.delivery().enabled()) {
            return;
        }
        // шаги независимы: сбой одного не должен отменять остальные
        step("проба канала", recovery::probeIfDue);
        step("возврат отложенных проблем", channel::returnDeferredIfDue);
        step("проход доставки", worker::runOnce);
    }

    private static void step(String name, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.error("Ошибка шага «{}»", name, e);
        }
    }
}
