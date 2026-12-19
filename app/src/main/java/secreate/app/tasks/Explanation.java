package secreate.app.tasks;

import secreate.app.api.TaskLink;
import secreate.app.exchange.Delivery;

/** Пояснение к состоянию обычными словами, тексты — по таблице из docs/spec/states.md. */
final class Explanation {

    private Explanation() {}

    static String of(
            TaskState state,
            Delivery delivery,
            boolean delayed,
            boolean underReview,
            String rejectionReason,
            String resultDetails,
            TaskLink correctedBy) {
        return switch (state) {
            case SENDING ->
                    delayed
                            ? "Отправка задерживается. Задание сохранено и будет отправлено,"
                                    + " создавать заново не нужно"
                            : "Задание сохранено и отправляется во внешнюю систему";
            case IN_PROGRESS -> "Внешняя система приняла задание, ждём результата";
            case CLARIFYING ->
                    delivery == Delivery.CONFIRMED
                            ? "Внешняя система приняла задание, но результата долго нет."
                                    + " Разбирается оператор"
                            : "Задание могло дойти до внешней системы, проверяем."
                                    + " Создавать заново не нужно";
            case ACTION_REQUIRED ->
                    delivery == Delivery.LOST
                            ? "Внешняя система потеряла сведения о задании, исполнена ли работа —"
                                    + " неизвестно. Уточните это и, если нужно, создайте задание"
                                    + " заново"
                            : "Внешняя система отвергла задание: " + rejectionReason;
            case REPLACED -> "Вместо этого задания создано № " + correctedBy.number();
            case DONE -> "Работа исполнена" + review(underReview);
            case FAILED ->
                    (resultDetails == null
                                    ? "Внешняя система не выполнила работу"
                                    : "Внешняя система не выполнила работу: " + resultDetails)
                            + review(underReview);
        };
    }

    private static String review(boolean underReview) {
        return underReview ? ". Результат уточняется" : "";
    }
}
