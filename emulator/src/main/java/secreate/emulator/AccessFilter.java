package secreate.emulator;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/** Ключ приложения на всём контракте внешней системы. Управление эмулятором открыто. */
class AccessFilter extends OncePerRequestFilter {

    private final byte[] expected;
    private final JsonMapper json;
    private final Modes modes;

    AccessFilter(String appToken, JsonMapper json, Modes modes) {
        this.modes = modes;
        this.expected = ("Bearer " + appToken).getBytes(StandardCharsets.UTF_8);
        this.json = json;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var header = request.getHeader(HttpHeaders.AUTHORIZATION);
        // Время сравнения не зависит от того, сколько символов совпало.
        if (header != null
                && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))
                && !modes.read().denyAccess()) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(401);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getOutputStream()
                .write(
                        json.writeValueAsBytes(
                                new Problem(401, "UNAUTHORIZED", "Неверный ключ доступа")));
    }
}
