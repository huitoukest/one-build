package com.onebuild.git;

import com.onebuild.config.AppProperties;
import com.onebuild.exec.ProcessTreeKiller;
import com.onebuild.task.TaskRuntime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@Component
public class GitCommandRunner {

    /** 取消或整体超时终止 git 命令时使用的退出码。 */
    public static final int ABORT_EXIT_CODE = -42;

    private static final int POLL_WINDOW_MILLIS = 200;

    private final AppProperties props;
    private final TaskRuntime runtime;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public GitCommandRunner(AppProperties props) {
        this(props, null);
    }

    /**
     * 创建命令执行器，并注入任务运行时以按 taskId 登记 git 进程。
     *
     * @param props 应用配置
     * @param runtime 任务运行时
     */
    @Autowired
    public GitCommandRunner(AppProperties props, TaskRuntime runtime) {
        this.props = props;
        this.runtime = runtime;
    }

    public GitResult run(Path workDir, String repoKey, String... command) {
        return run(workDir, repoKey, null, 0, command);
    }

    public GitResult run(Path workDir, String repoKey, Map<String, String> extraEnv, int timeoutSeconds,
                         String... command) {
        Object lock = locks.computeIfAbsent(repoKey, k -> new Object());
        synchronized (lock) {
            try {
                ProcessBuilder pb = new ProcessBuilder(command);
                if (workDir != null) {
                    pb.directory(workDir.toFile());
                }
                Map<String, String> env = pb.environment();
                env.put("GIT_TERMINAL_PROMPT", "0");
                env.put("LC_ALL", "C");
                env.put("LANG", "C");
                env.put("GIT_AUTHOR_NAME", props.getGit().getIdentityName());
                env.put("GIT_AUTHOR_EMAIL", props.getGit().getIdentityEmail());
                env.put("GIT_COMMITTER_NAME", props.getGit().getIdentityName());
                env.put("GIT_COMMITTER_EMAIL", props.getGit().getIdentityEmail());
                if (extraEnv != null) {
                    env.putAll(extraEnv);
                }
                pb.redirectErrorStream(true);
                Process process = pb.start();
                StringBuilder output = new StringBuilder();
                Thread reader = new Thread(() -> readInto(process, output), "git-reader");
                reader.setDaemon(true);
                reader.start();
                int effectiveTimeout = timeoutSeconds > 0
                        ? timeoutSeconds : props.getGit().getCommandTimeoutSeconds();
                if (effectiveTimeout > 0) {
                    if (!process.waitFor(effectiveTimeout, TimeUnit.SECONDS)) {
                        ProcessTreeKiller.kill(process);
                        reader.join(2000);
                        return new GitResult(-1, output + "\n[命令超时]");
                    }
                } else {
                    process.waitFor();
                }
                reader.join(2000);
                return new GitResult(process.exitValue(), output.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("git 命令被中断", e);
            } catch (IOException e) {
                throw new IllegalStateException("git 命令执行失败: " + String.join(" ", command), e);
            }
        }
    }

    /**
     * 带取消谓词与整体超时预算的 git 命令执行（旧签名保留，委托新 overload）。
     *
     * @param workDir 工作目录，可为空
     * @param repoKey 仓库锁键
     * @param taskId 任务ID，用于进程登记，可为空
     * @param cancelCheck 取消谓词，可为空
     * @param deadlineMillis 整体截止时间（Epoch 毫秒，<=0 时使用 git 命令超时）
     * @param command git 命令
     * @return 命令结果；取消或超时返回 ABORT_EXIT_CODE
     */
    public GitResult run(Path workDir, String repoKey, Long taskId, BooleanSupplier cancelCheck,
                         long deadlineMillis, String... command) {
        return run(workDir, repoKey, taskId, cancelCheck, deadlineMillis, null, command);
    }

    /**
     * 带认证 env 的取消/整体超时版（新增 overload，旧签名全部保留）。
     *
     * <p>基础 env 先写入，再 {@code env.putAll(extraEnv)} 让认证变量覆盖；命令参数不含秘密，
     * env 不记日志。
     *
     * @param extraEnv 认证等附加环境变量，可为空
     */
    public GitResult run(Path workDir, String repoKey, Long taskId, BooleanSupplier cancelCheck,
                         long deadlineMillis, Map<String, String> extraEnv, String... command) {
        Object lock = locks.computeIfAbsent(repoKey, k -> new Object());
        synchronized (lock) {
            Process process = null;
            Thread reader = null;
            try {
                long effectiveDeadline = effectiveDeadline(deadlineMillis);
                AbortReason pre = checkAbort(cancelCheck, effectiveDeadline);
                if (pre != null) {
                    return abortResult(pre, "");
                }
                ProcessBuilder pb = new ProcessBuilder(command);
                if (workDir != null) {
                    pb.directory(workDir.toFile());
                }
                Map<String, String> env = pb.environment();
                env.put("GIT_TERMINAL_PROMPT", "0");
                env.put("LC_ALL", "C");
                env.put("LANG", "C");
                env.put("GIT_AUTHOR_NAME", props.getGit().getIdentityName());
                env.put("GIT_AUTHOR_EMAIL", props.getGit().getIdentityEmail());
                env.put("GIT_COMMITTER_NAME", props.getGit().getIdentityName());
                env.put("GIT_COMMITTER_EMAIL", props.getGit().getIdentityEmail());
                if (extraEnv != null) {
                    env.putAll(extraEnv);
                }
                pb.redirectErrorStream(true);
                Process started = pb.start();
                process = started;
                if (taskId != null && runtime != null) {
                    runtime.register(taskId, process);
                }
                StringBuilder output = new StringBuilder();
                reader = new Thread(() -> readInto(started, output), "git-reader");
                reader.setDaemon(true);
                reader.start();
                while (!process.waitFor(pollWindow(effectiveDeadline), TimeUnit.MILLISECONDS)) {
                    AbortReason reason = checkAbort(cancelCheck, effectiveDeadline);
                    if (reason != null) {
                        ProcessTreeKiller.kill(process);
                        reader.join(500);
                        synchronized (output) {
                            return abortResult(reason, output.toString());
                        }
                    }
                }
                reader.join(2000);
                return new GitResult(process.exitValue(), output.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("git 命令被中断", e);
            } catch (IOException e) {
                throw new IllegalStateException("git 命令执行失败: " + String.join(" ", command), e);
            } finally {
                if (taskId != null && runtime != null) {
                    runtime.unregister(taskId, process);
                }
            }
        }
    }

    /**
     * 判断命令是否因取消或整体超时终止。
     *
     * @param result 命令结果
     * @return 终止结果返回 true
     */
    public static boolean isAborted(GitResult result) {
        return result != null && result.exitCode() == ABORT_EXIT_CODE;
    }

    /**
     * 阶段边界统一的取消/整体超时判断。
     *
     * @param cancelCheck 取消谓词，可为空
     * @param deadlineMillis 整体截止时间（Epoch 毫秒）
     * @return 需要中止返回 true
     */
    public static boolean shouldAbort(BooleanSupplier cancelCheck, long deadlineMillis) {
        return (cancelCheck != null && cancelCheck.getAsBoolean())
                || (deadlineMillis > 0 && System.currentTimeMillis() >= deadlineMillis);
    }

    private long effectiveDeadline(long deadlineMillis) {
        if (deadlineMillis > 0) {
            return deadlineMillis;
        }
        int timeout = props.getGit().getCommandTimeoutSeconds();
        return timeout > 0 ? System.currentTimeMillis() + timeout * 1000L : 0L;
    }

    private long pollWindow(long effectiveDeadline) {
        if (effectiveDeadline <= 0) {
            return POLL_WINDOW_MILLIS;
        }
        return Math.max(0L, Math.min(POLL_WINDOW_MILLIS, effectiveDeadline - System.currentTimeMillis()));
    }

    private AbortReason checkAbort(BooleanSupplier cancelCheck, long effectiveDeadline) {
        if (cancelCheck != null && cancelCheck.getAsBoolean()) {
            return AbortReason.CANCELLED;
        }
        if (effectiveDeadline > 0 && System.currentTimeMillis() >= effectiveDeadline) {
            return AbortReason.TIMEOUT;
        }
        return null;
    }

    private GitResult abortResult(AbortReason reason, String output) {
        String mark = reason == AbortReason.CANCELLED ? "[已取消]" : "[命令超时]";
        return new GitResult(ABORT_EXIT_CODE, output + "\n" + mark);
    }

    private enum AbortReason {
        CANCELLED, TIMEOUT
    }

    private void readInto(Process process, StringBuilder output) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (output) {
                    output.append(line).append('\n');
                }
            }
        } catch (IOException ignored) {
        }
    }
}
