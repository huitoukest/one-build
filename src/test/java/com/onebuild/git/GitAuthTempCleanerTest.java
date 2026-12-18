package com.onebuild.git;

import com.onebuild.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitAuthTempCleanerTest {

    @TempDir
    Path temp;

    private Path home;
    private Path tmp;
    private GitAuthTempCleaner cleaner;

    @BeforeEach
    void setUp() {
        home = temp.resolve("home");
        tmp = home.resolve("tmp");
        AppProperties props = new AppProperties();
        props.setHome(home.toString());
        cleaner = new GitAuthTempCleaner(props);
    }

    @Test
    void startupRemovesOnlyAuthDirsAndKeepsUnrelated() throws Exception {
        Path authA = createAuthDir("git-auth-aaa", "id_key");
        Path authB = createAuthDir("git-auth-bbb", "askpass.cmd");
        Path keepMerge = createAuthDir("merge-keep", "x");
        Path keepStep = createAuthDir("step-keep", "x");

        cleaner.onApplicationReady();

        assertFalse(Files.exists(authA));
        assertFalse(Files.exists(authB));
        assertTrue(Files.exists(keepMerge));
        assertTrue(Files.exists(keepStep));
    }

    @Test
    void cleanCountsDeletionsAndIsIdempotent() throws Exception {
        Path auth = createAuthDir("git-auth-ccc", "id_key");
        assertEquals(1, cleaner.clean());
        assertEquals(0, cleaner.clean());
        assertFalse(Files.exists(auth));
    }

    @Test
    void deleteFailureOnlyWarnsAndDoesNotBlockStartup() throws Exception {
        Path auth = createAuthDir("git-auth-locked", "id_key");
        if (isWindows()) {
            // Windows：一个存活进程把该目录当作 CWD 时目录无法删除（真实删除失败）。
            // 用 cmd 内建循环，避免派生子进程在销毁后继续占用该目录。
            Process holder = new ProcessBuilder("cmd", "/c", "for /L %i in (1,1,1000000) do @rem")
                    .directory(auth.toFile()).redirectErrorStream(true).start();
            try {
                Thread.sleep(300);
                assertDeleteFailure(auth);
            } finally {
                holder.destroyForcibly();
                holder.waitFor(2, TimeUnit.SECONDS);
                cleanupQuietly(auth); // 释放占用后清理，避免 @TempDir 删除失败
            }
        } else {
            // POSIX：去掉目录全部权限使遍历/删除真实失败；finally 恢复以便 @TempDir 清理。
            Files.setPosixFilePermissions(auth, PosixFilePermissions.fromString("---------"));
            try {
                assertDeleteFailure(auth);
            } finally {
                Files.setPosixFilePermissions(auth, PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    /** 删除失败必须：不抛异常、不阻断启动、成功数不计、残留保留（可核对结果）。 */
    private void assertDeleteFailure(Path auth) {
        assertEquals(0, cleaner.clean(), "删除失败不应计入成功数");
        assertTrue(Files.exists(auth), "删除失败时残留应保留，不能误报已清理");
        cleaner.onApplicationReady(); // 启动路径连续调用仍正常返回，不抛异常
        assertTrue(Files.exists(auth));
    }

    @Test
    void symlinkIsSkippedWithoutDeletingTarget() throws Exception {
        Path outside = temp.resolve("outside");
        Files.createDirectories(outside);
        Path link = tmp.resolve("git-auth-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | SecurityException e) {
            return;
        } catch (java.io.IOException e) {
            return;
        }
        cleaner.clean();
        assertTrue(Files.exists(outside), "符号链接目标不应被删除");
    }

    @Test
    void missingTmpDirectoryIsSafe() {
        AppProperties props = new AppProperties();
        props.setHome(temp.resolve("missing-home").toString());
        assertEquals(0, new GitAuthTempCleaner(props).clean());
    }

    @Test
    void hasApplicationReadyEventListener() {
        Method method = Arrays.stream(GitAuthTempCleaner.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(EventListener.class))
                .findFirst().orElseThrow();
        EventListener annotation = method.getAnnotation(EventListener.class);
        assertTrue(Arrays.asList(annotation.value()).contains(ApplicationReadyEvent.class));
        assertNotNull(method);
    }

    private static void cleanupQuietly(Path root) {
        for (int attempt = 0; attempt < 10 && Files.exists(root); attempt++) {
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    path.toFile().setWritable(true);
                    Files.deleteIfExists(path);
                }
            } catch (Exception ignored) {
                // 句柄可能尚未释放，稍后重试
            }
            if (Files.exists(root)) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private Path createAuthDir(String name, String file) throws Exception {
        Files.createDirectories(tmp);
        Path dir = tmp.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(file), "sample-content");
        return dir;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
