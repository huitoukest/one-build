package com.onebuild.environment;

import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;

/**
 * 环境可见性/部署访问判定（Sprint 2.8）。
 *
 * <p>adminOnly 环境对已认证普通用户不可见；管理员、未登录/system 自动化上下文可见。
 * 普通管理员另需满足 2.7 资源归属隔离（仅本人归属环境）。</p>
 */
public final class EnvironmentAccess {

    private EnvironmentAccess() {
    }

    /** 是否可见/可部署该环境：非 adminOnly 恒为 true；adminOnly 仅管理员或未登录/system 上下文为 true。 */
    public static boolean canSee(Environment environment) {
        if (environment == null || !Boolean.TRUE.equals(environment.getAdminOnly())) {
            return true;
        }
        return CurrentUser.isAdmin()
                || !CurrentUser.isAuthenticated()
                || CurrentUser.SYSTEM.equals(CurrentUser.username());
    }

    /** 在当前用户上下文下是否可访问该环境（叠加普通管理员归属过滤）。 */
    public static boolean canAccess(Environment environment, OwnerService ownerService) {
        if (!canSee(environment)) {
            return false;
        }
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(environment.getOwnerId())) {
            return false;
        }
        return true;
    }
}
