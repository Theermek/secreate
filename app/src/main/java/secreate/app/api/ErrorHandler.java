package secreate.app.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Любая ошибка API уходит как problem+json с кодом, подробности сбоя — только в журнал. */
@RestControllerAdvice
class ErrorHandler extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler
    ResponseEntity<Object> refused(ApiException refusal) {
        return respond(refusal.problem(), new HttpHeaders());
    }

    /** Неверный номер в адресе неотличим от несуществующего, неверный параметр — ошибка запроса. */
    @ExceptionHandler
    ResponseEntity<Object> wrongType(MethodArgumentTypeMismatchException wrong) {
        var problem =
                wrong.getParameter().hasParameterAnnotation(PathVariable.class)
                        ? ApiProblem.of(ErrorCode.NOT_FOUND, "Не найдено")
                        : ApiException.invalid(wrong.getName(), "Недопустимое значение").problem();
        return respond(problem, new HttpHeaders());
    }

    @ExceptionHandler
    ResponseEntity<Object> missingHeader(MissingRequestHeaderException missing) {
        return respond(
                ApiException.invalid(missing.getHeaderName(), "Обязательный заголовок").problem(),
                new HttpHeaders());
    }

    @ExceptionHandler
    ResponseEntity<Object> unexpected(Exception failure) {
        LOG.error("Необработанная ошибка запроса", failure);
        return respond(
                ApiProblem.of(
                        ErrorCode.INTERNAL, "Внутренняя ошибка, попробуйте повторить действие"),
                new HttpHeaders());
    }

    /** Сюда приходят ошибки самого Spring MVC: испорченный JSON, неверный метод или адрес. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception failure,
            Object body,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        if (status.is5xxServerError()) {
            return unexpected(failure);
        }
        var code = status.value() == 404 ? ErrorCode.NOT_FOUND : ErrorCode.VALIDATION;
        var detail = code == ErrorCode.NOT_FOUND ? "Не найдено" : "Запрос не разобрать";
        return respond(new ApiProblem(status.value(), code, detail, null, null), headers);
    }

    private static ResponseEntity<Object> respond(ApiProblem problem, HttpHeaders headers) {
        return ResponseEntity.status(problem.status())
                .headers(headers)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
