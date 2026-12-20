package secreate.emulator;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Контракт внешней системы: docs/spec/external.openapi.yaml, операции с меткой operations. */
@RestController
@RequestMapping("/api/v1/operations")
class OperationsController {

    private final Operations operations;
    private final JsonMapper json;

    OperationsController(Operations operations, JsonMapper json) {
        this.operations = operations;
        this.json = json;
    }

    @PutMapping(path = "/{operationId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> submit(
            @PathVariable String operationId,
            @RequestHeader("Attempt-Id") String attemptId,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest request) {
        var submission =
                operations.submit(
                        Parameters.uuid("operationId", operationId),
                        Parameters.uuid("Attempt-Id", attemptId),
                        OperationContent.parse(json, body == null ? new byte[0] : body));
        var response = ResponseEntity.status(submission.accepted() ? 202 : 200);
        return switch (submission.answer()) {
            case NORMAL -> response.body(submission.state());
            case GARBLED ->
                    response.contentType(MediaType.APPLICATION_JSON)
                            .body("{\"operationId\":".getBytes(StandardCharsets.UTF_8));
            case LOST -> {
                Connections.drop(request);
                yield null;
            }
        };
    }

    @GetMapping("/{operationId}")
    OperationState get(@PathVariable String operationId) {
        UUID id = Parameters.uuid("operationId", operationId);
        return operations
                .find(id)
                .orElseThrow(() ->
                        new ProblemException(404, "OPERATION_NOT_FOUND", "Операция неизвестна"));
    }

    @GetMapping
    Operations.Page list(
            @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "500") int limit) {
        if (after < 0) {
            throw ProblemException.malformed("Параметр after не может быть отрицательным");
        }
        return operations.list(after, Parameters.limit(limit));
    }
}
