package com.onebuild.ownership;

import com.onebuild.audit.AuditService;
import com.onebuild.cleanup.BranchCleanupPolicy;
import com.onebuild.cleanup.BranchCleanupPolicyRepository;
import com.onebuild.common.ApiException;
import com.onebuild.common.OwnerService;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.token.TriggerToken;
import com.onebuild.token.TriggerTokenFormat;
import com.onebuild.token.TriggerTokenRepository;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStep;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 资源归属移交（仅超级管理员）：
 * 项目移交级联 trigger_config/trigger_step/branch_cleanup_policy/project_verify_config 及绑定规则；
 * 凭证/环境移交前校验跨归属引用，避免普通管理员项目引用非本人资源。
 */
@Service
public class OwnershipService {

    private final OwnerService ownerService;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final CredentialRepository credentialRepository;
    private final TriggerConfigRepository configRepository;
    private final TriggerStepRepository stepRepository;
    private final BranchCleanupPolicyRepository cleanupPolicyRepository;
    private final TriggerRuleRepository ruleRepository;
    private final TriggerTokenRepository tokenRepository;
    private final JdbcTemplate jdbcTemplate;
    private final AuditService auditService;

    public OwnershipService(OwnerService ownerService, ProjectRepository projectRepository,
                            EnvironmentRepository environmentRepository,
                            CredentialRepository credentialRepository,
                            TriggerConfigRepository configRepository,
                            TriggerStepRepository stepRepository,
                            BranchCleanupPolicyRepository cleanupPolicyRepository,
                            TriggerRuleRepository ruleRepository,
                            TriggerTokenRepository tokenRepository,
                            JdbcTemplate jdbcTemplate,
                            AuditService auditService) {
        this.ownerService = ownerService;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.credentialRepository = credentialRepository;
        this.configRepository = configRepository;
        this.stepRepository = stepRepository;
        this.cleanupPolicyRepository = cleanupPolicyRepository;
        this.ruleRepository = ruleRepository;
        this.tokenRepository = tokenRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.auditService = auditService;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> transfer(String rawResourceType, Long resourceId, Long targetOwnerId) {
        ownerService.requireSuperAdmin("仅超级管理员可移交资源归属");
        if (resourceId == null) {
            throw ApiException.badRequest("resourceId 不能为空");
        }
        String type = rawResourceType == null ? "" : rawResourceType.trim().toUpperCase();
        long target = targetOwnerId == null ? OwnerService.SYSTEM_OWNER_ID : targetOwnerId;
        ownerService.requireAssignableAdmin(target);
        return switch (type) {
            case "PROJECT" -> transferProject(resourceId, target);
            case "ENVIRONMENT" -> transferEnvironment(resourceId, target);
            case "CREDENTIAL" -> transferCredential(resourceId, target);
            case "TRIGGER_RULE" -> transferRule(resourceId, target);
            case "TRIGGER_TOKEN" -> transferToken(resourceId, target);
            default -> throw ApiException.badRequest("不支持的资源类型: " + rawResourceType);
        };
    }

    private Map<String, Object> transferProject(Long id, long target) {
        Project project = projectRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("项目不存在"));
        long from = normalize(project.getOwnerId());
        if (from == target) {
            return result("PROJECT", id, from, target);
        }
        java.util.Set<Long> cascadeEnvironmentIds = new java.util.LinkedHashSet<>();
        if (target != OwnerService.SYSTEM_OWNER_ID) {
            for (TriggerConfig config : configRepository
                    .findByProjectIdAndDeleteBatchIdOrderByIdAsc(id, 0L)) {
                cascadeEnvironmentIds.add(config.getEnvironmentId());
            }
            for (TriggerRule rule : ruleRepository.findByProjectId(id)) {
                cascadeEnvironmentIds.add(rule.getEnvironmentId());
            }
            if (project.getCredentialId() != null) {
                Credential credential = credentialRepository.findById(project.getCredentialId()).orElse(null);
                if (credential != null) {
                    long owner = normalize(credential.getOwnerId());
                    if (owner == 0L || (owner != target && owner != from)) {
                        throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                                "项目引用的凭证不归属目标管理员，请先移交凭证", null);
                    }
                    if (owner == from) {
                        ensureCredentialNotSharedOutsideProject(credential.getId(), project.getId(), from, target,
                                cascadeEnvironmentIds);
                    }
                }
            }
            for (Long envId : cascadeEnvironmentIds) {
                Environment environment = environmentRepository.findById(envId).orElse(null);
                if (environment == null) {
                    continue;
                }
                long owner = normalize(environment.getOwnerId());
                if (owner == 0L || (owner != target && owner != from)) {
                    throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                            "项目引用的环境不归属目标管理员，请先移交环境", null);
                }
                if (owner == from) {
                    ensureEnvironmentNotSharedOutsideProject(environment.getId(), id, from, target);
                }
            }
        }
        LocalDateTime now = LocalDateTime.now();
        project.setOwnerId(target);
        project.setUpdatedAt(now);
        projectRepository.save(project);
        // 随项目移交的凭证/环境：仅当归属原管理员且未被其他普通管理员资源引用时一并过户
        StringBuilder cascadeDetail = new StringBuilder();
        java.util.Set<Long> cascadedEnvIds = new java.util.LinkedHashSet<>();
        if (target != OwnerService.SYSTEM_OWNER_ID && project.getCredentialId() != null) {
            Credential cascadedCredential = credentialRepository.findById(project.getCredentialId()).orElse(null);
            if (cascadedCredential != null && normalize(cascadedCredential.getOwnerId()) == from) {
                cascadedCredential.setOwnerId(target);
                cascadedCredential.setUpdatedAt(now);
                credentialRepository.save(cascadedCredential);
                auditTransfer("CREDENTIAL", cascadedCredential.getId(), from, target,
                        "（随项目 #" + id + " 级联移交）");
                cascadeDetail.append("，级联凭证 #").append(cascadedCredential.getId());
            }
        }
        if (target != OwnerService.SYSTEM_OWNER_ID) {
            for (Long envId : cascadeEnvironmentIds) {
                Environment environment = environmentRepository.findById(envId).orElse(null);
                if (environment != null && normalize(environment.getOwnerId()) == from) {
                    environment.setOwnerId(target);
                    environment.setUpdatedAt(now);
                    environmentRepository.save(environment);
                    auditTransfer("ENVIRONMENT", environment.getId(), from, target,
                            "（随项目 #" + id + " 级联移交）");
                    cascadeDetail.append("，级联环境 #").append(environment.getId());
                    cascadedEnvIds.add(environment.getId());
                }
            }
        }
        int tokenCount = cascadeScopeTokens(TriggerTokenFormat.SCOPE_PROJECT, id, target,
                "（随项目 #" + id + " 级联移交）", cascadeDetail);
        for (Long envId : cascadedEnvIds) {
            tokenCount += cascadeScopeTokens(TriggerTokenFormat.SCOPE_ENVIRONMENT, envId, target,
                    "（随项目 #" + id + " 级联环境 #" + envId + " 移交）", cascadeDetail);
        }
        int configCount = 0;
        int stepCount = 0;
        for (TriggerConfig config : configRepository.findByProjectId(id)) {
            config.setOwnerId(target);
            configRepository.save(config);
            configCount++;
            for (TriggerStep step : stepRepository.findByTriggerConfigIdOrderByStepIndexAsc(config.getId())) {
                step.setOwnerId(target);
                stepRepository.save(step);
                stepCount++;
            }
        }
        cleanupPolicyRepository.findByProjectId(id).ifPresent(policy -> {
            policy.setOwnerId(target);
            policy.setUpdatedAt(now);
            cleanupPolicyRepository.save(policy);
        });
        int ruleCount = 0;
        for (TriggerRule rule : ruleRepository.findByProjectId(id)) {
            rule.setOwnerId(target);
            rule.setUpdatedAt(now);
            ruleRepository.save(rule);
            ruleCount++;
        }
        jdbcTemplate.update("update project_verify_config set owner_id = ? where project_id = ?", target, id);
        auditTransfer("PROJECT", id, from, target,
                "；级联配置 " + configCount + "、步骤 " + stepCount + "、规则 " + ruleCount
                        + "、令牌 " + tokenCount + "、清理策略" + cascadeDetail);
        return result("PROJECT", id, from, target);
    }

    /** 同步作用域令牌归属，避免项目/环境移交后遗留跨归属令牌。 */
    private int cascadeScopeTokens(String scopeType, Long scopeId, long target, String extra,
                                   StringBuilder cascadeDetail) {
        int count = 0;
        LocalDateTime now = LocalDateTime.now();
        for (TriggerToken token : tokenRepository.findByScopeTypeAndScopeId(scopeType, scopeId)) {
            long tokenOwner = normalize(token.getOwnerId());
            if (tokenOwner == target) {
                continue;
            }
            token.setOwnerId(target);
            token.setUpdatedAt(now);
            tokenRepository.save(token);
            auditTransfer("TRIGGER_TOKEN", token.getId(), tokenOwner, target, extra);
            cascadeDetail.append("，级联令牌 #").append(token.getId());
            count++;
        }
        return count;
    }

    private void ensureCredentialNotSharedOutsideProject(Long credentialId, Long projectId,
                                                         long sourceOwner, long targetOwner,
                                                         java.util.Set<Long> cascadeEnvironmentIds) {
        for (Project other : projectRepository.findByCredentialIdAndDeletedAtIsNull(credentialId)) {
            if (projectId.equals(other.getId())) {
                continue;
            }
            long owner = normalize(other.getOwnerId());
            if (owner == sourceOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他归属源管理员的项目引用，无法随项目移交", null);
            }
            if (owner != targetOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他普通管理员的项目引用，无法随项目移交", null);
            }
        }
        for (Environment other : environmentRepository.findByTargetCredentialIdAndDeletedAtIsNull(credentialId)) {
            if (cascadeEnvironmentIds != null && cascadeEnvironmentIds.contains(other.getId())) {
                continue;
            }
            long owner = normalize(other.getOwnerId());
            if (owner == sourceOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他归属源管理员的环境引用，无法随项目移交", null);
            }
            if (owner != targetOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他普通管理员的环境引用，无法随项目移交", null);
            }
        }
    }

    private void ensureEnvironmentNotSharedOutsideProject(Long environmentId, Long projectId,
                                                          long sourceOwner, long targetOwner) {
        for (TriggerConfig config : configRepository
                .findByEnvironmentIdAndDeleteBatchIdOrderByIdAsc(environmentId, 0L)) {
            if (projectId.equals(config.getProjectId())) {
                continue;
            }
            Project other = projectRepository.findById(config.getProjectId()).orElse(null);
            long owner = other == null ? 0L : normalize(other.getOwnerId());
            if (owner == sourceOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他归属源管理员的项目配置引用，无法随项目移交", null);
            }
            if (owner != targetOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他普通管理员的项目配置引用，无法随项目移交", null);
            }
        }
        for (TriggerRule rule : ruleRepository.findByEnvironmentId(environmentId)) {
            if (projectId.equals(rule.getProjectId())) {
                continue;
            }
            long owner = normalize(rule.getOwnerId());
            if (owner == sourceOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他归属源管理员的触发规则引用，无法随项目移交", null);
            }
            if (owner != targetOwner) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他普通管理员的触发规则引用，无法随项目移交", null);
            }
        }
    }

    private Map<String, Object> transferEnvironment(Long id, long target) {
        Environment environment = environmentRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("环境不存在"));
        for (TriggerConfig config : configRepository
                .findByEnvironmentIdAndDeleteBatchIdOrderByIdAsc(id, 0L)) {
            Project project = projectRepository.findById(config.getProjectId()).orElse(null);
            long owner = project == null ? 0L : normalize(project.getOwnerId());
            if (owner != target) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他普通管理员的项目配置引用，无法移交", null);
            }
        }
        for (TriggerRule rule : ruleRepository.findByEnvironmentId(id)) {
            long owner = normalize(rule.getOwnerId());
            if (owner != target) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境被其他普通管理员的触发规则引用，无法移交", null);
            }
        }
        long from = normalize(environment.getOwnerId());
        if (from != target) {
            environment.setOwnerId(target);
            environment.setUpdatedAt(LocalDateTime.now());
            environmentRepository.save(environment);
            auditTransfer("ENVIRONMENT", id, from, target);
        }
        StringBuilder cascadeDetail = new StringBuilder();
        cascadeScopeTokens(TriggerTokenFormat.SCOPE_ENVIRONMENT, id, target,
                "（随环境 #" + id + " 级联移交）", cascadeDetail);
        return result("ENVIRONMENT", id, from, target);
    }

    private Map<String, Object> transferCredential(Long id, long target) {
        Credential credential = credentialRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("凭证不存在"));
        for (Project project : projectRepository.findByCredentialIdAndDeletedAtIsNull(id)) {
            long owner = normalize(project.getOwnerId());
            if (owner != target) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他普通管理员的项目引用，无法移交", null);
            }
        }
        for (Environment environment : environmentRepository.findByTargetCredentialIdAndDeletedAtIsNull(id)) {
            long owner = normalize(environment.getOwnerId());
            if (owner != target) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "凭证被其他普通管理员的环境引用，无法移交", null);
            }
        }
        long from = normalize(credential.getOwnerId());
        if (from == target) {
            return result("CREDENTIAL", id, from, target);
        }
        credential.setOwnerId(target);
        credential.setUpdatedAt(LocalDateTime.now());
        credentialRepository.save(credential);
        auditTransfer("CREDENTIAL", id, from, target);
        return result("CREDENTIAL", id, from, target);
    }

    private Map<String, Object> transferRule(Long id, long target) {
        TriggerRule rule = ruleRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("触发规则不存在"));
        long from = normalize(rule.getOwnerId());
        if (from == target) {
            return result("TRIGGER_RULE", id, from, target);
        }
        if (target != OwnerService.SYSTEM_OWNER_ID) {
            Environment environment = environmentRepository.findById(rule.getEnvironmentId()).orElse(null);
            if (environment != null && normalize(environment.getOwnerId()) != target) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "规则绑定的环境不归属目标管理员，请先移交环境", null);
            }
            if (rule.getProjectId() != null) {
                Project project = projectRepository.findById(rule.getProjectId()).orElse(null);
                if (project != null && normalize(project.getOwnerId()) != target) {
                    throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                            "规则绑定的项目不归属目标管理员，请先移交项目", null);
                }
            }
        }
        rule.setOwnerId(target);
        rule.setUpdatedAt(LocalDateTime.now());
        ruleRepository.save(rule);
        auditTransfer("TRIGGER_RULE", id, from, target);
        return result("TRIGGER_RULE", id, from, target);
    }

    private Map<String, Object> transferToken(Long id, long target) {
        TriggerToken token = tokenRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("触发令牌不存在"));
        if ("GLOBAL".equals(token.getScopeType()) && target != OwnerService.SYSTEM_OWNER_ID) {
            throw ApiException.badRequest("全局令牌仅可归属超管/系统");
        }
        if (TriggerTokenFormat.SCOPE_PROJECT.equals(token.getScopeType())) {
            Project scoped = token.getScopeId() == null ? null
                    : projectRepository.findById(token.getScopeId()).orElse(null);
            long scopedOwner = scoped == null ? -1L : normalize(scoped.getOwnerId());
            if (scoped == null || (target != OwnerService.SYSTEM_OWNER_ID && scopedOwner != target)) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "项目令牌绑定项目不存在或不归属目标管理员，请先移交项目", null);
            }
        } else if (TriggerTokenFormat.SCOPE_ENVIRONMENT.equals(token.getScopeType())) {
            Environment scoped = token.getScopeId() == null ? null
                    : environmentRepository.findById(token.getScopeId()).orElse(null);
            long scopedOwner = scoped == null ? -1L : normalize(scoped.getOwnerId());
            if (scoped == null || (target != OwnerService.SYSTEM_OWNER_ID && scopedOwner != target)) {
                throw ApiException.conflict("OWNER_REFERENCE_CONFLICT",
                        "环境令牌绑定环境不存在或不归属目标管理员，请先移交环境", null);
            }
        }
        long from = normalize(token.getOwnerId());
        if (from == target) {
            return result("TRIGGER_TOKEN", id, from, target);
        }
        token.setOwnerId(target);
        token.setUpdatedAt(LocalDateTime.now());
        tokenRepository.save(token);
        auditTransfer("TRIGGER_TOKEN", id, from, target);
        return result("TRIGGER_TOKEN", id, from, target);
    }

    private void auditTransfer(String type, Long id, long from, long target) {
        auditTransfer(type, id, from, target, "");
    }

    private void auditTransfer(String type, Long id, long from, long target, String extra) {
        auditService.record("TRANSFER", type, String.valueOf(id),
                "移交资源归属：" + type + " #" + id + "，"
                        + ownerService.ownerName(from) + " → " + ownerService.ownerName(target)
                        + (extra == null ? "" : extra));
    }

    private Map<String, Object> result(String type, Long id, long from, long target) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("resourceType", type);
        map.put("resourceId", id);
        map.put("fromOwnerId", from);
        map.put("fromOwnerName", ownerService.ownerName(from));
        map.put("ownerId", target);
        map.put("ownerName", ownerService.ownerName(target));
        return map;
    }

    private static long normalize(Long ownerId) {
        return ownerId == null ? OwnerService.SYSTEM_OWNER_ID : ownerId;
    }
}
