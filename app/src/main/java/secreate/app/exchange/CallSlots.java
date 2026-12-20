package secreate.app.exchange;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Предел одновременных вызовов внешней системы, общий для автоматики и сверки. */
@Component
class CallSlots {

    private final Semaphore free;

    CallSlots(ExchangeSettings settings) {
        this.free = new Semaphore(settings.maxConcurrentCalls(), true);
    }

    boolean tryTake() {
        return free.tryAcquire();
    }

    void release() {
        free.release();
    }

    /** Ждёт свободного места и делает один вызов. */
    <T> T call(Supplier<T> action) {
        free.acquireUninterruptibly();
        try {
            return action.get();
        } finally {
            free.release();
        }
    }
}
