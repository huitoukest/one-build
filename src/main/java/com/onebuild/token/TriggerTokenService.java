package com.onebuild.token;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.PageResult;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 多级入站触发令牌：签发、列表/精确搜索、查看明文、吊销/删除、Bearer/优先级认证。 */
@Service
public class TriggerTokenService {

    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_PAGE_SIZE = 100;

    private final TriggerTokenRepository repository;
    private final CryptoService cryptoService;
    private final OwnerService ownerService;
    private final AuditService auditService;
    private final SnowflakeIdGenerator idGenerator;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;

    public TriggerTokenService(TriggerTokenRepository repository, CryptoService cryptoService,
                               OwnerService ownerService, AuditService auditService,
                               SnowflakeIdGenerator idGenerator, ProjectRepository projectRepository,
                               EnvironmentRepository environmentRepository) {
        this.repository = repository;
        this.cryptoService = cryptoService;
        this.ownerService = ownerService;
        this.auditService = auditService;
        this.idGenerator = idGenerator;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
    }

    public Map<String, Object> create(String rawName, String rawScopeType, Long scopeId,
                                      LocalDateTime expiresAt) {
        return create(rawName, rawScopeType, scopeId, null, expiresAt);
    }

    /**
     * 签发令牌。PROJECT 作用域可传 environmentIds 限定可用环境；空/ null 表示该项目全部环境可用。
     */
    public Map<String, Object> create(String rawName, String rawScopeType, Long scopeId,
                                      List<Long> environmentIds, LocalDateTime expiresAt) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            throw ApiException.badRequest("令牌名称必填且不超过 " + MAX_NAME_LENGTH + " 字符");
        }
        String scopeType = TriggerTokenFormat.normalizeScope(rawScopeType);
        Long normalizedScopeId = validateScope(scopeType, scopeId);
        List<Long> normalizedEnvIds = validateProjectEnvironments(scopeType, environmentIds);
        if (expiresAt != null && !expiresAt.isAfter(LocalDateTime.now())) {
            throw ApiException.badRequest("过期时间必须晚于当前时间");
        }
        String raw = generateUniqueRaw(scopeType);
        LocalDateTime now = LocalDateTime.now();
        TriggerToken token = new TriggerToken();
        token.setId(idGenerator.nextId());
        token.setName(name);
        token.setScopeType(scopeType);
        token.setScopeId(normalizedScopeId);
        token.setEnvironmentIds(joinEnvironmentIds(normalizedEnvIds));
        token.setTokenHash(TriggerTokenFormat.hash(raw));
        token.setTokenCipher(cryptoService.encrypt(raw));
        token.setExpiresAt(expiresAt);
        token.setOwnerId(ownerService.currentOwnerId());
        token.setCreatedBy(CurrentUser.username());
        token.setCreatedAt(now);
        token.setUpdatedAt(now);
        TriggerToken saved = repository.save(token);
        String envDetail = normalizedEnvIds.isEmpty() ? "" : "，限定环境 " + normalizedEnvIds.size() + " 个";
        auditService.record("CREATE", "TOKEN", String.valueOf(saved.getId()),
                "创建触发令牌 " + saved.getName() + "（" + scopeType + envDetail + "）");
        Map<String, Object> view = view(saved);
        view.put("token", raw);
        return view;
    }

    public PageResult<Map<String, Object>> search(String keyword, String scopeType, String status,
                                                  String tokenValue, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        List<TriggerToken> all = repository.findAllByOrderByCreatedAtDescIdDesc();
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            all = all.stream().filter(t -> ownerService.canManageOwned(t.getOwnerId())).toList();
        }
        if (tokenValue != null && !tokenValue.isBlank()) {
            String hash = TriggerTokenFormat.hash(tokenValue.trim());
            all = all.stream().filter(t -> hash.equals(t.getTokenHash())).toList();
        }
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        String scopeFilter = scopeType == null ? "" : scopeType.trim().toUpperCase();
        String statusFilter = status == null ? "" : status.trim().toUpperCase();
        LocalDateTime now = LocalDateTime.now();
        List<TriggerToken> filtered = new ArrayList<>();
        for (TriggerToken token : all) {
            if (!scopeFilter.isEmpty() && !scopeFilter.equals(token.getScopeType())) {
                continue;
            }
            if (!statusFilter.isEmpty() && !statusFilter.equals(statusOf(token, now))) {
                continue;
            }
            if (!kw.isEmpty()) {
                String haystack = (token.getName() + " " + token.getScopeType() + " "
                        + scopeLabel(token) + " " + TriggerTokenFormat.prefixOf(token.getScopeType()))
                        .toLowerCase();
                if (!haystack.contains(kw)) {
                    continue;
                }
            }
            filtered.add(token);
        }
        long total = filtered.size();
        int from = Math.min(filtered.size(), safePage * safeSize);
        int to = Math.min(filtered.size(), from + safeSize);
        List<Map<String, Object>> items = filtered.subList(from, to).stream().map(this::view).toList();
        return new PageResult<>(total, safePage, safeSize, items);
    }

    public Map<String, Object> plaintext(Long id) {
        TriggerToken token = requireToken(id);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", String.valueOf(token.getId()));
        map.put("token", decrypt(token));
        return map;
    }

    public Map<String, Object> revoke(Long id) {
        TriggerToken token = requireToken(id);
        if (token.getRevokedAt() == null) {
            token.setRevokedAt(LocalDateTime.now());
            token.setUpdatedAt(LocalDateTime.now());
            repository.save(token);
            auditService.record("UPDATE", "TOKEN", String.valueOf(token.getId()),
                    "吊销触发令牌 " + token.getName());
        }
        return view(token);
    }

    public void delete(Long id) {
        TriggerToken token = requireToken(id);
        repository.delete(token);
        auditService.record("DELETE", "TOKEN", String.valueOf(token.getId()),
                "删除触发令牌 " + token.getName());
    }

    /** 解析 Authorization: Bearer 头；缺失/非法/未知 401，过期/吊销 403。 */
    public TriggerToken authenticateBearer(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            throw ApiException.unauthorized("缺少 Authorization: Bearer 令牌");
        }
        String header = authorization.trim();
        if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw ApiException.unauthorized("仅支持 Authorization: Bearer 令牌");
        }
        String raw = header.substring(7).trim();
        if (!TriggerTokenFormat.isValid(raw)) {
            throw ApiException.unauthorized("令牌格式非法");
        }
        TriggerToken token = repository.findByTokenHash(TriggerTokenFormat.hash(raw)).orElse(null);
        if (token == null) {
            throw ApiException.unauthorized("令牌无效");
        }
        if (token.getRevokedAt() != null) {
            throw ApiException.forbidden("令牌已吊销");
        }
        if (token.getExpiresAt() != null && token.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw ApiException.forbidden("令牌已过期");
        }
        return token;
    }

    /** 给定规则目标（项目+环境）解析最具体有效令牌层级：环境 > 项目 > 全局；同级返回全部有效令牌。 */
    public List<TriggerToken> effectiveTokens(Long projectId, Long environmentId) {
        LocalDateTime now = LocalDateTime.now();
        List<TriggerToken> active = repository.findAll().stream()
                .filter(t -> statusOf(t, now).equals("ACTIVE"))
                .filter(this::ownerConsistent)
                .toList();
        if (environmentId != null) {
            List<TriggerToken> env = active.stream()
                    .filter(t -> TriggerTokenFormat.SCOPE_ENVIRONMENT.equals(t.getScopeType())
                            && environmentId.equals(t.getScopeId()))
                    .toList();
            if (!env.isEmpty()) {
                return env;
            }
        }
        if (projectId != null) {
            List<TriggerToken> project = active.stream()
                    .filter(t -> TriggerTokenFormat.SCOPE_PROJECT.equals(t.getScopeType())
                            && projectId.equals(t.getScopeId())
                            && matchesEnvironment(t, environmentId))
                    .toList();
            if (!project.isEmpty()) {
                return project;
            }
        }
        return active.stream()
                .filter(t -> TriggerTokenFormat.SCOPE_GLOBAL.equals(t.getScopeType()))
                .toList();
    }

    /** 作用域令牌归属一致性：GLOBAL 通过；PROJECT/ENVIRONMENT 仅归属 0 或与资源归属一致才生效。 */
    private boolean ownerConsistent(TriggerToken token) {
        if (token == null || token.getScopeType() == null) {
            return false;
        }
        switch (token.getScopeType()) {
            case TriggerTokenFormat.SCOPE_GLOBAL -> {
                return true;
            }
            case TriggerTokenFormat.SCOPE_PROJECT -> {
                if (token.getScopeId() == null) {
                    return false;
                }
                Project project = projectRepository.findById(token.getScopeId()).orElse(null);
                if (project == null) {
                    return false;
                }
                long resourceOwner = project.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : project.getOwnerId();
                long tokenOwner = token.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : token.getOwnerId();
                return tokenOwner == OwnerService.SYSTEM_OWNER_ID || tokenOwner == resourceOwner;
            }
            case TriggerTokenFormat.SCOPE_ENVIRONMENT -> {
                if (token.getScopeId() == null) {
                    return false;
                }
                Environment environment = environmentRepository.findById(token.getScopeId()).orElse(null);
                if (environment == null) {
                    return false;
                }
                long resourceOwner = environment.getOwnerId() == null
                        ? OwnerService.SYSTEM_OWNER_ID : environment.getOwnerId();
                long tokenOwner = token.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : token.getOwnerId();
                return tokenOwner == OwnerService.SYSTEM_OWNER_ID || tokenOwner == resourceOwner;
            }
            default -> {
                return false;
            }
        }
    }

    public boolean isEffectiveFor(TriggerToken token, Long projectId, Long environmentId) {
        if (token == null || token.getId() == null) {
            return false;
        }
        return effectiveTokens(projectId, environmentId).stream()
                .anyMatch(t -> token.getId().equals(t.getId()));
    }

    public String decrypt(TriggerToken token) {
        return cryptoService.decrypt(token.getTokenCipher());
    }

    public TriggerToken requireToken(Long id) {
        if (id == null) {
            throw ApiException.notFound("令牌不存在");
        }
        TriggerToken token = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("令牌不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(token.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该触发令牌");
        }
        return token;
    }

    private String generateUniqueRaw(String scopeType) {
        for (int i = 0; i < 5; i++) {
            String raw = TriggerTokenFormat.generate(scopeType);
            if (!repository.existsByTokenHash(TriggerTokenFormat.hash(raw))) {
                return raw;
            }
        }
        throw new IllegalStateException("令牌生成唯一性冲突，请重试");
    }

    private List<Long> validateProjectEnvironments(String scopeType, List<Long> environmentIds) {
        List<Long> ids = normalizeIds(environmentIds);
        if (ids.isEmpty()) {
            return ids;
        }
        if (!TriggerTokenFormat.SCOPE_PROJECT.equals(scopeType)) {
            throw ApiException.badRequest("仅项目令牌可限定环境");
        }
        for (Long id : ids) {
            Environment environment = environmentRepository.findByIdAndDeletedAtIsNull(id)
                    .orElseThrow(() -> ApiException.badRequest("绑定环境不存在: " + id));
            if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                    && !ownerService.canManageOwned(environment.getOwnerId())) {
                throw ApiException.forbidden("无权限限定该环境: " + id);
            }
        }
        return ids;
    }

    private static boolean matchesEnvironment(TriggerToken token, Long environmentId) {
        List<Long> restricted = parseEnvironmentIds(token.getEnvironmentIds());
        if (restricted.isEmpty()) {
            return true;
        }
        return environmentId != null && restricted.contains(environmentId);
    }

    /** 解析逗号分隔环境 ID；忽略空项与非法项并规范化升序去重。 */
    public static List<Long> parseEnvironmentIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String part : raw.split(",")) {
            if (part == null || part.isBlank()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException ignored) {
                // 忽略非法片段（库中只写入规范化 ID）
            }
        }
        return normalizeIds(ids);
    }

    private static List<Long> normalizeIds(List<Long> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    private static String joinEnvironmentIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }

    private Long validateScope(String scopeType, Long scopeId) {
        if (TriggerTokenFormat.SCOPE_GLOBAL.equals(scopeType)) {
            if (scopeId != null) {
                throw ApiException.badRequest("全局令牌不绑定项目或环境");
            }
            if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
                throw ApiException.forbidden("全局令牌仅超级管理员可创建");
            }
            return null;
        }
        if (scopeId == null) {
            throw ApiException.badRequest("项目/环境令牌必须指定绑定对象");
        }
        if (TriggerTokenFormat.SCOPE_PROJECT.equals(scopeType)) {
            Project project = projectRepository.findById(scopeId)
                    .filter(p -> p.getDeletedAt() == null)
                    .orElseThrow(() -> ApiException.badRequest("绑定项目不存在"));
            if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                    && !ownerService.canManageOwned(project.getOwnerId())) {
                throw ApiException.forbidden("无权限为该项目创建令牌");
            }
            return project.getId();
        }
        Environment environment = environmentRepository.findByIdAndDeletedAtIsNull(scopeId)
                .orElseThrow(() -> ApiException.badRequest("绑定环境不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(environment.getOwnerId())) {
            throw ApiException.forbidden("无权限为该环境创建令牌");
        }
        return environment.getId();
    }

    private String scopeLabel(TriggerToken token) {
        if (TriggerTokenFormat.SCOPE_PROJECT.equals(token.getScopeType()) && token.getScopeId() != null) {
            String base = projectRepository.findById(token.getScopeId())
                    .map(p -> p.getName() + " (#" + p.getId() + ")").orElse("项目 #" + token.getScopeId());
            List<Long> envIds = parseEnvironmentIds(token.getEnvironmentIds());
            if (envIds.isEmpty()) {
                return base;
            }
            List<String> names = envIds.stream()
                    .map(id -> environmentRepository.findByIdAndDeletedAtIsNull(id)
                            .map(Environment::getName).orElse("环境 #" + id))
                    .toList();
            return base + " · 环境：" + String.join("、", names);
        }
        if (TriggerTokenFormat.SCOPE_ENVIRONMENT.equals(token.getScopeType()) && token.getScopeId() != null) {
            return environmentRepository.findById(token.getScopeId())
                    .map(e -> e.getName() + " (#" + e.getId() + ")").orElse("环境 #" + token.getScopeId());
        }
        return "—（全部项目 / 环境）";
    }

    public static String statusOf(TriggerToken token, LocalDateTime now) {
        if (token.getRevokedAt() != null) {
            return "REVOKED";
        }
        if (token.getExpiresAt() != null && token.getExpiresAt().isBefore(now)) {
            return "EXPIRED";
        }
        return "ACTIVE";
    }

    private Map<String, Object> view(TriggerToken token) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", String.valueOf(token.getId()));
        map.put("name", token.getName());
        map.put("scopeType", token.getScopeType());
        map.put("scopeId", token.getScopeId());
        map.put("environmentIds", parseEnvironmentIds(token.getEnvironmentIds()));
        map.put("scopeLabel", scopeLabel(token));
        map.put("tokenPrefix", TriggerTokenFormat.prefixOf(token.getScopeType()));
        map.put("tokenMasked", TriggerTokenFormat.mask(token.getScopeType()));
        map.put("expiresAt", token.getExpiresAt());
        map.put("status", statusOf(token, LocalDateTime.now()));
        map.put("ownerId", token.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : token.getOwnerId());
        map.put("ownerName", ownerService.ownerName(token.getOwnerId()));
        map.put("createdBy", token.getCreatedBy());
        map.put("createdAt", token.getCreatedAt());
        map.put("updatedAt", token.getUpdatedAt());
        map.put("revokedAt", token.getRevokedAt());
        return map;
    }
}
