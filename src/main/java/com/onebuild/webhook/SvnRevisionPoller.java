package com.onebuild.webhook;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.project.RepoType;
import com.onebuild.svn.SvnRevision;
import com.onebuild.svn.SvnService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * SVN 修订轮询兜底：首次建立基线（不回放历史），之后按修订号升序逐条处理，
 * 每项目持久化最后已处理修订；hook 与轮询共用去重键。项目间失败隔离。
 */
@Component
public class SvnRevisionPoller {

    private static final Logger log = LoggerFactory.getLogger(SvnRevisionPoller.class);

    private final AppProperties props;
    private final ProjectRepository projectRepository;
    private final SvnService svnService;
    private final SvnTriggerService triggerService;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "svn-revision-poller");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> future;

    public SvnRevisionPoller(AppProperties props, ProjectRepository projectRepository,
                             SvnService svnService, SvnTriggerService triggerService) {
        this.props = props;
        this.projectRepository = projectRepository;
        this.svnService = svnService;
        this.triggerService = triggerService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (future != null) {
            return;
        }
        if (props.getSvn() == null || props.getSvn().getPoll() == null
                || !props.getSvn().getPoll().isEnabled()) {
            return;
        }
        int interval = Math.max(5, props.getSvn().getPoll().getIntervalSeconds());
        future = executor.scheduleWithFixedDelay(() -> {
            try {
                pollOnce();
            } catch (Exception e) {
                log.warn("SVN 修订轮询异常（忽略）: {}", e.getMessage());
            }
        }, interval, interval, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        if (future != null) {
            future.cancel(false);
            future = null;
        }
    }

    @PreDestroy
    public void shutdown() {
        stop();
        executor.shutdownNow();
    }

    /** 执行一轮轮询（供调度与测试调用）。 */
    public synchronized void pollOnce() {
        if (!props.getSvn().getPoll().isEnabled()) {
            return;
        }
        if (!svnService.isCliAvailable()) {
            return;
        }
        int maxPerCycle = Math.max(1, props.getSvn().getPoll().getMaxRevisionsPerCycle());
        for (Project project : projectRepository.findByDeletedAtIsNullOrderByIdDesc()) {
            if (RepoType.of(project.getRepoType()) != RepoType.SVN
                    || !Boolean.TRUE.equals(project.getEnabled())) {
                continue;
            }
            try {
                pollProject(project, maxPerCycle);
            } catch (Exception e) {
                log.warn("SVN 轮询项目 {} 失败（已跳过）: {}", project.getId(), e.getMessage());
            }
        }
    }

    private void pollProject(Project project, int maxPerCycle) {
        long head = svnService.headRevision(project);
        Long last = project.getSvnLastRevision();
        if (last == null) {
            project.setSvnLastRevision(head);
            projectRepository.save(project);
            log.info("SVN 项目 {} 建立轮询基线修订 r{}", project.getId(), head);
            return;
        }
        if (head <= last) {
            if (head < last) {
                project.setSvnLastRevision(head);
                projectRepository.save(project);
                log.warn("SVN 项目 {} 修订回退 r{} -> r{}，重置轮询基线", project.getId(), last, head);
            }
            return;
        }
        long end = Math.min(head, last + maxPerCycle);
        for (long rev = last + 1; rev <= end; rev++) {
            try {
                SvnRevision info = svnService.logRevision(project, rev);
                if (info != null) {
                    triggerService.processPolledRevision(project, info);
                }
            } catch (Exception e) {
                log.warn("SVN 项目 {} 处理修订 r{} 失败（本轮停止）: {}", project.getId(), rev, e.getMessage());
                return;
            }
            project.setSvnLastRevision(rev);
            projectRepository.save(project);
        }
        if (end < head) {
            log.info("SVN 项目 {} 本轮处理到 r{}（HEAD r{}），下轮继续", project.getId(), end, head);
        }
    }
}
