package com.onebuild.audit;

import com.onebuild.common.ApiException;
import com.onebuild.common.ApiResponse;
import com.onebuild.common.PageResult;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计日志查询（仅 ADMIN，安全规则见 SecurityConfig）。
 */
@RestController
@RequestMapping("/api/audit-logs")
public class AuditController {

    private static final DateTimeFormatter DATE_TIME_SPACE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_SIZE = 100;

    private final AuditLogRepository repository;

    public AuditController(AuditLogRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public ApiResponse<PageResult<Map<String, Object>>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, MAX_SIZE);
        LocalDateTime fromTime = parseTime(from, false);
        LocalDateTime toTime = parseTime(to, true);

        Specification<AuditLog> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (hasText(action)) {
                predicates.add(cb.equal(root.get("action"), action.trim()));
            }
            if (hasText(targetType)) {
                predicates.add(cb.equal(root.get("targetType"), targetType.trim()));
            }
            if (hasText(keyword)) {
                String pattern = "%" + escapeLike(keyword.trim().toLowerCase()) + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("actor")), pattern, '\\'),
                        cb.like(cb.lower(root.get("detail")), pattern, '\\'),
                        cb.like(cb.lower(root.get("targetId")), pattern, '\\')));
            }
            if (fromTime != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), fromTime));
            }
            if (toTime != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), toTime));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        Page<AuditLog> result = repository.findAll(spec, PageRequest.of(
                safePage, safeSize, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))));
        List<Map<String, Object>> items = result.getContent().stream().map(this::view).toList();
        return ApiResponse.ok(new PageResult<>(result.getTotalElements(), safePage, safeSize, items));
    }

    private Map<String, Object> view(AuditLog entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entry.getId());
        map.put("actor", entry.getActor());
        map.put("action", entry.getAction());
        map.put("targetType", entry.getTargetType());
        map.put("targetId", entry.getTargetId());
        map.put("detail", entry.getDetail());
        map.put("ip", entry.getIp());
        map.put("createdAt", entry.getCreatedAt());
        return map;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** 兼容 ISO、{@code yyyy-MM-dd HH:mm:ss} 与仅日期；失败抛 400。 */
    private static LocalDateTime parseTime(String value, boolean endOfDay) {
        if (!hasText(value)) {
            return null;
        }
        String text = value.trim();
        try {
            return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (Exception ignored) {
        }
        try {
            return LocalDateTime.parse(text, DATE_TIME_SPACE);
        } catch (Exception ignored) {
        }
        try {
            LocalDate date = LocalDate.parse(text);
            return endOfDay ? date.atTime(LocalTime.MAX) : date.atStartOfDay();
        } catch (Exception e) {
            throw ApiException.badRequest("时间格式无效，应为 ISO、yyyy-MM-dd HH:mm:ss 或 yyyy-MM-dd: " + value);
        }
    }
}
