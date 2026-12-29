package com.onebuild.common;

import com.onebuild.auth.AppUser;
import com.onebuild.auth.AppUserRepository;
import org.springframework.stereotype.Service;

/**
 * 资源归属辅助（2.4 仅写入 owner_id，不启用权限过滤）。
 *
 * <p>当前登录用户 → {@code app_user.id}；未登录、system、查不到或查询异常均返回 null。</p>
 */
@Service
public class OwnerService {

    private final AppUserRepository userRepository;

    public OwnerService(AppUserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /** 当前操作人的归属 id；无法识别时返回 null。 */
    public Long currentOwnerId() {
        return ownerIdOf(CurrentUser.username());
    }

    /** 按用户名解析归属 id；system/未知用户/查询异常返回 null。 */
    public Long ownerIdOf(String username) {
        if (username == null || username.isBlank() || CurrentUser.SYSTEM.equals(username)) {
            return null;
        }
        try {
            return userRepository.findByUsername(username).map(AppUser::getId).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
