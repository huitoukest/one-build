package com.onebuild.auth;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.config.AppProperties;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 简单用户管理：管理员创建普通用户、启用/禁用、重置密码；密码均以 bcrypt 编码保存（兼容校验旧 md5+salt）。
 */
@Service
public class UserService {

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_USERNAME_LENGTH = 64;

    private final AppUserRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final AppProperties props;

    public UserService(AppUserRepository repository, PasswordEncoder passwordEncoder,
                       AuditService auditService, AppProperties props) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.props = props;
    }

    public List<Map<String, Object>> list() {
        return repository.findAllByOrderByIdAsc().stream().map(this::view).toList();
    }

    public Map<String, Object> create(String rawUsername, String password) {
        String username = normalizeUsername(rawUsername);
        validatePassword(password);
        String configuredAdmin = props.getAdmin().getUsername();
        if (repository.existsByUsername(username)
                || (configuredAdmin != null && configuredAdmin.equals(username))) {
            throw ApiException.conflict("NAME_EXISTS", "用户名已存在", null);
        }
        Long operatorId = repository.findByUsername(CurrentUser.username())
                .map(AppUser::getId).orElse(0L);
        LocalDateTime now = LocalDateTime.now();
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setRole("USER");
        user.setEnabled(true);
        user.setSessionVersion(0);
        user.setCreatedBy(operatorId);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        AppUser saved = repository.save(user);
        auditService.record("CREATE", "USER", String.valueOf(saved.getId()),
                "创建用户 " + saved.getUsername() + "（USER）");
        return view(saved);
    }

    public Map<String, Object> resetPassword(Long id, String newPassword) {
        AppUser user = get(id);
        validatePassword(newPassword);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setSessionVersion(nextVersion(user));
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                "重置用户 " + saved.getUsername() + " 密码（bcrypt）");
        return view(saved);
    }

    public Map<String, Object> setEnabled(Long id, Boolean enabled) {
        if (enabled == null) {
            throw ApiException.badRequest("enabled 不能为空");
        }
        AppUser user = get(id);
        if ("ADMIN".equals(normalizedRole(user))) {
            throw ApiException.badRequest("不能修改管理员账号的启用状态");
        }
        user.setEnabled(enabled);
        if (!enabled) {
            user.setSessionVersion(nextVersion(user));
        }
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                (enabled ? "启用用户 " : "禁用用户 ") + saved.getUsername());
        return view(saved);
    }

    private AppUser get(Long id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("用户不存在"));
    }

    private String normalizeUsername(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("用户名不能为空");
        }
        String username = raw.strip();
        if (username.length() > MAX_USERNAME_LENGTH) {
            throw ApiException.badRequest("用户名长度不能超过 " + MAX_USERNAME_LENGTH);
        }
        if (username.chars().anyMatch(Character::isWhitespace)) {
            throw ApiException.badRequest("用户名不能包含空白字符");
        }
        return username;
    }

    private void validatePassword(String password) {
        if (password == null || password.isBlank()) {
            throw ApiException.badRequest("密码不能为空");
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw ApiException.badRequest("密码长度不能少于 " + MIN_PASSWORD_LENGTH + " 位");
        }
    }

    private int nextVersion(AppUser user) {
        return (user.getSessionVersion() == null ? 0 : user.getSessionVersion()) + 1;
    }

    private static String normalizedRole(AppUser user) {
        String role = user.getRole() == null || user.getRole().isBlank() ? "ADMIN" : user.getRole();
        return role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role;
    }

    private Map<String, Object> view(AppUser user) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", user.getId());
        map.put("username", user.getUsername());
        map.put("role", normalizedRole(user));
        map.put("enabled", Boolean.TRUE.equals(user.getEnabled()));
        map.put("createdBy", user.getCreatedBy());
        map.put("createdAt", user.getCreatedAt());
        map.put("updatedAt", user.getUpdatedAt());
        return map;
    }
}
