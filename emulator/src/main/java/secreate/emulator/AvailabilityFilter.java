package secreate.emulator;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.web.filter.OncePerRequestFilter;

/** Недоступность внешней системы: только входящие вызовы, работа по принятому продолжается. */
class AvailabilityFilter extends OncePerRequestFilter {

    /** Дольше любого разумного тайм-аута вызывающего. */
    private static final Duration LONGEST_HANG = Duration.ofSeconds(60);

    private final Modes modes;
    private final CountDownLatch closing = new CountDownLatch(1);

    AvailabilityFilter(Modes modes) {
        this.modes = modes;
    }

    /** Зависшие запросы не должны задерживать остановку. */
    @EventListener(ContextClosedEvent.class)
    void release() {
        closing.countDown();
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        switch (modes.read().availability()) {
            case AVAILABLE -> chain.doFilter(request, response);
            case UNAVAILABLE -> response.setStatus(503);
            case HANGING -> {
                hang();
                Connections.drop(request);
            }
        }
    }

    private void hang() {
        var end = System.nanoTime() + LONGEST_HANG.toNanos();
        try {
            while (System.nanoTime() < end
                    && modes.read().availability() == Modes.Availability.HANGING) {
                if (closing.await(100, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
