package com.onebuild.config;

import com.onebuild.auth.AppUserRepository;
import com.onebuild.auth.SessionVersionFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        // 新密码一律 bcrypt；校验兼容既有 md5$salt$hash（登录成功后惰性升级）
        return new com.onebuild.auth.OneBuildPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(UserDetailsService userDetailsService,
                                                       PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                    AppUserRepository userRepository) throws Exception {
        CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
        http.csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(requestHandler)
                // 外部入站触发：Webhook 与 Bearer 开放 API 无浏览器 CSRF，使用平台验签/令牌鉴权
                .ignoringRequestMatchers("/api/webhooks/**", "/api/open/trigger"));
        http.authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/auth/login", "/api/auth/csrf", "/api/health",
                        "/api/webhooks/**", "/api/open/trigger",
                        "/", "/login.html", "/index.html", "/tasks.html", "/admin.html",
                        "/steps.html", "/environments.html", "/credentials.html", "/settings.html",
                        "/audit.html", "/users.html", "/triggers.html",
                        "/css/**", "/js/**", "/vendor/**", "/favicon.ico", "/error").permitAll()
                // 审计查询、清理策略/执行、强制取消：SUPER_ADMIN 全量；ADMIN 由服务层按归属过滤
                .requestMatchers("/api/audit-logs", "/api/audit-logs/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/projects/*/cleanup-policy", "/api/projects/*/cleanup/run")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/tasks/*/force-cancel")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/trigger-rules", "/api/trigger-rules/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/trigger-histories", "/api/trigger-histories/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/trigger-tokens", "/api/trigger-tokens/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                // 超管专属：角色调整、用户归属分配/移交、资源归属移交（必须先于 /api/users/** 匹配）
                .requestMatchers(HttpMethod.PUT, "/api/users/*/role", "/api/users/*/owner")
                .hasRole("SUPER_ADMIN")
                .requestMatchers("/api/ownership", "/api/ownership/**").hasRole("SUPER_ADMIN")
                // 用户管理 / 配置管理：SUPER_ADMIN 全量；ADMIN 由服务层按归属过滤
                .requestMatchers("/api/users", "/api/users/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/credentials", "/api/credentials/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/environments", "/api/environments/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/trigger-configs", "/api/trigger-configs/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers("/api/merge-tasks").hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/projects", "/api/projects/validate",
                        "/api/projects/*/restore").hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/projects/*", "/api/projects/*/enabled")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/projects/**")
                .hasAnyRole("SUPER_ADMIN", "ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/projects/recycle",
                        "/api/projects/*/workspace-tree").hasAnyRole("SUPER_ADMIN", "ADMIN")
                .anyRequest().authenticated());
        http.formLogin(form -> form.disable());
        http.httpBasic(basic -> basic.disable());
        http.logout(logout -> logout.disable());
        http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED));
        http.exceptionHandling(ex -> ex
                .authenticationEntryPoint((request, response, e) -> {
                    response.setStatus(401);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":401,\"message\":\"未登录\",\"data\":null}");
                })
                .accessDeniedHandler((request, response, e) -> {
                    response.setStatus(403);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":403,\"message\":\"无权限\",\"data\":null}");
                }));
        http.addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class);
        http.addFilterBefore(new SessionVersionFilter(userRepository), AuthorizationFilter.class);
        return http.build();
    }
}
