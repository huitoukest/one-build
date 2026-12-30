package com.onebuild.auth;

import com.onebuild.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 用户管理接口（SUPER_ADMIN/ADMIN 按范围访问，超管专属操作服务端校验）。 */
@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserService service;

    public UserController(UserService service) {
        this.service = service;
    }

    public record CreateUserRequest(String username, String password, String role, Long ownerId) {
    }

    /** 兼容 newPassword / password 两种重置密码字段。 */
    public record ResetPasswordRequest(String newPassword, String password) {
    }

    public record EnabledRequest(Boolean enabled) {
    }

    public record RoleRequest(String role) {
    }

    public record OwnerRequest(Long ownerId) {
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(service.list());
    }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody CreateUserRequest request) {
        if (request == null) {
            throw com.onebuild.common.ApiException.badRequest("请求体不能为空");
        }
        return ApiResponse.ok(service.create(request.username(), request.password(),
                request.role(), request.ownerId()));
    }

    @PutMapping("/{id}/password")
    public ApiResponse<Map<String, Object>> resetPassword(@PathVariable Long id,
                                                          @RequestBody ResetPasswordRequest request) {
        String newPassword = request == null ? null
                : (request.newPassword() != null ? request.newPassword() : request.password());
        return ApiResponse.ok(service.resetPassword(id, newPassword));
    }

    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> setEnabled(@PathVariable Long id,
                                                       @RequestBody EnabledRequest request) {
        return ApiResponse.ok(service.setEnabled(id, request == null ? null : request.enabled()));
    }

    @PutMapping("/{id}/role")
    public ApiResponse<Map<String, Object>> changeRole(@PathVariable Long id,
                                                       @RequestBody RoleRequest request) {
        return ApiResponse.ok(service.changeRole(id, request == null ? null : request.role()));
    }

    @PutMapping("/{id}/owner")
    public ApiResponse<Map<String, Object>> assignOwner(@PathVariable Long id,
                                                        @RequestBody OwnerRequest request) {
        return ApiResponse.ok(service.assignOwner(id, request == null ? null : request.ownerId()));
    }
}
