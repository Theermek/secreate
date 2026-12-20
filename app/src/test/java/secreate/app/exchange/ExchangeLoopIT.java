package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import secreate.app.ApiTest;
import secreate.app.exchange.ExternalStub.Answer;

/** Включённая автоматика с настоящими часами. */
@TestPropertySource(
        properties = {
            "secreate.exchange.automatic=true",
            "secreate.exchange.max-concurrent-calls=3",
            "secreate.exchange.first-status-check-delay=100ms"
        })
class ExchangeLoopIT extends ApiTest {

    private static final ExternalStub EXTERNAL = new ExternalStub();

    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger most = new AtomicInteger();
    private final CountDownLatch three = new CountDownLatch(3);

    @DynamicPropertySource
    static void useStub(DynamicPropertyRegistry registry) {
        registry.add("secreate.exchange.url", EXTERNAL::url);
    }

    @Test
    void tasksReachResultWithLimitedConcurrency() throws Exception {
        EXTERNAL.usually((exchange, operationId) -> {
            most.accumulateAndGet(active.incrementAndGet(), Math::max);
            holdUntilThreeCalls();
            active.decrementAndGet();
            var submission = exchange.getRequestMethod().equals("PUT");
            (submission ? Answer.state(1, "ACCEPTED") : Answer.state(3, "SUCCEEDED"))
                    .send(exchange, operationId);
        });
        var author = initiator();
        var tasks = new ArrayList<UUID>();
        for (var i = 0; i < 12; i++) {
            tasks.add(create(author, "Автоматика"));
        }

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!tasks.stream().allMatch(task -> card(author, task).text("state").equals("DONE"))) {
            assertThat(System.nanoTime()).as("Не дождались за 30 секунд").isLessThan(deadline);
            Thread.sleep(50);
        }

        assertThat(most.get()).isEqualTo(3);
    }

    /** Первые три вызова идут одновременно, остальные задерживаются, чтобы пересечься. */
    private void holdUntilThreeCalls() {
        three.countDown();
        try {
            assertThat(three.await(10, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
