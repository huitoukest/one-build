package com.onebuild.svn;

import java.time.LocalDateTime;
import java.util.List;

/** SVN 修订详情（用于触发事件/历史/任务参数）。 */
public record SvnRevision(long revision, String author, LocalDateTime date, String message,
                          List<SvnChangedPath> changedPaths) {
}
