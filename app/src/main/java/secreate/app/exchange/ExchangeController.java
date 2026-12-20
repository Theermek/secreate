package secreate.app.exchange;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/operator/exchanges")
class ExchangeController {

    private final ExchangeCards cards;

    ExchangeController(ExchangeCards cards) {
        this.cards = cards;
    }

    @GetMapping("/{taskId}")
    ExchangeDetails get(@PathVariable UUID taskId) {
        return cards.get(taskId);
    }
}
