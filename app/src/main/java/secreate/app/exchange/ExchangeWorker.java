package secreate.app.exchange;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import secreate.app.exchange.Calls.Claim;
import tools.jackson.databind.json.JsonMapper;

/** Один шаг обмена: захватить задание, вызвать внешнюю систему, записать исход. */
@Component
class ExchangeWorker {

    private static final Logger LOG = LoggerFactory.getLogger(ExchangeWorker.class);

    private final Calls calls;
    private final Alerts alerts;
    private final ExternalSystem external;
    private final JsonMapper json;
    private final AtomicBoolean checkFirst = new AtomicBoolean();

    ExchangeWorker(Calls calls, Alerts alerts, ExternalSystem external, JsonMapper json) {
        this.calls = calls;
        this.alerts = alerts;
        this.external = external;
        this.json = json;
    }

    /** Отправки и запросы чередуются: при долгом сбое одни не должны вытеснить другие. */
    Optional<Claim> claim() {
        var check = checkFirst.getAndSet(!checkFirst.get());
        return check
                ? calls.claimCheck().or(calls::claimSubmission)
                : calls.claimSubmission().or(calls::claimCheck);
    }

    void execute(Claim claim) {
        var operation = claim.operationId();
        if (claim.attemptId() == null) {
            var answer = external.ask(operation);
            calls.finishCheck(claim, ExternalAnswer.checked(answer, operation, json));
        } else {
            var answer = external.submit(operation, claim.attemptId(), claim.content());
            calls.finishSubmission(claim, ExternalAnswer.submitted(answer, operation, json));
        }
    }

    /** Прерванные попытки и сигналы по времени. */
    void watch() {
        forEach(calls.interrupted(), calls::closeInterrupted);
        forEach(alerts.due(), alerts::raise);
    }

    /** Сбой на одном задании не должен остановить остальные. */
    private static void forEach(List<UUID> tasks, Consumer<UUID> action) {
        for (var task : tasks) {
            try {
                action.accept(task);
            } catch (RuntimeException e) {
                LOG.error("Не удалось обработать обмен задания {}", task, e);
            }
        }
    }
}
