package secreate.app.exchange;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.OutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Приём сообщений, webhook operationMessage из docs/spec/external.openapi.yaml. */
@RestController
class MessageController {

    private static final Logger LOG = LoggerFactory.getLogger(MessageController.class);

    private final IncomingMessages messages;

    MessageController(IncomingMessages messages) {
        this.messages = messages;
    }

    /** Тело читается сырым: тип и кодировка могут быть любыми, сохранить нужно всё. */
    @PostMapping("/exchange/v1/messages")
    ResponseEntity<Void> receive(HttpServletRequest request) throws IOException {
        var input = request.getInputStream();
        var body = input.readNBytes(IncomingMessages.MAX_BODY + 1);
        // Иначе сервер разорвал бы соединение, и отправитель не увидел бы 202.
        input.transferTo(OutputStream.nullOutputStream());
        try {
            messages.receive(body);
            return ResponseEntity.accepted().build();
        } catch (RuntimeException e) {
            LOG.error("Сообщение внешней системы не сохранено, она повторит его", e);
            return ResponseEntity.status(503).build();
        }
    }
}
