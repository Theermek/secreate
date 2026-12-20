package secreate.emulator;

import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import java.io.IOException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;

/**
 * Разрыв соединения без ответа. Средствами сервлетов это не сделать: контейнер всегда отвечает хоть
 * чем-то, поэтому соединение закрывает сам Tomcat.
 */
final class Connections {

    private static final String DROP = Connections.class.getName() + ".drop";

    private Connections() {}

    /** Ничего не писать в ответ после этого вызова. */
    static void drop(ServletRequest request) {
        request.setAttribute(DROP, true);
    }

    static final class DropValve extends ValveBase {

        DropValve() {
            super(true);
        }

        @Override
        public void invoke(Request request, Response response)
                throws IOException, ServletException {
            getNext().invoke(request, response);
            if (request.getAttribute(DROP) != null) {
                response.getCoyoteResponse().action(ActionCode.CLOSE_NOW, null);
            }
        }
    }
}
