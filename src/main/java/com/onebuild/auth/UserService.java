package com.onebuild.auth;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.config.AppProperties;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户管理（Sprint 2.7 三级角色与用户归属）：
 * <ul>
 *   <li>超管唯一（启动配置同步，不可通过本服务新增/禁用/降级/删除/重置）；</li>
 *   <li>超管管理普通管理员（ADMIN）与普通用户（USER），可调整 ADMIN↔USER 角色与分配/移交用户归属；</li>
 *   <li>普通管理员仅可创建/管理 owner_id=本人 的 USER（本人创建或超管分配）。</li>
 * </ul>
 */
@Service
public class UserService {

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_USERNAME_LENGTH = 64;
    private static final String ROLE_SUPER_ADMIN = "SUPER_ADMIN";
    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_USER = "USER";

    private final AppUserRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final OwnerService ownerService;
    private final AppProperties props;

    public UserService(AppUserRepository repository, PasswordEncoder passwordEncoder,
                       AuditService auditService, OwnerService ownerService, AppProperties props) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.ownerService = ownerService;
        this.props = props;
    }

    public List<Map<String, Object>> list() {
        List<AppUser> users = repository.findAllByOrderByIdAsc();
        if (ownerService.isSystemOrSuperAdmin()) {
            return users.stream().map(this::view).toList();
        }
        if (!CurrentUser.isAdmin()) {
            throw ApiException.forbidden("无权限查看用户列表");
        }
        Long ownerId = ownerService.currentUserId();
        if (ownerId == null) {
            return List.of();
        }
        return users.stream()
                .filter(user -> ROLE_USER.equals(role(user)))
                .filter(user -> ownerId.equals(ownerId(user)))
                .map(this::view)
                .toList();
    }

    public Map<String, Object> create(String rawUsername, String password) {
        return create(rawUsername, password, null, null);
    }

    public Map<String, Object> create(String rawUsername, String password, String rawRole, Long requestedOwnerId) {
        String username = normalizeUsername(rawUsername);
        validatePassword(password);
        boolean superAdmin = ownerService.isSystemOrSuperAdmin();
        if (!superAdmin && !CurrentUser.isAdmin()) {
            throw ApiException.forbidden("无权限创建用户");
        }
        String role;
        Long ownerId;
        if (superAdmin) {
            String normalized = rawRole == null || rawRole.isBlank() ? ROLE_USER : normalizeRole(rawRole);
            if (ROLE_SUPER_ADMIN.equals(normalized)) {
                throw ApiException.badRequest("不可创建超级管理员账号");
            }
            if (!ROLE_ADMIN.equals(normalized) && !ROLE_USER.equals(normalized)) {
                throw ApiException.badRequest("角色仅支持 ADMIN / USER");
            }
            role = normalized;
            ownerId = requestedOwnerId == null ? OwnerService.SYSTEM_OWNER_ID : requestedOwnerId;
            if (ROLE_ADMIN.equals(role) && ownerId != OwnerService.SYSTEM_OWNER_ID) {
                throw ApiException.badRequest("普通管理员账号不设置归属管理员");
            }
            ownerService.requireAssignableAdmin(ownerId);
        } else {
            if (rawRole != null && !rawRole.isBlank() && !ROLE_USER.equals(normalizeRole(rawRole))) {
                throw ApiException.forbidden("普通管理员仅可创建普通用户");
            }
            Long selfId = ownerService.currentUserId();
            if (selfId == null) {
                throw ApiException.forbidden("无法识别当前普通管理员");
            }
            if (requestedOwnerId != null && !selfId.equals(requestedOwnerId)) {
                throw ApiException.forbidden("普通管理员仅可创建归属本人的用户");
            }
            role = ROLE_USER;
            ownerId = selfId;
        }
        String configuredAdmin = props.getAdmin().getUsername();
        if (repository.existsByUsername(username)
                || (configuredAdmin != null && configuredAdmin.equals(username))) {
            throw ApiException.conflict("NAME_EXISTS", "用户名已存在", null);
        }
        Long operatorId = ownerService.currentUserId();
        LocalDateTime now = LocalDateTime.now();
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setRole(role);
        user.setEnabled(true);
        user.setSessionVersion(0);
        user.setOwnerId(ownerId);
        user.setCreatedBy(operatorId == null ? 0L : operatorId);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        AppUser saved = repository.save(user);
        auditService.record("CREATE", "USER", String.valueOf(saved.getId()),
                "创建用户 " + saved.getUsername() + "（" + role + "，归属 "
                        + ownerService.ownerName(ownerId) + "）");
        return view(saved);
    }

    public Map<String, Object> resetPassword(Long id, String newPassword) {
        AppUser user = get(id);
        requireManageable(user, "重置密码");
        validatePassword(newPassword);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setSessionVersion(nextVersion(user));
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                "重置用户 " + saved.getUsername() + " 密码（" + role(saved) + "，bcrypt）");
        return view(saved);
    }

    public Map<String, Object> setEnabled(Long id, Boolean enabled) {
        if (enabled == null) {
            throw ApiException.badRequest("enabled 不能为空");
        }
        AppUser user = get(id);
        requireManageable(user, enabled ? "启用" : "禁用");
        user.setEnabled(enabled);
        if (!enabled) {
            user.setSessionVersion(nextVersion(user));
        }
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                (enabled ? "启用用户 " : "禁用用户 ") + saved.getUsername() + "（" + role(saved) + "）");
        return view(saved);
    }

    /** 超管调整角色（仅 ADMIN ↔ USER；不可调整超管）。 */
    public Map<String, Object> changeRole(Long id, String rawRole) {
        ownerService.requireSuperAdmin("仅超级管理员可调整用户角色");
        AppUser user = get(id);
        if (ROLE_SUPER_ADMIN.equals(role(user))) {
            throw ApiException.badRequest("不可调整超级管理员角色");
        }
        String newRole = normalizeRole(rawRole);
        if (!ROLE_ADMIN.equals(newRole) && !ROLE_USER.equals(newRole)) {
            throw ApiException.badRequest("角色仅支持 ADMIN / USER");
        }
        String fromRole = role(user);
        if (fromRole.equals(newRole)) {
            return view(user);
        }
        user.setRole(newRole);
        // 普通管理员账号不归属某个管理员；降为 USER 时默认归超管/系统，待超管分配
        user.setOwnerId(OwnerService.SYSTEM_OWNER_ID);
        user.setSessionVersion(nextVersion(user));
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        ownerService.requireSuperAdmin("仅超级管理员可调整用户角色");
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                "调整用户 " + saved.getUsername() + " 角色：" + fromRole + " → " + newRole);
        return view(saved);
    }

    /** 超管分配/移交普通用户归属；ownerId=0 表示归超管/系统。 */
    public Map<String, Object> assignOwner(Long id, Long requestedOwnerId) {
        ownerService.requireSuperAdmin("仅超级管理员可分配/移交用户归属");
        AppUser user = get(id);
        if (!ROLE_USER.equals(role(user))) {
            throw ApiException.badRequest("仅普通用户可分配归属");
        }
        Long ownerId = requestedOwnerId == null ? OwnerService.SYSTEM_OWNER_ID : requestedOwnerId;
        ownerService.requireAssignableAdmin(ownerId);
        Long fromOwner = ownerId(user);
        if (fromOwner.equals(ownerId)) {
            return view(user);
        }
        user.setOwnerId(ownerId);
        user.setSessionVersion(nextVersion(user));
        user.setUpdatedAt(LocalDateTime.now());
        AppUser saved = repository.save(user);
        auditService.record("UPDATE", "USER", String.valueOf(saved.getId()),
                "移交用户 " + saved.getUsername() + " 归属："
                        + ownerService.ownerName(fromOwner) + " → " + ownerService.ownerName(ownerId));
        return view(saved);
    }

    private void requireManageable(AppUser target, String action) {
        String targetRole = role(target);
        if (ownerService.isSystemOrSuperAdmin()) {
            if (ROLE_SUPER_ADMIN.equals(targetRole)) {
                throw ApiException.forbidden("超级管理员账号由启动配置管理，不可" + action);
            }
            return;
        }
        if (!CurrentUser.isAdmin()) {
            throw ApiException.forbidden("无权限" + action + "用户");
        }
        Long selfId = ownerService.currentUserId();
        if (!ROLE_USER.equals(targetRole) || selfId == null || !selfId.equals(ownerId(target))) {
            throw ApiException.forbidden("普通管理员仅可管理归属本人的普通用户");
        }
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
        if (CurrentUser.SYSTEM.equalsIgnoreCase(username)) {
            throw ApiException.badRequest("用户名 system 为系统保留名，不能使用");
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

    private static String normalizeRole(String raw) {
        String role = raw == null ? "" : raw.trim().toUpperCase();
        return role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role;
    }

    private static String role(AppUser user) {
        return OwnerService.normalizedRole(user);
    }

    private static Long ownerId(AppUser user) {
        return user.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : user.getOwnerId();
    }

    private Map<String, Object> view(AppUser user) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", user.getId());
        map.put("username", user.getUsername());
        map.put("role", role(user));
        map.put("enabled", Boolean.TRUE.equals(user.getEnabled()));
        map.put("ownerId", ownerId(user));
        map.put("ownerName", ownerService.ownerName(ownerId(user)));
        map.put("createdBy", user.getCreatedBy());
        map.put("createdAt", user.getCreatedAt());
        map.put("updatedAt", user.getUpdatedAt());
        return map;
    }
}
