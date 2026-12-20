package secreate.app.exchange;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.PageQuery;
import secreate.app.identity.CurrentUser;

@RestController
@RequestMapping("/api/operator/reconciliations")
class ReconciliationController {

    private final Reconciler reconciler;
    private final Reconciliations reconciliations;

    ReconciliationController(Reconciler reconciler, Reconciliations reconciliations) {
        this.reconciler = reconciler;
        this.reconciliations = reconciliations;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Reconciliations.Run start(@AuthenticationPrincipal CurrentUser user) {
        return reconciler.start(user.login());
    }

    @GetMapping
    List<Reconciliations.Run> latest() {
        return reconciliations.latest();
    }

    @GetMapping("/{reconciliationId}")
    Reconciliations.Details get(
            @PathVariable long reconciliationId,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        return reconciliations.get(reconciliationId, PageQuery.of(page, size));
    }
}
