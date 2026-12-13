package com.onebuild.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 会话版本校验：已认证的 {@code /api/**} 请求，若 session 携带版本且 DB 行存在，则版本必须一致。
 *
 * <p>无 DB 行（配置口令回退）或无版本属性（测试直注上下文）时跳过，避免降级后全部 401。
 */
public class SessionVersionFilter extends OncePerRequestFilter {

    public static final String SESSION_VERSION_ATTRIBUTE = "OB_SESSION_VERSION";

    private final AppUserRepository repository;

    public SessionVersionFilter(AppUserRepository repository) {
        this.repository = repository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (request.getRequestURI().startsWith("/api/") && authenticated(authentication)) {
            HttpSession session = request.getSession(false);
            Object version = session == null ? null : session.getAttribute(SESSION_VERSION_ATTRIBUTE);
            if (version != null) {
                AppUser user = repository.findByUsername(authentication.getName()).orElse(null);
                if (user != null && !version.equals(user.getSessionVersion())) {
                    session.invalidate();
                    SecurityContextHolder.clearContext();
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":401,\"message\":\"会话已失效，请重新登录\",\"data\":null}");
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    private boolean authenticated(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && !"anonymousUser".equals(authentication.getPrincipal());
    }
}
