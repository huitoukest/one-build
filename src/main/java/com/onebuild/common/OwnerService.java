package com.onebuild.common;

import com.onebuild.auth.AppUser;
import com.onebuild.auth.AppUserRepository;
import org.springframework.stereotype.Service;

/**
 * 资源/用户归属与权限辅助（Sprint 2.7）。
 *
 * <p>归属占位值：{@code 0} 表示系统/超管/无归属（数据库不使用 NULL 表达归属语义）。
 * 当前登录普通管理员 → {@code app_user.id}；超级管理员/未登录/system → {@code 0}。</p>
 */
@Service
public class OwnerService {

    /** 系统/超级管理员/无归属占位值。 */
    public static final long SYSTEM_OWNER_ID = 0L;

    private final AppUserRepository userRepository;

    public OwnerService(AppUserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /** 创建资源/用户时写入的归属 id；超管/系统为 0，普通管理员为本人 id。 */
    public Long currentOwnerId() {
        if (!CurrentUser.isAuthenticated() || CurrentUser.isSuperAdmin()) {
            return SYSTEM_OWNER_ID;
        }
        return ownerIdOf(CurrentUser.username());
    }

    /** 按用户名解析归属 id；system/未知用户/超管返回 0。 */
    public Long ownerIdOf(String username) {
        if (username == null || username.isBlank() || CurrentUser.SYSTEM.equals(username)) {
            return SYSTEM_OWNER_ID;
        }
        try {
            return userRepository.findByUsername(username)
                    .map(user -> isSuperAdminRole(user) ? SYSTEM_OWNER_ID : user.getId())
                    .orElse(SYSTEM_OWNER_ID);
        } catch (RuntimeException e) {
            return SYSTEM_OWNER_ID;
        }
    }

    /** 当前登录用户在 app_user 中的 id；未找到返回 null。 */
    public Long currentUserId() {
        if (!CurrentUser.isAuthenticated()) {
            return null;
        }
        String username = CurrentUser.username();
        if (username == null || username.isBlank() || CurrentUser.SYSTEM.equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).map(AppUser::getId).orElse(null);
    }

    /** 是否超管/系统上下文（未登录的内部调度、测试系统调用等同超管）。 */
    public boolean isSystemOrSuperAdmin() {
        if (!CurrentUser.isAuthenticated()) {
            return true;
        }
        return CurrentUser.isSuperAdmin();
    }

    /** 仅超管可执行的操作守卫。 */
    public void requireSuperAdmin(String message) {
        if (!isSystemOrSuperAdmin()) {
            throw ApiException.forbidden(message == null || message.isBlank()
                    ? "仅超级管理员可执行该操作" : message);
        }
    }

    /**
     * 当前管理员是否可管理指定归属资源：超管/系统全部可管理；普通管理员仅 ownerId=本人 id；
     * 普通用户不可管理；ownerId=0 仅超管/系统可管理。
     */
    public boolean canManageOwned(Long ownerId) {
        if (isSystemOrSuperAdmin()) {
            return true;
        }
        if (!CurrentUser.isAdmin()) {
            return false;
        }
        Long userId = currentUserId();
        return userId != null && ownerId != null && ownerId.equals(userId) && userId != SYSTEM_OWNER_ID;
    }

    /** 归属归属校验，越权抛 403。 */
    public void requireManageOwned(Long ownerId, String message) {
        if (!canManageOwned(ownerId)) {
            throw ApiException.forbidden(message == null || message.isBlank()
                    ? "无权限操作该资源" : message);
        }
    }

    /** 当前管理员可见的归属过滤：普通管理员仅本人归属，超管/系统全部。 */
    public boolean visibleInAdminList(Long ownerId) {
        return canManageOwned(ownerId);
    }

    /** 归属展示名称：0=超管/系统，其它查用户名。 */
    public String ownerName(Long ownerId) {
        if (ownerId == null || ownerId == SYSTEM_OWNER_ID) {
            return "超管/系统";
        }
        return userRepository.findById(ownerId).map(AppUser::getUsername)
                .orElse("未知用户#" + ownerId);
    }

    /** 目标归属管理员校验：返回 0 合法；非 0 必须是启用状态的普通管理员 ADMIN。 */
    public AppUser requireAssignableAdmin(Long ownerId) {
        if (ownerId == null || ownerId == SYSTEM_OWNER_ID) {
            return null;
        }
        AppUser target = userRepository.findById(ownerId)
                .orElseThrow(() -> ApiException.badRequest("归属管理员不存在"));
        if (!"ADMIN".equals(normalizedRole(target)) || !Boolean.TRUE.equals(target.getEnabled())) {
            throw ApiException.badRequest("归属管理员必须为启用状态的普通管理员");
        }
        return target;
    }

    public static boolean isSuperAdminRole(AppUser user) {
        return user != null && "SUPER_ADMIN".equals(normalizedRole(user));
    }

    public static String normalizedRole(AppUser user) {
        if (user == null) {
            return "USER";
        }
        String role = user.getRole() == null || user.getRole().isBlank() ? "USER" : user.getRole();
        role = role.trim().toUpperCase();
        return role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role;
    }
}
