package com.onebuild.ownership;

import com.onebuild.common.ApiException;
import com.onebuild.common.ApiResponse;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 资源归属移交接口（仅 SUPER_ADMIN；安全规则见 SecurityConfig）。 */
@RestController
@RequestMapping("/api/ownership")
public class OwnershipController {

    private final OwnershipService service;

    public OwnershipController(OwnershipService service) {
        this.service = service;
    }

    public record TransferRequest(String resourceType, Long resourceId, Long ownerId) {
    }

    @PutMapping("/transfer")
    public ApiResponse<Map<String, Object>> transfer(@RequestBody(required = false) TransferRequest request) {
        if (request == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        return ApiResponse.ok(service.transfer(request.resourceType(), request.resourceId(), request.ownerId()));
    }
}
