package com.onebuild.webhook;

import com.onebuild.common.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 开放触发 API：仅 Authorization: Bearer <token> 鉴权，ruleId 为雪花 ID 字符串。 */
@RestController
@RequestMapping("/api/open")
public class OpenTriggerController {

    private final OpenTriggerService service;

    public OpenTriggerController(OpenTriggerService service) {
        this.service = service;
    }

    @PostMapping("/trigger")
    public ResponseEntity<ApiResponse<Map<String, Object>>> trigger(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) OpenTriggerService.OpenRequest request) {
        Map<String, Object> data = service.trigger(authorization, request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(data));
    }
}
