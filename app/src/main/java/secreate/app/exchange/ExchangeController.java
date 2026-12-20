package secreate.app.exchange;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.Inputs;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskSearch;
import secreate.app.exchange.OperatorActions.Decision;
import secreate.app.identity.CurrentUser;

/** Экраны оператора. Действие отвечает карточкой, прочитанной уже после него. */
@RestController
@RequestMapping("/api/operator")
class ExchangeController {

    private final ExchangeCards cards;
    private final ExchangeList exchanges;
    private final ProblemQueue problems;
    private final UnprocessedMessages unprocessed;
    private final OperatorActions actions;

    ExchangeController(
            ExchangeCards cards,
            ExchangeList exchanges,
            ProblemQueue problems,
            UnprocessedMessages unprocessed,
            OperatorActions actions) {
        this.cards = cards;
        this.exchanges = exchanges;
        this.problems = problems;
        this.unprocessed = unprocessed;
        this.actions = actions;
    }

    record SendNow(Long revision) {}

    record Choice(Long revision, Long messageId, String reason) {}

    record Reason(String reason) {}

    @GetMapping("/problems/groups")
    List<ProblemQueue.Group> problemGroups() {
        return problems.groups();
    }

    @GetMapping("/problems")
    PageResult<ProblemQueue.Item> problems(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String cause,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        return problems.list(
                Inputs.choice("kind", kind, ProblemKind.class),
                Inputs.choice("cause", cause, Cause.class),
                TaskSearch.of(q),
                PageQuery.of(page, size));
    }

    @PostMapping("/problems/{problemId}/dismiss")
    ExchangeDetails dismiss(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable long problemId,
            @RequestBody Decision decision) {
        return cards.get(actions.dismiss(problemId, decision.checked(), user.login()));
    }

    @PostMapping("/problems/{problemId}/resolve")
    ExchangeDetails resolve(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable long problemId,
            @RequestBody Choice choice) {
        var decision = new Decision(choice.revision(), choice.reason()).checked();
        return cards.get(
                actions.chooseResult(problemId, choice.messageId(), decision, user.login()));
    }

    @PostMapping("/problems/{problemId}/declare-lost")
    ExchangeDetails declareLost(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable long problemId,
            @RequestBody Decision decision) {
        return cards.get(actions.declareLost(problemId, decision.checked(), user.login()));
    }

    @GetMapping("/exchanges")
    PageResult<ExchangeList.Summary> exchanges(
            @RequestParam(required = false) String delivery,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        return exchanges.list(
                Inputs.choice("delivery", delivery, Delivery.class),
                Inputs.choice("result", result, ExchangeList.ResultFilter.class),
                TaskSearch.of(q),
                PageQuery.of(page, size));
    }

    @GetMapping("/exchanges/{taskId}")
    ExchangeDetails exchange(@PathVariable UUID taskId) {
        return cards.get(taskId);
    }

    @PostMapping("/exchanges/{taskId}/send-now")
    ExchangeDetails sendNow(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable UUID taskId,
            @RequestBody SendNow body) {
        actions.sendNow(taskId, body.revision(), user.login());
        return cards.get(taskId);
    }

    @PostMapping("/exchanges/{taskId}/check-status")
    ExchangeDetails checkStatus(
            @AuthenticationPrincipal CurrentUser user, @PathVariable UUID taskId) {
        actions.checkStatus(taskId, user.login());
        return cards.get(taskId);
    }

    @GetMapping("/unprocessed-messages")
    PageResult<UnprocessedMessages.Message> unprocessed(
            @RequestParam(required = false) String closed,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        return unprocessed.list(Inputs.flag("closed", closed), PageQuery.of(page, size));
    }

    @PostMapping("/unprocessed-messages/{messageId}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void closeUnprocessed(
            @AuthenticationPrincipal CurrentUser user,
            @PathVariable long messageId,
            @RequestBody Reason body) {
        unprocessed.close(messageId, user.login(), Decision.requireReason(body.reason()));
    }
}
