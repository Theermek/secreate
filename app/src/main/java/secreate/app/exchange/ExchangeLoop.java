package secreate.app.exchange;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import secreate.app.exchange.Calls.Claim;

/** Автоматика обмена. Тесты с управляемым временем её выключают и делают шаги сами. */
@Component
@EnableScheduling
@ConditionalOnBooleanProperty("secreate.exchange.automatic")
class ExchangeLoop {

    private static final Logger LOG = LoggerFactory.getLogger(ExchangeLoop.class);

    private final ExchangeWorker worker;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
    private final CallSlots slots;

    ExchangeLoop(ExchangeWorker worker, CallSlots slots) {
        this.worker = worker;
        this.slots = slots;
    }

    /** Только раздаёт работу. Место занимается до захвата: захваченное не должно ждать очереди. */
    @Scheduled(fixedDelay = 200)
    void dispatch() {
        while (slots.tryTake()) {
            var started = false;
            try {
                var claim = worker.claim().orElse(null);
                if (claim == null) {
                    return;
                }
                calls.execute(() -> execute(claim));
                started = true;
            } finally {
                if (!started) {
                    slots.release();
                }
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    void watch() {
        worker.watch();
    }

    private void execute(Claim claim) {
        try {
            worker.execute(claim);
        } catch (RuntimeException e) {
            // Захват истечёт, и задание обработается снова.
            LOG.error("Вызов по заданию {} не записан", claim.taskId(), e);
        } finally {
            slots.release();
        }
    }

    /** Дожидается начатых вызовов, пока БД ещё доступна. */
    @PreDestroy
    void finish() {
        calls.close();
    }
}
