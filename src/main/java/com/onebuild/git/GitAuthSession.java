package com.onebuild.git;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 一次远程 Git 逻辑操作的认证上下文。
 *
 * <p>{@link #env()} 注入 {@code GitCommandRunner}，{@link #secrets()} 供精确脱敏，
 * {@link #close()} 幂等清理临时材料（含 known_hosts 合并）。用 try-with-resources 持有，
 * 成功/失败/取消/异常路径都会清理。
 */
public final class GitAuthSession implements AutoCloseable {

    /** 清理动作；由 provider 捕获路径与锁后以 lambda 形式注入。 */
    @FunctionalInterface
    public interface CloseAction {
        void run() throws Exception;
    }

    private final Map<String, String> env;
    private final List<String> secrets;
    private final Path tempDir;
    private final CloseAction closeAction;
    private boolean closed;

    private GitAuthSession(Map<String, String> env, List<String> secrets,
                           Path tempDir, CloseAction closeAction) {
        this.env = env == null ? Map.of() : Map.copyOf(env);
        this.secrets = secrets == null ? List.of() : List.copyOf(secrets);
        this.tempDir = tempDir;
        this.closeAction = closeAction;
    }

    /** 本地 FILE_PATH 或匿名访问：无 env、无秘密、无清理动作。 */
    public static GitAuthSession noop() {
        return new GitAuthSession(Map.of(), List.of(), null, null);
    }

    public static GitAuthSession of(Map<String, String> env, List<String> secrets,
                                    Path tempDir, CloseAction closeAction) {
        return new GitAuthSession(env, secrets, tempDir, closeAction);
    }

    public Map<String, String> env() {
        return Collections.unmodifiableMap(env);
    }

    public List<String> secrets() {
        return Collections.unmodifiableList(secrets);
    }

    /** 认证临时目录；noop 会话返回 null。测试借此断言生命周期。 */
    public Path tempDir() {
        return tempDir;
    }

    /** 幂等关闭：清理失败只记录 debug，不掩盖主流程异常。 */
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
            org.slf4j.LoggerFactory.getLogger(GitAuthSession.class)
                    .debug("清理 Git 认证临时材料失败: {}", tempDir, e);
        }
    }
}
