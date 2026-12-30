package com.onebuild.repo;

import java.nio.file.Path;

/** AUTO1 检查/拉取结果（Git 返回工作空间；SVN 返回摘要、工作空间在合并后准备）。 */
public record RepoCheckResult(Path workspace, String excerpt) {
}
