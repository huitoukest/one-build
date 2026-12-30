package com.onebuild.environment;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.common.ApiException;
import com.onebuild.common.CurrentUser;
import com.onebuild.common.OwnerService;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 个人环境变量（每用户每环境一套）读写。
 *
 * <p>单用户单实例，同一环境并发写按后写覆盖（last-write-wins），不做版本冲突。
 */
@Service
public class PersonalEnvService {

    private static final String KEY_PATTERN = "[A-Za-z_][A-Za-z0-9_]*";

    private final UserEnvironmentEnvRepository repository;
    private final EnvironmentRepository environmentRepository;
    private final OwnerService ownerService;

    public PersonalEnvService(UserEnvironmentEnvRepository repository,
                              EnvironmentRepository environmentRepository,
                              OwnerService ownerService) {
        this.repository = repository;
        this.environmentRepository = environmentRepository;
        this.ownerService = ownerService;
    }

    /**
     * 读取当前用户的指定环境个人变量。
     */
    public Map<String, Object> get(Long environmentId) {
        requireEnvironment(environmentId);
        return view(environmentId, read(CurrentUser.username(), environmentId));
    }

    /**
     * 保存当前用户的指定环境个人变量（后写覆盖）。
     */
    public Map<String, Object> save(Long environmentId, Map<String, String> env) {
        requireEnvironment(environmentId);
        Map<String, String> sanitized = new LinkedHashMap<>();
        if (env != null) {
            for (Map.Entry<String, String> entry : env.entrySet()) {
                validateKey(entry.getKey());
                sanitized.put(entry.getKey(), entry.getValue());
            }
        }
        String username = CurrentUser.username();
        UserEnvironmentEnv row = repository.findByUsernameAndEnvironmentId(username, environmentId)
                .orElseGet(UserEnvironmentEnv::new);
        row.setUsername(username);
        row.setEnvironmentId(environmentId);
        row.setEnvJson(JSONUtil.toJsonStr(sanitized));
        row.setUpdatedAt(LocalDateTime.now());
        repository.save(row);
        return view(environmentId, sanitized);
    }

    /**
     * 供执行链按任务创建人与环境读取个人变量；无需当前登录上下文。
     */
    public Map<String, String> loadForUser(String username, Long environmentId) {
        if (environmentId == null || username == null || username.isBlank()) {
            return Map.of();
        }
        return repository.findByUsernameAndEnvironmentId(username, environmentId)
                .map(row -> read(row.getEnvJson()))
                .orElseGet(Map::of);
    }

    private void requireEnvironment(Long environmentId) {
        if (environmentId == null) {
            throw ApiException.notFound("环境不存在");
        }
        Environment environment = environmentRepository.findByIdAndDeletedAtIsNull(environmentId)
                .orElseThrow(() -> ApiException.notFound("环境不存在"));
        if (CurrentUser.isAdmin() && !CurrentUser.isSuperAdmin()
                && !ownerService.canManageOwned(environment.getOwnerId())) {
            throw ApiException.forbidden("无权限访问该环境");
        }
    }

    private Map<String, String> read(String username, Long environmentId) {
        return repository.findByUsernameAndEnvironmentId(username, environmentId)
                .map(row -> read(row.getEnvJson()))
                .orElseGet(Map::of);
    }

    private Map<String, String> read(String json) {
        Map<String, String> env = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return env;
        }
        try {
            JSONObject obj = JSONUtil.parseObj(json);
            for (String key : obj.keySet()) {
                env.put(key, obj.getStr(key));
            }
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
        return env;
    }

    private void validateKey(String key) {
        if (key == null || !key.matches(KEY_PATTERN)) {
            throw ApiException.badRequest("个人环境变量 key 非法: " + key);
        }
    }

    private Map<String, Object> view(Long environmentId, Map<String, String> env) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("environmentId", environmentId);
        result.put("env", env);
        return result;
    }
}
