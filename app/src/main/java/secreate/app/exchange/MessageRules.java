package secreate.app.exchange;

/** Таблица «Применение сообщения» из docs/spec/states.md, строки 2–8. */
final class MessageRules {

    enum Disposition {
        APPLIED("применено"),
        DUPLICATE("повтор"),
        STALE("устарело"),
        CONFLICT("расхождение");

        private final String title;

        Disposition(String title) {
            this.title = title;
        }

        String title() {
            return title;
        }
    }

    /**
     * @param recordsResult записать состояние сообщения как результат
     * @param conflict открыть расхождение
     */
    record Decision(Disposition disposition, boolean recordsResult, boolean conflict) {}

    private MessageRules() {}

    /**
     * @param seen та же версия с тем же состоянием уже обработана
     * @param result текущий результат или null
     */
    static Decision decide(
            boolean seen,
            ExternalStatus result,
            long appliedVersion,
            ExternalStatus status,
            long version) {
        var newer = version > appliedVersion;
        if (seen) {
            return new Decision(Disposition.DUPLICATE, false, false);
        }
        if (result != null && status.isFinal() && status != result) {
            return new Decision(Disposition.CONFLICT, false, true);
        }
        if (result != null && !status.isFinal() && newer) {
            return new Decision(Disposition.CONFLICT, false, true);
        }
        if (result == null && status.isFinal() && !newer) {
            return new Decision(Disposition.APPLIED, true, true);
        }
        if (!newer) {
            return new Decision(Disposition.STALE, false, false);
        }
        // Тот же результат с новой версией: остаётся первый вместе с его текстом и датой.
        return new Decision(Disposition.APPLIED, status.isFinal() && result == null, false);
    }
}
