package secreate.app.identity;

import java.util.Collection;
import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.UserDetails;

/** Нужен только для проверки пароля. В сессию попадает {@link CurrentUser}, без хеша. */
record Account(CurrentUser user, String passwordHash) implements UserDetails {

    static List<GrantedAuthority> authorities(Role role) {
        return AuthorityUtils.createAuthorityList("ROLE_" + role);
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities(user.role());
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return user.login();
    }

    /** Хеш не должен попасть в журнал. */
    @Override
    public String toString() {
        return user.toString();
    }
}
