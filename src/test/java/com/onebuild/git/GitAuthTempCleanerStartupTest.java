package com.onebuild.git;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 完整 Spring 上下文下的启动残留清理断言：预置旧 git-auth-* 后上下文就绪，验证自动清理。
 *
 * <p>使用注解属性指定专用 home（不设置全局 System 属性），与其它 SpringBootTest 测试隔离。
 */
@SpringBootTest(properties = {
        "one-build.home=target/test-home-cleaner-startup",
        "logging.file.name=target/test-home-cleaner-startup/logs/one-build.log",
        "one-build.workspace.root=target/test-home-cleaner-startup/workspace-root",
        "test.context=cleaner-startup"})
class GitAuthTempCleanerStartupTest {

    private static final Path HOME = Paths.get("target", "test-home-cleaner-startup")
            .toAbsolutePath().normalize();
    private static final Path STALE = HOME.resolve("tmp").resolve("git-auth-stale");
    private static final Path KEEP = HOME.resolve("tmp").resolve("merge-keep");

    static {
        try {
            deleteRecursively(HOME);
            Files.createDirectories(STALE);
            Files.writeString(STALE.resolve("id_key"), "stale-key-material");
            Files.createDirectories(KEEP);
            Files.writeString(KEEP.resolve("x"), "keep");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Autowired
    private GitAuthTempCleaner cleaner;

    @Test
    void springBootStartupRemovesStaleAuthDirInDedicatedHome() throws Exception {
        assertNotNull(cleaner, "GitAuthTempCleaner 应由 Spring 启动装配");

        // 残留由 ApplicationReadyEvent 在上下文启动时自动清理，测试未手动调用 clean()。
        assertFalse(Files.exists(STALE), "应用就绪后遗留 git-auth-* 应被自动清理");
        assertTrue(Files.exists(KEEP), "非 git-auth- 前缀目录不应被触碰");

        // 证明该 bean 绑定的是本测试专用 home，未污染真实 home。
        Path fresh = HOME.resolve("tmp").resolve("git-auth-bean-check");
        Files.createDirectories(fresh);
        Files.writeString(fresh.resolve("id_key"), "x");
        assertEquals(1, cleaner.clean());
        assertFalse(Files.exists(fresh));
    }

    private static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                path.toFile().setWritable(true);
                Files.deleteIfExists(path);
            }
        }
    }
}
