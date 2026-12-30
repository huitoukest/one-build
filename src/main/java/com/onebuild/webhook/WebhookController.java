package com.onebuild.webhook;

import com.onebuild.common.ApiException;
import com.onebuild.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Git 平台/通用 Webhook 入站 + SVN post-commit hook（匿名放行 + 平台验签/令牌校验，CSRF 豁免）。 */
@RestController
@RequestMapping("/api/webhooks")
public class WebhookController {

    private final WebhookService service;
    private final SvnTriggerService svnTriggerService;

    public WebhookController(WebhookService service, SvnTriggerService svnTriggerService) {
        this.service = service;
        this.svnTriggerService = svnTriggerService;
    }

    @PostMapping("/{provider}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> webhook(@PathVariable String provider,
                                                                   HttpServletRequest request,
                                                                   @RequestBody(required = false) String body) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, request.getHeader(name));
        }
        Map<String, Object> result;
        if ("svn".equalsIgnoreCase(provider)) {
            if (svnTriggerService == null) {
                throw ApiException.notFound("不支持的 Webhook 平台");
            }
            result = svnTriggerService.handleHook(headers, body);
        } else {
            result = service.handle(provider, headers, body);
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(result));
    }
}
