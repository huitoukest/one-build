package com.onebuild.git;

import com.onebuild.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 启动时清理遗留的 {@code <home>/tmp/git-auth-*} 认证材料（含私钥）。
 *
 * <p>仅处理直接子项中前缀为 {@code git-auth-} 的真实目录/普通文件；不跟随符号链接、
 * 不触碰 merge-/test-/step- 等其它前缀；删除失败只告警，不阻断应用启动。
 * 与 StartupRecovery 独立（后者处理任务/锁/进程），避免跨波次改同一文件。
 */
@Component
public class GitAuthTempCleaner {

    private static final Logger log = LoggerFactory.getLogger(GitAuthTempCleaner.class);
    private static final String PREFIX = "git-auth-";

    private final AppProperties props;

    public GitAuthTempCleaner(AppProperties props) {
        this.props = props;
    }

    /** 应用就绪事件触发的启动清理。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        clean();
    }

    /**
     * 执行一次清理。
     *
     * @return 成功删除的条目数量
     */
    public int clean() {
        Path root = Paths.get(props.getHome()).toAbsolutePath().normalize().resolve("tmp");
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            log.warn("Git 认证临时目录不存在或不可读，跳过启动清理: {}", root);
            return 0;
        }
        int deleted = 0;
        int failed = 0;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (!name.startsWith(PREFIX)) {
                    continue;
                }
                if (Files.isSymbolicLink(child)) {
                    log.warn("跳过符号链接，不删除目标: {}", child);
                    continue;
                }
                boolean regular = Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS);
                boolean directory = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
                if (!regular && !directory) {
                    log.warn("跳过非常规认证临时条目: {}", child);
                    continue;
                }
                if (delete(child)) {
                    deleted++;
                } else {
                    failed++;
                    log.warn("删除遗留认证材料失败（不影响启动）: {}", child);
                }
            }
        } catch (IOException e) {
            log.warn("扫描 Git 认证临时目录失败（不影响启动）: {}", root, e);
        }
        if (deleted > 0 || failed > 0) {
            log.info("启动清理 Git 认证临时材料: 删除 {} 项, 失败 {} 项", deleted, failed);
        }
        return deleted;
    }

    private boolean delete(Path root) {
        List<Path> failed = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                deleteOne(path, failed);
            }
        } catch (Exception e) {
            log.warn("遍历认证临时目录失败: {}", root, e);
            return false;
        }
        if (!failed.isEmpty()) {
            List<Path> retryFailed = new ArrayList<>();
            for (Path path : failed) {
                deleteOne(path, retryFailed);
            }
            if (!retryFailed.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private void deleteOne(Path path, List<Path> failed) {
        try {
            path.toFile().setWritable(true);
            Files.deleteIfExists(path);
        } catch (Exception e) {
            failed.add(path);
        }
    }
}
