package com.onebuild.auth;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.ApiResponse;
import com.onebuild.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    /** 会话超时固定为 8 小时（需求文档 §9），设置页展示实际值。 */
    private static final int SESSION_TIMEOUT_MINUTES = 8 * 60;

    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository securityContextRepository;
    private final LoginFailLimiter limiter;
    private final AppUserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final AppProperties props;

    public AuthController(AuthenticationManager authenticationManager,
                          SecurityContextRepository securityContextRepository,
                          LoginFailLimiter limiter,
                          AppUserRepository userRepository,
                          PasswordEncoder passwordEncoder,
                          AuditService auditService,
                          AppProperties props) {
        this.authenticationManager = authenticationManager;
        this.securityContextRepository = securityContextRepository;
        this.limiter = limiter;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.props = props;
    }

    public record LoginRequest(String username, String password) {
    }

    public record PasswordRequest(String oldPassword, String newPassword) {
    }

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody LoginRequest body,
                                                  HttpServletRequest request,
                                                  HttpServletResponse response) {
        if (body == null || body.username() == null || body.username().isBlank()
                || body.password() == null) {
            throw ApiException.badRequest("用户名和密码不能为空");
        }
        String key = request.getRemoteAddr() + ":" + body.username();
        if (limiter.isLocked(key)) {
            throw new ApiException(429, "LOGIN_LOCKED", "登录失败次数过多，请稍后再试");
        }
        try {
            Authentication authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(body.username(), body.password()));
            request.getSession(true);
            request.changeSessionId();
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authentication);
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            userRepository.findByUsername(authentication.getName()).ifPresent(user -> {
                // 旧 md5 等在成功登录后惰性升级为 bcrypt（新写入一律 bcrypt），session_version 不变
                if (user.getPasswordHash() != null
                        && !user.getPasswordHash().startsWith("$2")) {
                    try {
                        user.setPasswordHash(passwordEncoder.encode(body.password()));
                        user.setUpdatedAt(LocalDateTime.now());
                        userRepository.save(user);
                    } catch (Exception upgradeError) {
                        // 升级写库失败不阻断本次正确口令登录，下次登录成功后重试
                        log.warn("旧口令 hash 惰性升级失败，不影响本次登录: user={}", user.getUsername());
                    }
                }
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.setAttribute(SessionVersionFilter.SESSION_VERSION_ATTRIBUTE,
                            user.getSessionVersion() == null ? 0 : user.getSessionVersion());
                }
            });
            limiter.recordSuccess(key);
            return ApiResponse.ok(me(authentication));
        } catch (Exception e) {
            limiter.recordFailure(key);
            throw new ApiException(401, "BAD_CREDENTIALS", "用户名或密码错误");
        }
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        new SecurityContextLogoutHandler().logout(request, response,
                SecurityContextHolder.getContext().getAuthentication());
        return ApiResponse.ok();
    }

    /**
     * 修改当前登录用户密码：校验原密码 → bcrypt 新密码 → session_version++ → 当前会话失效。
     */
    @PostMapping("/password")
    public ApiResponse<Void> changePassword(@RequestBody PasswordRequest body,
                                            HttpServletRequest request) {
        if (body == null || body.newPassword() == null || body.newPassword().isBlank()
                || body.newPassword().length() < 8) {
            throw ApiException.badRequest("新密码不能为空且长度不能少于 8 位");
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getPrincipal())) {
            throw ApiException.unauthorized("未登录");
        }
        String username = authentication.getName();
        LocalDateTime now = LocalDateTime.now();
        AppUser user = userRepository.findByUsername(username).orElse(null);
        if (user != null) {
            if (body.oldPassword() == null
                    || !passwordEncoder.matches(body.oldPassword(), user.getPasswordHash())) {
                throw new ApiException(401, "BAD_CREDENTIALS", "原密码错误");
            }
            user.setPasswordHash(passwordEncoder.encode(body.newPassword()));
            user.setSessionVersion((user.getSessionVersion() == null ? 0 : user.getSessionVersion()) + 1);
            user.setUpdatedAt(now);
            userRepository.save(user);
            auditService.recordAs(username, "UPDATE", "USER", String.valueOf(user.getId()),
                    "修改本人密码（bcrypt）");
        } else {
            if (body.oldPassword() == null
                    || !body.oldPassword().equals(props.getAdmin().getPassword())) {
                throw new ApiException(401, "BAD_CREDENTIALS", "原密码错误");
            }
            AppUser created = new AppUser();
            created.setUsername(username);
            created.setPasswordHash(passwordEncoder.encode(body.newPassword()));
            created.setRole("ADMIN");
            created.setEnabled(true);
            created.setSessionVersion(1);
            created.setCreatedBy(0L);
            created.setCreatedAt(now);
            created.setUpdatedAt(now);
            userRepository.save(created);
            auditService.recordAs(username, "UPDATE", "USER", String.valueOf(created.getId()),
                    "修改本人密码并初始化管理员账号（bcrypt）");
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return ApiResponse.ok();
    }

    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getPrincipal())) {
            throw ApiException.unauthorized("未登录");
        }
        return ApiResponse.ok(me(authentication));
    }

    @GetMapping("/csrf")
    public ApiResponse<Map<String, String>> csrf(CsrfToken token) {
        return ApiResponse.ok(Map.of("token", token.getToken(), "headerName", token.getHeaderName()));
    }

    private Map<String, Object> me(Authentication authentication) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("username", authentication.getName());
        result.put("roles", authentication.getAuthorities().stream()
                .map(a -> a.getAuthority()).toList());
        result.put("sessionTimeoutMinutes", SESSION_TIMEOUT_MINUTES);
        return result;
    }
}
