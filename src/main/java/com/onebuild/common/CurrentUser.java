package com.onebuild.common;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 当前登录用户工具。
 *
 * <p>未登录返回 system；角色判断以 Spring Security authority 为准（ROLE_SUPER_ADMIN / ROLE_ADMIN / ROLE_USER）。</p>
 */
public final class CurrentUser {

    public static final String SYSTEM = "system";

    private CurrentUser() {
    }

    private static Authentication authentication() {
        return SecurityContextHolder.getContext().getAuthentication();
    }

    private static boolean authenticated(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && !"anonymousUser".equals(authentication.getPrincipal());
    }

    /**
     * 获取当前登录用户名。
     *
     * @return 用户名；未登录返回 system
     */
    public static String username() {
        Authentication authentication = authentication();
        if (!authenticated(authentication)) {
            return SYSTEM;
        }
        return authentication.getName();
    }

    /** 是否存在已认证登录用户（未登录/system 上下文返回 false）。 */
    public static boolean isAuthenticated() {
        return authenticated(authentication());
    }

    /** 当前登录用户是否具备管理员权限（SUPER_ADMIN 或 ADMIN）。 */
    public static boolean isAdmin() {
        return hasRole("ROLE_SUPER_ADMIN") || hasRole("ROLE_ADMIN");
    }

    /** 当前登录用户是否超级管理员。 */
    public static boolean isSuperAdmin() {
        return hasRole("ROLE_SUPER_ADMIN");
    }

    /** 当前登录用户是否普通用户。 */
    public static boolean isUser() {
        return hasRole("ROLE_USER");
    }

    private static boolean hasRole(String authority) {
        Authentication authentication = authentication();
        if (!authenticated(authentication)) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .anyMatch(a -> authority.equals(a.getAuthority()));
    }
}
