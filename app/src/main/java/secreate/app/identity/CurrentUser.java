package secreate.app.identity;

import java.io.Serializable;

/** Вошедший пользователь: {@code @AuthenticationPrincipal CurrentUser user}. */
public record CurrentUser(long id, String login, String name, Role role) implements Serializable {}
