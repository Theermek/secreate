package secreate.app.report;

import java.util.ArrayList;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiException;
import secreate.app.api.ApiProblem.FieldError;
import secreate.app.api.Inputs;
import secreate.app.api.PageQuery;
import secreate.app.identity.CurrentUser;
import secreate.app.report.Report.Result;

@RestController
class ReportController {

    private final Reports reports;

    ReportController(Reports reports) {
        this.reports = reports;
    }

    /** Обязательные параметры тоже приходят строками, чтобы назвать сразу все ошибки. */
    @GetMapping("/api/report")
    Report get(
            @AuthenticationPrincipal CurrentUser user,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        var errors = new ArrayList<FieldError>();
        var first = Inputs.date("from", from, errors);
        var last = Inputs.date("to", to, errors);
        if (first != null && last != null && last.isBefore(first)) {
            errors.add(new FieldError("to", "Конец периода не может быть раньше начала"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return reports.get(
                user,
                first,
                last,
                Inputs.choice("result", result, Result.class),
                PageQuery.of(page, size));
    }
}
