package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.common.Masking;
import com.onebuild.project.Project;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 远程分支列表后端缓存（B 方案）。
 *
 * <p>无 TTL：显式刷新与项目变更/任务结束/清理删除时由调用方失效；
 * {@code FILE_PATH} 项目直接读取本地 refs，不入缓存。
 */
@Service
public class BranchCacheService {

    private final GitService gitService;
    private final ConcurrentHashMap<Long, CachedBranches> cache = new ConcurrentHashMap<>();

    public BranchCacheService(GitService gitService) {
        this.gitService = gitService;
    }

    public record CachedBranches(List<BranchInfo> branches, LocalDateTime fetchedAt) {
        public CachedBranches {
            branches = branches == null ? List.of() : List.copyOf(branches);
        }
    }

    /** 远程缓存命中直接返回副本；未命中 fetch 并缓存；FILE_PATH 直读不缓存。 */
    public List<BranchInfo> list(Project project) {
        if (project == null) {
            throw ApiException.badRequest("项目不存在");
        }
        if (!gitService.isRemote(project)) {
            return gitService.listBranches(project);
        }
        CachedBranches cached = project.getId() == null ? null : cache.get(project.getId());
        if (cached != null) {
            return new ArrayList<>(cached.branches());
        }
        return refresh(project);
    }

    /** 无视缓存强制刷新；失败保留旧缓存并抛出脱敏 ApiException。 */
    public List<BranchInfo> refresh(Project project) {
        if (project == null) {
            throw ApiException.badRequest("项目不存在");
        }
        Long projectId = project.getId();
        boolean hadOld = projectId != null && cache.containsKey(projectId);
        try {
            List<BranchInfo> fresh = gitService.listBranches(project);
            List<BranchInfo> copy = fresh == null ? List.of() : List.copyOf(fresh);
            if (projectId != null) {
                cache.put(projectId, new CachedBranches(copy, LocalDateTime.now()));
            }
            return new ArrayList<>(copy);
        } catch (ApiException e) {
            if (hadOld) {
                throw ApiException.badRequest("刷新分支缓存失败（已保留旧列表）: "
                        + safeMessage(e.getMessage()));
            }
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.badRequest((hadOld ? "刷新分支缓存失败（已保留旧列表）: "
                    : "刷新分支缓存失败: ") + safeMessage(e.getMessage()));
        }
    }

    public void invalidate(Long projectId) {
        if (projectId != null) {
            cache.remove(projectId);
        }
    }

    /** 缓存抓取时间；未缓存返回 null。 */
    public LocalDateTime fetchedAt(Long projectId) {
        CachedBranches snapshot = snapshot(projectId);
        return snapshot == null ? null : snapshot.fetchedAt();
    }

    /** 只读快照，供测试/视图使用；未缓存返回 null。 */
    public CachedBranches snapshot(Long projectId) {
        return projectId == null ? null : cache.get(projectId);
    }

    private static String safeMessage(String message) {
        String masked = Masking.mask(message == null ? "未知错误" : message);
        return masked.length() > 500 ? masked.substring(0, 500) : masked;
    }
}
