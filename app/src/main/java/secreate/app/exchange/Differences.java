package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.List;
import secreate.app.exchange.ExternalAnswer.Knowledge;

/** Чем последний ответ внешней системы отличается от наших сведений, обычными словами. */
final class Differences {

    private Differences() {}

    /**
     * @param knownSince когда внешняя система в последний раз доказала, что знает операцию; null,
     *     если доказательств не было
     */
    static List<String> of(
            ExchangeDetails.External external,
            Delivery delivery,
            ExternalStatus result,
            long appliedVersion,
            OffsetDateTime knownSince) {
        if (external.outcome() == Knowledge.NEVER_ASKED || external.outcome() == Knowledge.ERROR) {
            return List.of();
        }
        // Ответ старше наших сведений: он отстал, а не расходится с ними.
        if (knownSince != null && knownSince.isAfter(external.askedAt())) {
            return List.of();
        }
        if (external.outcome() == Knowledge.NOT_FOUND) {
            var accepted = delivery == Delivery.CONFIRMED || delivery == Delivery.LOST;
            return accepted
                    ? List.of("Внешняя система приняла операцию, но больше её не знает")
                    : List.of();
        }
        var status = external.status();
        if (result != null && status != result) {
            return List.of(
                    "Внешняя система сообщает «%s», у нас записано «%s»"
                            .formatted(status.title(), result.title()));
        }
        if (external.version() < appliedVersion) {
            return List.of(
                    "Внешняя система сообщает версию %d, хотя раньше сообщала %d"
                            .formatted(external.version(), appliedVersion));
        }
        return List.of();
    }
}
