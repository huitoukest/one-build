package com.onebuild.triggerrule;

import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.Masking;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PageResult;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 触发历史写入与查询。 */
@Service
public class TriggerHistoryService {

    private static final DateTimeFormatter SPACE_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_SIZE = 100;

    private final TriggerHistoryRepository repository;
    private final SnowflakeIdGenerator idGenerator;
    private final OwnerService ownerService;
    private final ProjectRepository projectRepository;
    private final TriggerRuleRepository ruleRepository;

    public TriggerHistoryService(TriggerHistoryRepository repository, SnowflakeIdGenerator idGenerator,
                                 OwnerService ownerService, ProjectRepository projectRepository,
                                 TriggerRuleRepository ruleRepository) {
        this.repository = repository;
        this.idGenerator = idGenerator;
        this.ownerService = ownerService;
        this.projectRepository = projectRepository;
        this.ruleRepository = ruleRepository;
    }

    public TriggerHistory record(TriggerRule rule, Long projectId, Long environmentId, String source,
                                 String eventType, String eventSummary, String deliveryId, String result,
                                 String errorMsg, Long taskId, String actor) {
        TriggerHistory history = new TriggerHistory();
        history.setId(idGenerator.nextId());
        if (rule != null) {
            history.setRuleId(rule.getId());
            history.setRuleName(rule.getName());
        }
        history.setProjectId(projectId);
        history.setEnvironmentId(environmentId);
        history.setSource(limit(source, 16));
        history.setEventType(limit(eventType, 16));
        history.setEventSummary(limit(Masking.mask(eventSummary), 1024));
        history.setDeliveryId(limit(deliveryId, 128));
        history.setResult(limit(result, 32));
        history.setErrorMsg(limit(Masking.mask(errorMsg), 1024));
        history.setTaskId(taskId);
        history.setActor(limit(actor, 128));
        history.setCreatedAt(LocalDateTime.now());
        return repository.save(history);
    }

    public PageResult<Map<String, Object>> list(Long ruleId, String source, String eventType, String result,
                                                String keyword, String from, String to, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, MAX_SIZE);
        LocalDateTime fromTime = parseTime(from, false);
        LocalDateTime toTime = parseTime(to, true);
        Set<Long> visibleProjectIds = null;
        Set<Long> visibleRuleIds = null;
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            Long ownerId = ownerService.currentUserId();
            if (ownerId == null) {
                return new PageResult<>(0L, safePage, safeSize, List.of());
            }
            visibleProjectIds = projectRepository.findByDeletedAtIsNullAndOwnerId(ownerId).stream()
                    .map(Project::getId).collect(Collectors.toSet());
            visibleRuleIds = ruleRepository.findAllByOrderByIdDesc().stream()
                    .filter(r -> ownerService.canManageOwned(r.getOwnerId()))
                    .map(TriggerRule::getId).collect(Collectors.toSet());
        }
        Set<Long> projectIds = visibleProjectIds;
        Set<Long> ruleIds = visibleRuleIds;
        Specification<TriggerHistory> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (projectIds != null || ruleIds != null) {
                List<Predicate> scope = new ArrayList<>();
                if (projectIds != null && !projectIds.isEmpty()) {
                    scope.add(root.get("projectId").in(projectIds));
                }
                if (ruleIds != null && !ruleIds.isEmpty()) {
                    // 未绑定项目/未解析项目的规则历史按规则归属可见；绑定项目的历史按项目归属过滤
                    scope.add(cb.and(cb.isNull(root.get("projectId")),
                            root.get("ruleId").in(ruleIds)));
                }
                predicates.add(scope.isEmpty() ? cb.disjunction() : cb.or(scope.toArray(new Predicate[0])));
            }
            if (ruleId != null) {
                predicates.add(cb.equal(root.get("ruleId"), ruleId));
            }
            if (hasText(source)) {
                predicates.add(cb.equal(root.get("source"), source.trim().toUpperCase()));
            }
            if (hasText(eventType)) {
                predicates.add(cb.equal(root.get("eventType"), eventType.trim().toUpperCase()));
            }
            if (hasText(result)) {
                predicates.add(cb.equal(root.get("result"), result.trim().toUpperCase()));
            }
            if (hasText(keyword)) {
                String pattern = "%" + escapeLike(keyword.trim().toLowerCase()) + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("ruleName")), pattern, '\\'),
                        cb.like(cb.lower(root.get("eventSummary")), pattern, '\\'),
                        cb.like(cb.lower(root.get("errorMsg")), pattern, '\\'),
                        cb.like(cb.lower(root.get("actor")), pattern, '\\'),
                        cb.like(cb.lower(root.get("deliveryId")), pattern, '\\')));
            }
            if (fromTime != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), fromTime));
            }
            if (toTime != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), toTime));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<TriggerHistory> found = repository.findAll(spec, PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))));
        List<Map<String, Object>> items = found.getContent().stream().map(this::view).toList();
        return new PageResult<>(found.getTotalElements(), safePage, safeSize, items);
    }

    public Map<String, Object> view(TriggerHistory history) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", String.valueOf(history.getId()));
        map.put("ruleId", history.getRuleId() == null ? null : String.valueOf(history.getRuleId()));
        map.put("ruleName", history.getRuleName());
        map.put("projectId", history.getProjectId());
        map.put("environmentId", history.getEnvironmentId());
        map.put("source", history.getSource());
        map.put("eventType", history.getEventType());
        map.put("eventSummary", history.getEventSummary());
        map.put("deliveryId", history.getDeliveryId());
        map.put("result", history.getResult());
        map.put("errorMsg", history.getErrorMsg());
        map.put("taskId", history.getTaskId());
        map.put("actor", history.getActor());
        map.put("createdAt", history.getCreatedAt());
        return map;
    }

    private static LocalDateTime parseTime(String raw, boolean endOfDay) {
        if (!hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        try {
            if (value.length() == 10) {
                LocalDate date = LocalDate.parse(value);
                return endOfDay ? date.atTime(LocalTime.MAX) : date.atStartOfDay();
            }
            String normalized = value.replace('T', ' ');
            if (normalized.length() == 16) {
                normalized = normalized + ":00";
            }
            return LocalDateTime.parse(normalized, SPACE_DATE_TIME);
        } catch (Exception e) {
            throw ApiException.badRequest("时间格式应为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss");
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String limit(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
