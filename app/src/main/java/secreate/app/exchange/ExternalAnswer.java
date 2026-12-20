package secreate.app.exchange;

import java.time.Duration;
import java.util.UUID;
import secreate.app.api.Texts;
import secreate.app.exchange.ExternalState.UnreadableException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Чем закончился один вызов внешней системы. Смысл ответов — в docs/spec/states.md. */
sealed interface ExternalAnswer {

    /**
     * @param retryAfter null, если заголовка нет
     */
    record Response(int status, byte[] body, Duration retryAfter) implements ExternalAnswer {}

    /**
     * @param connected соединение было, поэтому запрос мог дойти
     */
    record NoResponse(boolean connected, Cause cause, String error) implements ExternalAnswer {}

    enum Outcome {
        CONFIRMED("приём подтверждён"),
        REJECTED("содержание отвергнуто"),
        NOT_DELIVERED("не доставлено"),
        UNKNOWN("исход неизвестен"),
        UNREADABLE("ответ не разобрать"),
        STOPPED("отправка остановлена");

        private final String title;

        Outcome(String title) {
            this.title = title;
        }

        String title() {
            return title;
        }

        /** Операция могла дойти, хотя подтверждения нет. */
        boolean isUncertain() {
            return this == UNKNOWN || this == UNREADABLE;
        }
    }

    /**
     * Исход отправки.
     *
     * @param state только у CONFIRMED
     * @param rejection причина отказа для инициатора, только у REJECTED
     */
    record Submitted(
            Outcome outcome,
            Cause cause,
            Integer httpStatus,
            String error,
            ExternalState state,
            String rejection,
            Duration retryAfter) {}

    enum Knowledge {
        NEVER_ASKED,
        FOUND,
        NOT_FOUND,
        ERROR
    }

    /**
     * Исход запроса статуса.
     *
     * @param state только у FOUND
     */
    record Checked(
            Knowledge knowledge,
            Cause cause,
            String error,
            ExternalState state,
            Duration retryAfter) {}

    static Submitted submitted(ExternalAnswer answer, UUID operationId, JsonMapper json) {
        return switch (answer) {
            case NoResponse none ->
                    new Submitted(
                            none.connected() ? Outcome.UNKNOWN : Outcome.NOT_DELIVERED,
                            none.cause(),
                            null,
                            none.error(),
                            null,
                            null,
                            null);
            case Response response -> submitted(response, operationId, json);
        };
    }

    private static Submitted submitted(Response response, UUID operationId, JsonMapper json) {
        var status = response.status();
        if (status == 200 || status == 202) {
            try {
                var state = state(response, operationId, json);
                return new Submitted(
                        Outcome.CONFIRMED, Cause.NONE, status, null, state, null, null);
            } catch (UnreadableException e) {
                return failed(response, Outcome.UNREADABLE, e.getMessage());
            }
        }
        var error = describe(response, json);
        if (status == 422) {
            var detail = problemText(response, json, "detail");
            var reason = detail == null ? "внешняя система не назвала причину" : detail;
            return new Submitted(Outcome.REJECTED, Cause.NONE, status, error, null, reason, null);
        }
        var outcome =
                switch (status) {
                    case 429, 503 -> Outcome.NOT_DELIVERED;
                    default -> {
                        if (status >= 500) {
                            yield Outcome.UNKNOWN;
                        }
                        yield status >= 400 ? Outcome.STOPPED : Outcome.UNREADABLE;
                    }
                };
        return failed(response, outcome, error);
    }

    private static Submitted failed(Response response, Outcome outcome, String error) {
        return new Submitted(
                outcome,
                cause(response.status()),
                response.status(),
                error,
                null,
                null,
                response.retryAfter());
    }

    static Checked checked(ExternalAnswer answer, UUID operationId, JsonMapper json) {
        if (answer instanceof NoResponse none) {
            return new Checked(Knowledge.ERROR, none.cause(), none.error(), null, null);
        }
        var response = (Response) answer;
        if (response.status() == 200) {
            try {
                var state = state(response, operationId, json);
                return new Checked(Knowledge.FOUND, Cause.NONE, null, state, null);
            } catch (UnreadableException e) {
                return new Checked(
                        Knowledge.ERROR,
                        Cause.UNREADABLE_RESPONSE,
                        e.getMessage(),
                        null,
                        response.retryAfter());
            }
        }
        // Другой 404 означает неверный адрес, а не отсутствие операции.
        if (response.status() == 404
                && "OPERATION_NOT_FOUND".equals(problemText(response, json, "code"))) {
            return new Checked(Knowledge.NOT_FOUND, Cause.NONE, null, null, null);
        }
        return new Checked(
                Knowledge.ERROR,
                cause(response.status()),
                describe(response, json),
                null,
                response.retryAfter());
    }

    /**
     * Страница списка операций.
     *
     * @param page null, если её не удалось получить
     * @param error почему, null вместе со страницей
     */
    record Listed(ExternalState.Page page, String error) {}

    static Listed listed(ExternalAnswer answer, long after, JsonMapper json) {
        return switch (answer) {
            case NoResponse none -> new Listed(null, none.error());
            case Response response when response.status() == 200 -> {
                try {
                    yield new Listed(ExternalState.parsePage(json, response.body(), after), null);
                } catch (UnreadableException e) {
                    yield new Listed(null, e.getMessage());
                }
            }
            case Response response -> new Listed(null, describe(response, json));
        };
    }

    private static Cause cause(int status) {
        return switch (status) {
            case 401, 403 -> Cause.ACCESS_DENIED;
            case 429, 503 -> Cause.UNAVAILABLE;
            default -> {
                if (status >= 500) {
                    yield Cause.SERVER_ERROR;
                }
                yield status >= 400 ? Cause.CONTRACT_VIOLATION : Cause.UNREADABLE_RESPONSE;
            }
        };
    }

    private static ExternalState state(Response response, UUID operationId, JsonMapper json)
            throws UnreadableException {
        var state = ExternalState.parse(json, response.body());
        if (!state.operationId().equals(operationId)) {
            throw new UnreadableException("Ответ о другой операции");
        }
        return state;
    }

    private static String describe(Response response, JsonMapper json) {
        var detail = problemText(response, json, "detail");
        return "HTTP " + response.status() + (detail == null ? "" : ": " + detail);
    }

    /** null, если поля нет, оно пустое или его нельзя сохранить. */
    private static String problemText(Response response, JsonMapper json, String field) {
        try {
            var value = json.readTree(response.body()).path(field);
            if (value.isString()
                    && !value.stringValue().isBlank()
                    && Texts.storable(value.stringValue())) {
                return value.stringValue();
            }
        } catch (JacksonException e) {
            // Тело ошибки не обязано быть понятным, смысл задаёт статус.
        }
        return null;
    }
}
