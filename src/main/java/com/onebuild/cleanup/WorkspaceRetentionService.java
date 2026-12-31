package com.onebuild.cleanup;

import com.onebuild.audit.AuditService;
import com.onebuild.common.Masking;
import com.onebuild.config.AppProperties;
import com.onebuild.git.GitService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.TaskEnums;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;

/**
 * 失败工作空间保留清理（Sprint 2.8 REQ-2）：
 * 仅清理最近一条任务为 FAILED/TIMEOUT/CONFLICT 且超期、未删除且不忙碌的远程项目工作空间。
 * FILE_PATH 源目录永不删除；逐项目失败隔离；清理前执行严格路径保护。
 */
@Service
public class WorkspaceRetentionService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRetentionService.class);
    private static final Set<String> FAILURE_STATUSES = Set.of("FAILED", "TIMEOUT", "CONFLICT");

    private final ProjectRepository projectRepository;
    private final MergeTaskRepository taskRepository;
    private final ProjectLockRepository lockRepository;
    private final GitService gitService;
    private final AppProperties props;
    private final AuditService auditService;

    public WorkspaceRetentionService(ProjectRepository projectRepository, MergeTaskRepository taskRepository,
                                     ProjectLockRepository lockRepository, GitService gitService,
                                     AppProperties props, AuditService auditService) {
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
        this.lockRepository = lockRepository;
        this.gitService = gitService;
        this.props = props;
        this.auditService = auditService;
    }

    /** 执行一轮失败工作空间清理，返回成功清理的项目数。 */
    public int cleanExpired() {
        int days = props.getWorkspace() == null ? 0 : props.getWorkspace().getKeepOnFailureDays();
        if (days <= 0) {
            return 0;
        }
        LocalDateTime cutoff = LocalDateTime.now(resolveZone()).minusDays(days);
        int cleaned = 0;
        for (Project project : projectRepository.findByDeletedAtIsNullOrderByIdDesc()) {
            try {
                if (cleanProject(project, days, cutoff)) {
                    cleaned++;
                }
            } catch (Exception e) {
                log.warn("失败工作空间清理异常 projectId={}: {}", project.getId(), Masking.mask(e.getMessage()));
            }
        }
        return cleaned;
    }

    private boolean cleanProject(Project project, int days, LocalDateTime cutoff) {
        if (project == null || project.getId() == null || !gitService.isRemote(project)) {
            return false;
        }
        Long projectId = project.getId();
        if (lockRepository.existsById(projectId)
                || taskRepository.existsByProjectIdAndStatusIn(projectId, TaskEnums.ACTIVE_STATUSES)) {
            return false;
        }
        MergeTask last = taskRepository.findFirstByProjectIdOrderByIdDesc(projectId).orElse(null);
        if (last == null || last.getStatus() == null || !FAILURE_STATUSES.contains(last.getStatus())) {
            return false;
        }
        LocalDateTime finishedAt = last.getFinishedAt() == null ? last.getCreatedAt() : last.getFinishedAt();
        if (finishedAt == null || !finishedAt.isBefore(cutoff)) {
            return false;
        }
        Path workspace = gitService.workspacePath(project);
        if (workspace == null) {
            return false;
        }
        Path normalized = workspace.toAbsolutePath().normalize();
        if (!isProtectedWorkspace(project, normalized)) {
            log.warn("跳过不安全的工作空间清理 projectId={}", projectId);
            return false;
        }
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (isLinkOrReparse(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            log.warn("跳过链接或非目录工作空间清理 projectId={}", projectId);
            return false;
        }
        gitService.deleteRecursively(normalized);
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            log.warn("失败工作空间未完全删除 projectId={}", projectId);
            return false;
        }
        String dirName = normalized.getFileName() == null ? "" : normalized.getFileName().toString();
        String detail = "失败工作空间超期清理: days=" + days + ", taskId=" + last.getId()
                + ", status=" + last.getStatus() + ", finishedAt=" + finishedAt
                + ", workspace=" + dirName;
        auditService.recordAs("system", "CLEANUP", "WORKSPACE", String.valueOf(projectId), detail);
        log.info("失败工作空间超期清理 projectId={}: {}", projectId, Masking.mask(detail));
        return true;
    }

    /** 严格路径保护：位于 workspaceRoot 之下且不等于根、不等于 repoPath、路径各段非符号链接。 */
    private boolean isProtectedWorkspace(Project project, Path workspace) {
        try {
            Path root = gitService.workspaceRoot().toAbsolutePath().normalize();
            if (!workspace.startsWith(root) || workspace.equals(root)) {
                return false;
            }
            try {
                Path repo = gitService.repoPath(project).toAbsolutePath().normalize();
                if (workspace.equals(repo)) {
                    return false;
                }
            } catch (Exception ignored) {
                // 远程项目 repoUrl 非本地路径，源目录保护仅对 FILE_PATH 有意义
            }
            Path cursor = root;
            for (Path segment : root.relativize(workspace)) {
                cursor = cursor.resolve(segment);
                if (isLinkOrReparse(cursor)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("工作空间路径校验异常 projectId={}: {}", project.getId(), Masking.mask(e.getMessage()));
            return false;
        }
    }

    /** 检测符号链接及 Windows 目录联接（reparse point），避免跟随链接删除目录外内容。 */
    private static boolean isLinkOrReparse(Path path) {
        if (Files.isSymbolicLink(path)) {
            return true;
        }
        try {
            Map<String, Object> dos = Files.readAttributes(path, "dos:*", LinkOption.NOFOLLOW_LINKS);
            return Boolean.TRUE.equals(dos.get("isSymbolicLink")) || Boolean.TRUE.equals(dos.get("isOther"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private ZoneId resolveZone() {
        try {
            String zone = props.getScheduler() == null ? null : props.getScheduler().getTimezone();
            if (zone != null && !zone.isBlank()) {
                return ZoneId.of(zone.trim());
            }
        } catch (Exception e) {
            log.warn("调度时区解析失败，回退系统默认: {}", Masking.mask(e.getMessage()));
        }
        return ZoneId.systemDefault();
    }
}
