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
 * 启动时播种管理员：{@code app_user} 无配置管理员行则按 yml 口令建行；已有行不覆盖。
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
        if (repository.findByUsername(username).isPresent()) {
            return;
        }
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(props.getAdmin().getPassword()));
        user.setRole("ADMIN");
        user.setEnabled(true);
        user.setSessionVersion(0);
        user.setCreatedBy(0L);
        LocalDateTime now = LocalDateTime.now();
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        try {
            repository.save(user);
            log.info("已播种管理员账号 username={}", username);
        } catch (DataIntegrityViolationException e) {
            log.info("管理员账号已存在，跳过播种 username={}", username);
        }
    }
}
