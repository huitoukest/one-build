package com.onebuild.token;

import com.onebuild.common.ApiResponse;
import com.onebuild.common.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** 多级触发令牌管理（仅 ADMIN，规则见 SecurityConfig）。 */
@RestController
@RequestMapping("/api/trigger-tokens")
public class TriggerTokenController {

    private static final DateTimeFormatter SPACE_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final TriggerTokenService service;
    private final TriggerTokenSnippetService snippetService;

    public TriggerTokenController(TriggerTokenService service, TriggerTokenSnippetService snippetService) {
        this.service = service;
        this.snippetService = snippetService;
    }

    public record SearchRequest(String keyword, String scopeType, String status, String token,
                                Integer page, Integer size) {
    }

    public record CreateRequest(String name, String scopeType, Long scopeId, List<Long> environmentIds,
                                String expiresAt) {
    }

    @PostMapping("/search")
    public ApiResponse<PageResult<Map<String, Object>>> search(@RequestBody(required = false) SearchRequest request) {
        SearchRequest req = request == null ? new SearchRequest(null, null, null, null, 0, 20) : request;
        return ApiResponse.ok(service.search(req.keyword(), req.scopeType(), req.status(), req.token(),
                req.page() == null ? 0 : req.page(), req.size() == null ? 20 : req.size()));
    }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody CreateRequest request) {
        if (request == null) {
            throw com.onebuild.common.ApiException.badRequest("请求体不能为空");
        }
        LocalDateTime expiresAt = parseTime(request.expiresAt());
        return ApiResponse.ok(service.create(request.name(), request.scopeType(), request.scopeId(),
                request.environmentIds(), expiresAt));
    }

    @GetMapping("/{id}/plaintext")
    public ApiResponse<Map<String, Object>> plaintext(@PathVariable Long id, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.ok(service.plaintext(id));
    }

    /** 「复制为」快捷 curl：按平台返回 Linux 换行命令（仅 ADMIN，不落日志/审计）。 */
    @GetMapping("/{id}/snippets")
    public ApiResponse<Map<String, String>> snippets(@PathVariable Long id,
                                                     @RequestParam(required = false) String origin,
                                                     HttpServletRequest request,
                                                     HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        String safeOrigin = resolveOrigin(origin, request);
        return ApiResponse.ok(snippetService.buildSnippets(id, safeOrigin));
    }

    @PostMapping("/{id}/revoke")
    public ApiResponse<Map<String, Object>> revoke(@PathVariable Long id) {
        return ApiResponse.ok(service.revoke(id));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return ApiResponse.ok();
    }

    private static String resolveOrigin(String origin, HttpServletRequest request) {
        if (origin != null && !origin.isBlank()) {
            try {
                URI uri = URI.create(origin.trim());
                String scheme = uri.getScheme();
                if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                        && uri.getHost() != null && uri.getRawUserInfo() == null
                        && uri.getQuery() == null
                        && (uri.getPath() == null || uri.getPath().isEmpty())) {
                    String normalizedScheme = scheme.toLowerCase();
                    String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
                    return normalizedScheme + "://" + uri.getHost() + port;
                }
            } catch (Exception ignored) {
                // 非法 origin 回退当前请求来源
            }
        }
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    private static LocalDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().replace('T', ' ');
        if (value.length() == 16) {
            value = value + ":00";
        }
        try {
            return LocalDateTime.parse(value, SPACE_DATE_TIME);
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(raw.trim());
            } catch (Exception ex) {
                throw com.onebuild.common.ApiException.badRequest("过期时间格式应为 yyyy-MM-dd HH:mm:ss");
            }
        }
    }
}
