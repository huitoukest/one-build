package com.onebuild.cleanup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 失败工作空间每日定时清理（默认 04:00，时区 one-build.scheduler.timezone）。 */
@Component
public class WorkspaceRetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRetentionCleaner.class);

    private final WorkspaceRetentionService service;

    public WorkspaceRetentionCleaner(WorkspaceRetentionService service) {
        this.service = service;
    }

    @Scheduled(cron = "${one-build.workspace.cleanup-cron:0 0 4 * * *}",
            zone = "${one-build.scheduler.timezone:Asia/Shanghai}")
    public void clean() {
        int count = service.cleanExpired();
        if (count > 0) {
            log.info("失败工作空间清理完成，共清理 {} 个", count);
        }
    }
}
