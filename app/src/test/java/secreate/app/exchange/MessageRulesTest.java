package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import secreate.app.exchange.MessageRules.Decision;
import secreate.app.exchange.MessageRules.Disposition;

/** U01: строки 2–8 таблицы «Применение сообщения». Строку 1 проверяет IncomingMessagesIT. */
class MessageRulesTest {

    @ParameterizedTest(name = "строка {0}: {1}, результат {2}, применена {3}, пришло {4} v{5}")
    @CsvSource(
            textBlock =
                    """
                    2, seen, SUCCEEDED, 3, SUCCEEDED,   3, DUPLICATE, false, false
                    2, seen, SUCCEEDED, 3, FAILED,      4, DUPLICATE, false, false
                    2, seen,          , 2, IN_PROGRESS, 2, DUPLICATE, false, false
                    3, new,  SUCCEEDED, 3, FAILED,      4, CONFLICT,  false, true
                    3, new,  SUCCEEDED, 3, FAILED,      3, CONFLICT,  false, true
                    3, new,  FAILED,    3, SUCCEEDED,   1, CONFLICT,  false, true
                    4, new,  SUCCEEDED, 3, IN_PROGRESS, 4, CONFLICT,  false, true
                    5, new,           , 3, SUCCEEDED,   2, APPLIED,   true,  true
                    5, new,           , 3, FAILED,      3, APPLIED,   true,  true
                    6, new,           , 3, ACCEPTED,    1, STALE,     false, false
                    6, new,           , 3, ACCEPTED,    3, STALE,     false, false
                    6, new,  SUCCEEDED, 3, IN_PROGRESS, 2, STALE,     false, false
                    6, new,  SUCCEEDED, 3, SUCCEEDED,   2, STALE,     false, false
                    7, new,           , 0, SUCCEEDED,   3, APPLIED,   true,  false
                    7, new,           , 2, FAILED,      3, APPLIED,   true,  false
                    7, new,  SUCCEEDED, 3, SUCCEEDED,   4, APPLIED,   false, false
                    8, new,           , 0, ACCEPTED,    1, APPLIED,   false, false
                    8, new,           , 1, IN_PROGRESS, 5, APPLIED,   false, false
                    """)
    void eachRowOfTheTable(
            int row,
            String seen,
            ExternalStatus result,
            long applied,
            ExternalStatus status,
            long version,
            Disposition disposition,
            boolean recordsResult,
            boolean conflict) {
        assertThat(MessageRules.decide(seen.equals("seen"), result, applied, status, version))
                .as("строка %d", row)
                .isEqualTo(new Decision(disposition, recordsResult, conflict));
    }
}
