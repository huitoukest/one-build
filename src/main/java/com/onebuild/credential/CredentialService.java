package com.onebuild.credential;

import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class CredentialService {

    private static final Set<String> AUTH_TYPES = Set.of("TOKEN", "SSH_KEY", "USERNAME_PASSWORD");

    private final CredentialRepository repository;
    private final CryptoService cryptoService;
    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;

    public CredentialService(CredentialRepository repository, CryptoService cryptoService,
                             ProjectRepository projectRepository,
                             EnvironmentRepository environmentRepository) {
        this.repository = repository;
        this.cryptoService = cryptoService;
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
    }

    public List<Map<String, Object>> list() {
        return repository.findAllByOrderByIdDesc().stream().map(this::view).toList();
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
        credential.setSecretCipher(cryptoService.encrypt(secret));
        credential.setCreatedAt(LocalDateTime.now());
        credential.setUpdatedAt(LocalDateTime.now());
        return view(repository.save(credential));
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
            credential.setSecretCipher(cryptoService.encrypt(secret));
        }
        credential.setUpdatedAt(LocalDateTime.now());
        return view(repository.save(credential));
    }

    public void delete(Long id) {
        get(id);
        if (projectRepository.countByCredentialId(id) > 0
                || environmentRepository.countByTargetCredentialIdAndDeletedAtIsNull(id) > 0) {
            throw ApiException.conflict("CREDENTIAL_IN_USE", "凭证被项目或环境引用，禁止删除", null);
        }
        repository.deleteById(id);
    }

    public Credential get(Long id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("凭证不存在"));
    }

    public String decryptSecret(Long id) {
        return cryptoService.decrypt(get(id).getSecretCipher());
    }

    /**
     * 凭证测试（解密有效性占位，不做真实 git ls-remote）。
     *
     * <p>成功或失败均回写 last_tested_at / last_test_result；凭证不存在沿用 NOT_FOUND 业务码。
     */
    public Map<String, Object> test(Long id) {
        Credential credential = get(id);
        String result;
        try {
            String secret = decryptSecret(id);
            if ("SSH_KEY".equals(credential.getAuthType())) {
                validateSshKey(secret);
                result = "SSH_KEY 凭证可解密、格式有效（未做远程认证）";
            } else {
                result = "本地 FILE_PATH 凭证有效/可解密，无需远程认证";
            }
        } catch (Exception e) {
            result = "凭证失效：测试未通过（" + e.getMessage() + "）";
        }
        credential.setLastTestedAt(LocalDateTime.now());
        credential.setLastTestResult(result);
        repository.save(credential);
        return Map.of("message", result);
    }

    private void validateSshKey(String secret) {
        if (secret == null || secret.isBlank()
                || !secret.contains("-----BEGIN") || !secret.contains("PRIVATE KEY-----")) {
            throw new IllegalStateException("SSH 私钥格式不正确");
        }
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
        return map;
    }
}
