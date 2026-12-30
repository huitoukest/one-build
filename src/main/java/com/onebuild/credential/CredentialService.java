package com.onebuild.credential;

import com.onebuild.audit.AuditService;
import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import com.onebuild.common.SecretScrubber;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.git.GitService;
import com.onebuild.repo.RepoProvider;
import com.onebuild.repo.RepoProviderRegistry;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class CredentialService {

    private static final Set<String> AUTH_TYPES = Set.of("TOKEN", "SSH_KEY", "USERNAME_PASSWORD");
    private static final int RESULT_MAX = 255;

    private final CredentialRepository repository;
    private final CryptoService cryptoService;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final GitService gitService;
    private final RepoProviderRegistry repoProviders;
    private final AuditService auditService;
    private final OwnerService ownerService;

    /** 兼容既有单测构造：无 GitService（远程测试回退本地校验）。 */
    public CredentialService(CredentialRepository repository, CryptoService cryptoService,
                             ProjectRepository projectRepository,
                             EnvironmentRepository environmentRepository) {
        this(repository, cryptoService, projectRepository, environmentRepository, null, null, null, null);
    }

    public CredentialService(CredentialRepository repository, CryptoService cryptoService,
                             ProjectRepository projectRepository,
                             EnvironmentRepository environmentRepository, GitService gitService) {
        this(repository, cryptoService, projectRepository, environmentRepository, gitService, null, null, null);
    }

    public CredentialService(CredentialRepository repository, CryptoService cryptoService,
                             ProjectRepository projectRepository,
                             EnvironmentRepository environmentRepository, GitService gitService,
                             AuditService auditService, OwnerService ownerService) {
        this(repository, cryptoService, projectRepository, environmentRepository, gitService,
                null, auditService, ownerService);
    }

    @Autowired
    public CredentialService(CredentialRepository repository, CryptoService cryptoService,
                             ProjectRepository projectRepository,
                             EnvironmentRepository environmentRepository, GitService gitService,
                             RepoProviderRegistry repoProviders,
                             AuditService auditService, OwnerService ownerService) {
        this.repository = repository;
        this.cryptoService = cryptoService;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.gitService = gitService;
        this.repoProviders = repoProviders;
        this.auditService = auditService;
        this.ownerService = ownerService;
    }

    public List<Map<String, Object>> list() {
        List<Credential> credentials = repository.findAllByOrderByIdDesc();
        if (ownerService != null && CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()) {
            Long ownerId = ownerService.currentUserId();
            if (ownerId == null) {
                return List.of();
            }
            credentials = credentials.stream()
                    .filter(c -> ownerId.equals(c.getOwnerId() == null
                            ? OwnerService.SYSTEM_OWNER_ID : c.getOwnerId()))
                    .toList();
        }
        return credentials.stream().map(this::view).toList();
    }

    public Map<String, Object> create(String name, String authType, String username, String secret) {
        validate(name, authType);
        if (repository.existsByName(name)) {
            throw ApiException.conflict("NAME_EXISTS", "凭证名称已存在", null);
        }
        Credential credential = new Credential();
        credential.setName(name);
        credential.setAuthType(authType);
        credential.setUsername(username);
        credential.setSecretCipher(cryptoService.encrypt(requireValidSecret(authType, secret)));
        if (ownerService != null) {
            credential.setOwnerId(ownerService.currentOwnerId());
        }
        credential.setCreatedAt(LocalDateTime.now());
        credential.setUpdatedAt(LocalDateTime.now());
        Credential saved = repository.save(credential);
        if (auditService != null) {
            auditService.record("CREATE", "CREDENTIAL", String.valueOf(saved.getId()),
                    "新增凭证 " + saved.getName() + "（" + saved.getAuthType() + "，值已加密）");
        }
        return view(saved);
    }

    public Map<String, Object> update(Long id, String name, String authType, String username, String secret) {
        Credential credential = get(id);
        validate(name, authType);
        if (!credential.getName().equals(name) && repository.existsByName(name)) {
            throw ApiException.conflict("NAME_EXISTS", "凭证名称已存在", null);
        }
        credential.setName(name);
        credential.setAuthType(authType);
        credential.setUsername(username);
        if (secret != null && !secret.isBlank()) {
            credential.setSecretCipher(cryptoService.encrypt(requireValidSecret(authType, secret)));
        }
        credential.setUpdatedAt(LocalDateTime.now());
        Credential saved = repository.save(credential);
        if (auditService != null) {
            auditService.record("UPDATE", "CREDENTIAL", String.valueOf(saved.getId()),
                    "修改凭证 " + saved.getName() + "（" + saved.getAuthType() + "）");
        }
        return view(saved);
    }

    public void delete(Long id) {
        Credential credential = get(id);
        if (projectRepository.countByCredentialId(id) > 0
                || environmentRepository.countByTargetCredentialIdAndDeletedAtIsNull(id) > 0) {
            throw ApiException.conflict("CREDENTIAL_IN_USE", "凭证被项目或环境引用，禁止删除", null);
        }
        repository.deleteById(id);
        if (auditService != null) {
            auditService.record("DELETE", "CREDENTIAL", String.valueOf(id),
                    "删除凭证 " + credential.getName());
        }
    }

    public Credential get(Long id) {
        Credential credential = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("凭证不存在"));
        if (ownerService != null && CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(credential.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该凭证");
        }
        return credential;
    }

    public String decryptSecret(Long id) {
        return cryptoService.decrypt(get(id).getSecretCipher());
    }

    /**
     * 凭证测试（兼容旧签名）：无显式远程上下文时，自动取引用项目，否则本地校验。
     */
    public Map<String, Object> test(Long id) {
        return test(id, null, null);
    }

    /**
     * 凭证测试：有远程上下文则执行真实 git ls-remote；否则回退本地解密/格式校验。
     *
     * <p>成功或失败均回写 last_tested_at / last_test_result（脱敏、截断 255）；
     * 凭证不存在沿用 NOT_FOUND，失败以 message 返回不抛 5xx。
     */
    public Map<String, Object> test(Long id, String repoUrl, String repoType) {
        Credential credential = get(id);
        boolean valid = true;
        String secret = null;
        try {
            secret = decryptSecret(id);
            if ("SSH_KEY".equals(credential.getAuthType())) {
                validateSshKey(secret);
            }
        } catch (Exception e) {
            valid = false;
        }
        List<String> secrets = secret == null ? List.of() : List.of(secret);
        String result;
        if (!valid) {
            result = "凭证失效：测试未通过（凭证不可解密或格式不正确）";
        } else {
            Context context = resolveContext(id, repoUrl, repoType);
            if (context == null || "FILE_PATH".equals(context.type())
                    || (gitService == null && repoProviders == null)) {
                result = localMessage(credential.getAuthType());
            } else if (!compatible(credential.getAuthType(), context.type())) {
                result = "凭证类型与仓库类型不匹配：测试未通过";
            } else {
                try {
                    if ("SVN".equalsIgnoreCase(context.type())) {
                        RepoProvider provider = repoProviders == null ? null
                                : repoProviders.forType(com.onebuild.project.RepoType.SVN);
                        if (provider == null) {
                            result = localMessage(credential.getAuthType());
                        } else {
                            provider.testConnection(context.url(), com.onebuild.project.RepoType.SVN, id);
                            result = "远程仓库认证成功，凭证有效（svn info）";
                        }
                    } else {
                        gitService.lsRemote(context.url(), context.type(), id);
                        result = "远程仓库认证成功，凭证有效（git ls-remote）";
                    }
                } catch (Exception e) {
                    result = "凭证失效：测试未通过（"
                            + SecretScrubber.scrub(String.valueOf(e.getMessage()), secrets) + "）";
                }
            }
        }
        String safe = truncate(SecretScrubber.scrub(result, secrets), RESULT_MAX);
        credential.setLastTestedAt(LocalDateTime.now());
        credential.setLastTestResult(safe);
        repository.save(credential);
        if (auditService != null) {
            auditService.record("TEST", "CREDENTIAL", String.valueOf(id),
                    "测试凭证 " + credential.getName() + "：" + safe);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("message", safe);
        data.put("success", safe.contains("成功") || safe.contains("有效"));
        return data;
    }

    private Context resolveContext(Long id, String repoUrl, String repoType) {
        if (repoUrl != null && !repoUrl.isBlank()) {
            String type = repoType == null || repoType.isBlank() ? infer(repoUrl) : repoType;
            return new Context(repoUrl, type);
        }
        return projectRepository.findByCredentialIdAndDeletedAtIsNull(id).stream()
                .min(Comparator.comparing(Project::getId,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(p -> new Context(p.getRepoUrl(), p.getRepoType()))
                .orElse(null);
    }

    private static String infer(String url) {
        String lower = url.toLowerCase();
        if (lower.startsWith("svn://") || lower.startsWith("svn+ssh://")) {
            return "SVN";
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return "GIT_HTTP";
        }
        if (lower.startsWith("ssh://")
                || lower.matches("^[A-Za-z0-9._-]+@[A-Za-z0-9._:-]+:[^\\s]+$")) {
            return "GIT_SSH";
        }
        return "FILE_PATH";
    }

    private static boolean compatible(String authType, String repoType) {
        if ("GIT_SSH".equalsIgnoreCase(repoType)) {
            return "SSH_KEY".equals(authType);
        }
        if ("GIT_HTTP".equalsIgnoreCase(repoType)) {
            return "TOKEN".equals(authType) || "USERNAME_PASSWORD".equals(authType);
        }
        if ("SVN".equalsIgnoreCase(repoType)) {
            return "USERNAME_PASSWORD".equals(authType) || "SSH_KEY".equals(authType);
        }
        return false;
    }

    private static String localMessage(String authType) {
        if ("SSH_KEY".equals(authType)) {
            return "SSH_KEY 凭证可解密、格式有效（未做远程认证）";
        }
        return "本地 FILE_PATH 凭证有效/可解密，无需远程认证";
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() > max ? text.substring(0, max) : text;
    }

    private record Context(String url, String type) {
    }

    private void validateSshKey(String secret) {
        if (!com.onebuild.common.SshKeyNormalizer.isPrivateKeyFormat(secret)) {
            throw new IllegalStateException("SSH 私钥格式不正确");
        }
    }

    private static String normalizeSecret(String authType, String secret) {
        if ("SSH_KEY".equals(authType)) {
            return com.onebuild.common.SshKeyNormalizer.normalize(secret);
        }
        return secret;
    }

    private static String requireValidSecret(String authType, String secret) {
        String normalized = normalizeSecret(authType, secret);
        if ("SSH_KEY".equals(authType)
                && !com.onebuild.common.SshKeyNormalizer.isPrivateKeyFormat(normalized)) {
            throw ApiException.badRequest(
                    "SSH 私钥格式不正确：请粘贴完整 PEM/OpenSSH 私钥（包含 BEGIN/END 行，不能是公钥或 PPK）");
        }
        return normalized;
    }

    private void validate(String name, String authType) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("凭证名称不能为空");
        }
        if (!AUTH_TYPES.contains(authType)) {
            throw ApiException.badRequest("不支持的认证方式: " + authType);
        }
    }

    private String maskedValue(Credential credential) {
        String secret;
        try {
            secret = cryptoService.decrypt(credential.getSecretCipher());
        } catch (Exception e) {
            return "****";
        }
        if (secret == null || secret.isEmpty()) {
            return "****";
        }
        if ("SSH_KEY".equals(credential.getAuthType())) {
            String trimmed = secret.stripLeading();
            int space = trimmed.indexOf(' ');
            String type = space > 0 ? trimmed.substring(0, space) : "ssh-rsa";
            String rest = space > 0 ? trimmed.substring(space + 1).strip() : trimmed;
            String tail = rest.length() > 4 ? rest.substring(rest.length() - 4) : rest;
            return type + " ****" + tail;
        }
        if (secret.length() <= 4) {
            return "****";
        }
        return secret.substring(0, 2) + "****" + secret.substring(secret.length() - 4);
    }

    private List<String> referenceProjects(Long credentialId) {
        if (credentialId == null) {
            return List.of();
        }
        return projectRepository.findByCredentialIdAndDeletedAtIsNull(credentialId).stream()
                .map(Project::getName).toList();
    }

    private Map<String, Object> view(Credential credential) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", credential.getId());
        map.put("name", credential.getName());
        map.put("authType", credential.getAuthType());
        map.put("username", credential.getUsername());
        map.put("hasSecret", credential.getSecretCipher() != null && !credential.getSecretCipher().isBlank());
        map.put("maskedValue", maskedValue(credential));
        map.put("referenceProjects", referenceProjects(credential.getId()));
        map.put("lastTestedAt", credential.getLastTestedAt());
        map.put("lastTestResult", credential.getLastTestResult());
        map.put("ownerId", credential.getOwnerId() == null ? OwnerService.SYSTEM_OWNER_ID : credential.getOwnerId());
        map.put("ownerName", ownerService == null ? null : ownerService.ownerName(credential.getOwnerId()));
        return map;
    }
}
