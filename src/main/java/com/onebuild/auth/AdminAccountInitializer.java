package com.onebuild.auth;

import com.onebuild.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 启动时同步唯一超级管理员账号。
 *
 * <p>由 {@code application.yml} 的 {@code one-build.admin.username/password} 决定：确保该账号存在、
 * role={@code SUPER_ADMIN}、enabled=true、口令为配置口令（bcrypt 存储）、owner_id=0；其他历史
 * {@code SUPER_ADMIN} 降为 {@code ADMIN}，保证全库仅一个超管。超管密码只来自启动配置，不可在界面/接口修改。</p>
 */
@Component
public class AdminAccountInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountInitializer.class);

    private final AppUserRepository repository;
    private final AppProperties props;
    private final PasswordEncoder passwordEncoder;

    public AdminAccountInitializer(AppUserRepository repository, AppProperties props,
                                   PasswordEncoder passwordEncoder) {
        this.repository = repository;
        this.props = props;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        String username = props.getAdmin().getUsername();
        if (username == null || username.isBlank()) {
            return;
        }
        String rawPassword = props.getAdmin().getPassword();
        LocalDateTime now = LocalDateTime.now();
        AppUser configured = repository.findByUsername(username).orElse(null);
        if (configured == null) {
            AppUser user = new AppUser();
            user.setUsername(username);
            user.setPasswordHash(passwordEncoder.encode(rawPassword));
            user.setRole("SUPER_ADMIN");
            user.setEnabled(true);
            user.setSessionVersion(0);
            user.setOwnerId(0L);
            user.setCreatedBy(0L);
            user.setCreatedAt(now);
            user.setUpdatedAt(now);
            try {
                repository.save(user);
                log.info("已播种唯一超级管理员账号 username={}", username);
            } catch (DataIntegrityViolationException e) {
                log.info("超级管理员账号已存在，跳过播种 username={}", username);
            }
        } else {
            boolean changed = false;
            boolean sessionChanged = false;
            String currentRole = OwnerServiceCompat.normalizedRole(configured);
            if (!"SUPER_ADMIN".equals(currentRole)) {
                configured.setRole("SUPER_ADMIN");
                changed = true;
                sessionChanged = true;
            }
            if (!Boolean.TRUE.equals(configured.getEnabled())) {
                configured.setEnabled(true);
                changed = true;
                sessionChanged = true;
            }
            if (configured.getOwnerId() == null || configured.getOwnerId() != 0L) {
                configured.setOwnerId(0L);
                changed = true;
                sessionChanged = true;
            }
            boolean passwordMatches = configured.getPasswordHash() != null
                    && passwordEncoder.matches(rawPassword, configured.getPasswordHash());
            if (!passwordMatches) {
                configured.setPasswordHash(passwordEncoder.encode(rawPassword));
                changed = true;
                sessionChanged = true;
            }
            if (sessionChanged) {
                configured.setSessionVersion(nextVersion(configured));
            }
            if (changed) {
                configured.setUpdatedAt(now);
                repository.save(configured);
                log.info("已按启动配置同步超级管理员账号 username={}", username);
            }
        }
        // 保证全库仅一个 SUPER_ADMIN：其他历史超管降为普通管理员
        for (AppUser other : repository.findAllByOrderByIdAsc()) {
            if (!username.equals(other.getUsername())
                    && "SUPER_ADMIN".equals(OwnerServiceCompat.normalizedRole(other))) {
                other.setRole("ADMIN");
                other.setSessionVersion(nextVersion(other));
                other.setUpdatedAt(now);
                repository.save(other);
                log.warn("发现多余 SUPER_ADMIN 账号并降级为 ADMIN username={}", other.getUsername());
            }
        }
    }

    private static int nextVersion(AppUser user) {
        return (user.getSessionVersion() == null ? 0 : user.getSessionVersion()) + 1;
    }

    /** 避免 auth 包与 common OwnerService 循环依赖的最小角色归一化。 */
    private static final class OwnerServiceCompat {
        static String normalizedRole(AppUser user) {
            if (user == null) {
                return "USER";
            }
            String role = user.getRole() == null || user.getRole().isBlank() ? "USER" : user.getRole();
            role = role.trim().toUpperCase();
            return role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role;
        }
    }
}
