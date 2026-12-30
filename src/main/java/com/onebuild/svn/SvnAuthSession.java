package com.onebuild.svn;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一次 SVN 操作的认证/隔离上下文（global args、env、stdin 密码、秘密清单、临时目录清理）。 */
public final class SvnAuthSession implements AutoCloseable {

    @FunctionalInterface
    public interface CloseAction {
        void run() throws Exception;
    }

    private final Map<String, String> env;
    private final List<String> globalArgs;
    private final List<String> secrets;
    private final String stdinSecret;
    private final Path tempDir;
    private final CloseAction closeAction;
    private boolean closed;

    private SvnAuthSession(Map<String, String> env, List<String> globalArgs, List<String> secrets,
                           String stdinSecret, Path tempDir, CloseAction closeAction) {
        this.env = env == null ? Map.of() : Map.copyOf(env);
        this.globalArgs = globalArgs == null ? List.of() : List.copyOf(globalArgs);
        this.secrets = secrets == null ? List.of() : List.copyOf(secrets);
        this.stdinSecret = stdinSecret;
        this.tempDir = tempDir;
        this.closeAction = closeAction;
    }

    public static SvnAuthSession of(Map<String, String> env, List<String> globalArgs,
                                    List<String> secrets, String stdinSecret,
                                    Path tempDir, CloseAction closeAction) {
        return new SvnAuthSession(env, globalArgs, secrets, stdinSecret, tempDir, closeAction);
    }

    public static SvnAuthSession noop(List<String> globalArgs) {
        return new SvnAuthSession(Map.of(), globalArgs, List.of(), null, null, null);
    }

    public Map<String, String> env() {
        return Collections.unmodifiableMap(env);
    }

    public List<String> globalArgs() {
        return Collections.unmodifiableList(globalArgs);
    }

    public List<String> secrets() {
        return Collections.unmodifiableList(secrets);
    }

    public String stdinSecret() {
        return stdinSecret;
    }

    public Path tempDir() {
        return tempDir;
    }

    public Path tempDirForLog() {
        return tempDir;
    }

    /** 供测试/诊断：返回不含秘密的全局参数预览（密码仅以标志表示）。 */
    public List<String> safeGlobalArgs() {
        return globalArgs;
    }

    public Map<String, String> copyEnv() {
        return new LinkedHashMap<>(env);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (closeAction == null) {
            return;
        }
        try {
            closeAction.run();
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(SvnAuthSession.class)
                    .debug("清理 SVN 认证临时材料失败: {}", tempDir, e);
        }
    }
}
