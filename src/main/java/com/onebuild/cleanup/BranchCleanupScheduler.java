package com.onebuild.cleanup;

import com.onebuild.cleanup.BranchCleanupPolicyService.EffectivePolicy;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.ProjectLockRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 每日定时清理：遍历启用 DAILY 触发且非忙碌的项目，逐项目隔离执行。 */
@Component
public class BranchCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(BranchCleanupScheduler.class);

    private final ProjectRepository projectRepository;
    private final BranchCleanupPolicyService policyService;
    private final BranchCleanupService cleanupService;
    private final ProjectLockRepository lockRepository;

    public BranchCleanupScheduler(ProjectRepository projectRepository,
                                  BranchCleanupPolicyService policyService,
                                  BranchCleanupService cleanupService,
                                  ProjectLockRepository lockRepository) {
        this.projectRepository = projectRepository;
        this.policyService = policyService;
        this.cleanupService = cleanupService;
        this.lockRepository = lockRepository;
    }

    @Scheduled(cron = "${one-build.cleanup.daily-cron:0 0 3 * * *}",
            zone = "${one-build.scheduler.timezone:Asia/Shanghai}")
    public void clean() {
        for (Project project : projectRepository.findByDeletedAtIsNullOrderByIdDesc()) {
            try {
                if (project.getId() == null || lockRepository.findById(project.getId()).isPresent()) {
                    continue;
                }
                EffectivePolicy policy = policyService.resolve(project);
                if (!policy.enabled() || !policy.triggerEvents().contains(CleanupTriggerEvent.DAILY)) {
                    continue;
                }
                // 定时实际清理走系统锁（task_id=null）；若并发忙碌则 409 被 catch 跳过
                CleanupRunResult result = cleanupService.run(project.getId(), false,
                        CleanupTriggerEvent.DAILY.name());
                if (!result.deleted().isEmpty() || !result.failed().isEmpty()) {
                    log.info("每日清理项目 {}: 删除 {} 个分支, 失败 {} 个",
                            project.getId(), result.deleted().size(), result.failed().size());
                }
            } catch (Exception e) {
                log.warn("每日清理项目 {} 失败（已跳过）", project.getId(), e);
            }
        }
    }
}
