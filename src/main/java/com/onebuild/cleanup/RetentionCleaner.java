package com.onebuild.cleanup;

import com.onebuild.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 任务与日志保留定时清理。 */
@Component
public class RetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(RetentionCleaner.class);

    private final TaskRetentionService retentionService;
    private final AppProperties props;

    public RetentionCleaner(TaskRetentionService retentionService, AppProperties props) {
        this.retentionService = retentionService;
        this.props = props;
    }

    @Scheduled(cron = "${one-build.retention.cleanup-cron:0 30 3 * * *}",
            zone = "${one-build.scheduler.timezone:Asia/Shanghai}")
    public int clean() {
        int days = CleanupDefaults.retentionTaskDays(props);
        int deleted = retentionService.purgeExpired(days);
        if (deleted > 0) {
            log.info("任务保留定时清理完成: days={}, deleted={}", days, deleted);
        }
        return deleted;
    }
}
