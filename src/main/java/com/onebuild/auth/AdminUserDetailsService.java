package com.onebuild.auth;

import com.onebuild.config.AppProperties;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 管理员用户来源：优先 {@code app_user}；无对应行时回退 yml 配置口令。
 *
 * <p>回退分支保证「删除 app_user 行即回到 yml 口令」的降级路径可用。
 */
@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AppUserRepository repository;
    private final AppProperties props;
    private final PasswordEncoder passwordEncoder;

    public AdminUserDetailsService(AppUserRepository repository, AppProperties props,
                                   PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.props = props;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        if (username == null || username.isBlank()) {
            throw new UsernameNotFoundException("用户名不能为空");
        }
        return repository.findByUsername(username)
                .map(this::fromRow)
                .orElseGet(() -> fromConfig(username));
    }

    private UserDetails fromRow(AppUser user) {
        String role = user.getRole() == null || user.getRole().isBlank()
                ? "ADMIN" : user.getRole();
        String normalized = role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role;
        return User.withUsername(user.getUsername())
                .password(user.getPasswordHash() == null ? "" : user.getPasswordHash())
                .roles(normalized)
                .disabled(!Boolean.TRUE.equals(user.getEnabled()))
                .build();
    }

    private UserDetails fromConfig(String username) {
        String configured = props.getAdmin().getUsername();
        if (configured == null || !configured.equals(username)) {
            throw new UsernameNotFoundException(username);
        }
        return User.withUsername(username)
                .password(passwordEncoder.encode(props.getAdmin().getPassword()))
                .roles("ADMIN")
                .build();
    }
}
