package secreate.emulator;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Управление эмулятором. Частью контракта внешней системы не является и доступно всегда. */
@RestController
@RequestMapping("/control")
class ControlController {

    private final Modes modes;
    private final Operations operations;
    private final TransactionTemplate transaction;

    ControlController(Modes modes, Operations operations, TransactionTemplate transaction) {
        this.modes = modes;
        this.operations = operations;
        this.transaction = transaction;
    }

    @GetMapping("/settings")
    Modes.Settings settings() {
        return modes.read();
    }

    @PatchMapping(path = "/settings", consumes = MediaType.APPLICATION_JSON_VALUE)
    Modes.Settings change(@RequestBody(required = false) byte[] body) {
        return transaction.execute(_ -> modes.change(body == null ? new byte[0] : body));
    }

    @PostMapping("/reset")
    Modes.Settings reset() {
        return modes.reset();
    }

    @PostMapping("/forget-operations")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void forget() {
        operations.forget();
    }
}
