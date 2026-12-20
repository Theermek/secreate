package secreate.app.exchange;

import jakarta.annotation.PreDestroy;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import secreate.app.api.ApiException;
import secreate.app.api.ErrorCode;
import secreate.app.exchange.Reconciliations.Run;
import secreate.app.time.AppTime;
import tools.jackson.databind.json.JsonMapper;

/** Сверка всех операций двух систем. Идёт в фоне, по одному вызову за раз. */
@Component
class Reconciler implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(Reconciler.class);

    private final Reconciliations reconciliations;
    private final Comparison comparison;
    private final ExternalSystem external;
    private final CallSlots slots;
    private final JsonMapper json;
    private final AppTime time;
    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();
    private boolean running;
    private volatile boolean stopping;

    Reconciler(
            Reconciliations reconciliations,
            Comparison comparison,
            ExternalSystem external,
            CallSlots slots,
            JsonMapper json,
            AppTime time) {
        this.reconciliations = reconciliations;
        this.comparison = comparison;
        this.external = external;
        this.slots = slots;
        this.json = json;
        this.time = time;
    }

    /** Сверка не может продолжиться, её причина названа для оператора. */
    private static final class FailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        FailedException(String message) {
            super(message);
        }
    }

    /** До первого запроса пользователя: сверку прошлого запуска уже никто не закончит. */
    @Override
    public void afterSingletonsInstantiated() {
        reconciliations.closeAbandoned();
    }

    synchronized Run start(String operator) {
        if (running) {
            throw alreadyRunning();
        }
        // Приложение одно: чужой идущей сверки быть не может, а своя могла не записать конец.
        reconciliations.closeAbandoned();
        var run = reconciliations.start(operator).orElseThrow(Reconciler::alreadyRunning);
        background.execute(() -> execute(run));
        running = true;
        return run;
    }

    private static ApiException alreadyRunning() {
        return ApiException.of(
                ErrorCode.RECONCILIATION_RUNNING, "Сверка уже идёт, дождитесь её окончания");
    }

    private void execute(Run run) {
        var error = "Внутренняя ошибка приложения";
        try {
            compareAll(run);
            error = null;
        } catch (FailedException e) {
            error = e.getMessage();
        } catch (RuntimeException e) {
            LOG.error("Сверка {} прервана", run.id(), e);
        } finally {
            // Даже после нехватки памяти: иначе новую сверку не начать до перезапуска.
            finish(run, error);
        }
    }

    /** Вместе: увидев конец сверки, оператор сразу может начать новую. */
    private synchronized void finish(Run run, String error) {
        try {
            if (error == null) {
                reconciliations.complete(run.id());
            } else {
                reconciliations.fail(run.id(), error);
            }
        } catch (RuntimeException e) {
            // Строку закроет следующая сверка или запуск приложения.
            LOG.error("Конец сверки {} не записан", run.id(), e);
        } finally {
            running = false;
        }
    }

    private void compareAll(Run run) {
        var listed = new HashSet<UUID>();
        Long after = 0L;
        while (after != null) {
            var from = after;
            var askedAt = time.now();
            var answer = slots.call(() -> external.list(from));
            var page = ExternalAnswer.listed(answer, from, json);
            if (page.page() == null) {
                throw new FailedException("Список операций не получен: " + page.error());
            }
            for (var state : page.page().items()) {
                requireWorking();
                if (listed.add(state.operationId())) {
                    comparison.found(run, state, askedAt);
                }
            }
            after = page.page().next();
            requireWorking();
        }
        for (var accepted : comparison.accepted(run)) {
            if (!listed.contains(accepted.operationId())) {
                requireWorking();
                askAbout(run, accepted.taskId());
            }
        }
    }

    /** За время чтения списка операцию могли принять, поэтому её отсутствие проверяется. */
    private void askAbout(Run run, UUID task) {
        var before = comparison.look(task);
        var operation = before.operationId();
        var askedAt = time.now();
        var answer = slots.call(() -> external.ask(operation));
        var checked = ExternalAnswer.checked(answer, operation, json);
        switch (checked.knowledge()) {
            case FOUND -> comparison.found(run, checked.state(), askedAt);
            case NOT_FOUND -> comparison.missing(run, before, askedAt);
            default ->
                    throw new FailedException(
                            "Не удалось проверить операцию " + operation + ": " + checked.error());
        }
    }

    private void requireWorking() {
        if (stopping) {
            throw new FailedException("Приложение остановлено");
        }
    }

    /** Дожидается текущего шага, пока БД ещё доступна. */
    @PreDestroy
    void stop() {
        stopping = true;
        background.close();
    }
}
