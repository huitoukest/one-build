package com.onebuild.svn;

import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.exec.ProcessTreeKiller;
import com.onebuild.git.GitCommandRunner;
import com.onebuild.git.GitResult;
import com.onebuild.task.TaskRuntime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * SVN CLI 执行器：支持 stdin（--password-from-stdin）、附加 env（SVN_SSH）、任务进程登记、
 * 取消/整体超时中止与按 repoKey 串行；命令参数绝不含密码。
 */
@Component
public class SvnCommandRunner {

    private static final int POLL_WINDOW_MILLIS = 200;

    private final AppProperties props;
    private final TaskRuntime runtime;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public SvnCommandRunner(AppProperties props) {
        this(props, null);
    }

    @Autowired
    public SvnCommandRunner(AppProperties props, TaskRuntime runtime) {
        this.props = props;
        this.runtime = runtime;
    }

    public GitResult run(Path workDir, String repoKey, Long taskId, BooleanSupplier cancelCheck,
                         long deadlineMillis, Map<String, String> extraEnv, String stdinSecret,
                         List<String> command) {
        Object lock = locks.computeIfAbsent(repoKey == null ? "svn:default" : repoKey, k -> new Object());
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
                env.put("LC_ALL", "C");
                env.put("LANG", "C");
                if (extraEnv != null) {
                    env.putAll(extraEnv);
                }
                pb.redirectErrorStream(true);
                Process started = pb.start();
                process = started;
                if (taskId != null && runtime != null) {
                    runtime.register(taskId, process);
                }
                try (OutputStream os = started.getOutputStream()) {
                    if (stdinSecret != null) {
                        os.write((stdinSecret + "\n").getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (IOException ignored) {
                    // stdin 已关闭或进程提前退出
                }
                StringBuilder output = new StringBuilder();
                reader = new Thread(() -> readInto(started, output), "svn-reader");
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
                throw new IllegalStateException("svn 命令被中断", e);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "svn 命令执行失败: " + Masking.mask(String.valueOf(e.getMessage())), e);
            } finally {
                if (taskId != null && runtime != null) {
                    runtime.unregister(taskId, process);
                }
            }
        }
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
        return new GitResult(GitCommandRunner.ABORT_EXIT_CODE, output + "\n" + mark);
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

    private enum AbortReason {
        CANCELLED, TIMEOUT
    }
}
