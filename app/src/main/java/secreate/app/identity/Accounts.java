package secreate.app.identity;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;
import secreate.app.api.Texts;

@Component
class Accounts implements UserDetailsService {

    private final JdbcClient jdbc;

    Accounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Account loadUserByUsername(String login) {
        if (!Texts.storable(login)) {
            throw new UsernameNotFoundException("Недопустимый логин");
        }
        return jdbc.sql("SELECT id, login, name, role, password_hash FROM app_user WHERE login = ?")
                .param(login)
                .query((row, number) ->
                        new Account(
                                new CurrentUser(
                                        row.getLong("id"),
                                        row.getString("login"),
                                        row.getString("name"),
                                        Role.valueOf(row.getString("role"))),
                                row.getString("password_hash")))
                .optional()
                .orElseThrow(() -> new UsernameNotFoundException("Пользователя нет"));
    }
}
