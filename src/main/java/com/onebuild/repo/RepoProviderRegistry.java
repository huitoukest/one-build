package com.onebuild.repo;

import com.onebuild.project.Project;
import com.onebuild.project.RepoType;
import org.springframework.stereotype.Component;

import java.util.List;

/** 按项目 repoType 解析 RepoProvider（Git / SVN）。 */
@Component
public class RepoProviderRegistry {

    private final List<RepoProvider> providers;

    public RepoProviderRegistry(List<RepoProvider> providers) {
        this.providers = providers;
    }

    public RepoProvider forProject(Project project) {
        if (project == null) {
            throw new IllegalArgumentException("项目不能为空");
        }
        return forType(RepoType.of(project.getRepoType()));
    }

    public RepoProvider forType(RepoType type) {
        for (RepoProvider provider : providers) {
            if (provider.supports(type)) {
                return provider;
            }
        }
        throw new IllegalStateException("未找到仓库 Provider: " + type);
    }
}
