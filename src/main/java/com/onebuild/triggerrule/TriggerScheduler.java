package com.onebuild.triggerrule;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Cron 触发调度：应用启动/规则变更后按服务端默认时区重建；单线程调度，按下次执行时间递归注册。
 *
 * <p>reload 递增 generation；旧 generation 的投递在 finally 中不再重新注册，避免重启/重建时
 * 与新一轮调度叠加产生重复触发。</p>
 */
@Component
public class TriggerScheduler {

    private static final Logger log = LoggerFactory.getLogger(TriggerScheduler.class);

    private final TriggerRuleRepository ruleRepository;
    private final TriggerExecutionService executionService;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "trigger-cron-scheduler");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<Long, ScheduledFuture<?>> futures = new ConcurrentHashMap<>();
    private long generation = 0L;

    public TriggerScheduler(TriggerRuleRepository ruleRepository, TriggerExecutionService executionService) {
        this.ruleRepository = ruleRepository;
        this.executionService = executionService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        reload();
    }

    /** 重建全部启用 CRON 规则调度；规则新增/修改/启停/删除后调用。查询失败时保留旧调度。 */
    public synchronized void reload() {
        List<TriggerRule> enabled;
        try {
            enabled = ruleRepository.findByEnabledTrueOrderByIdAsc();
        } catch (Exception e) {
            log.warn("加载 Cron 触发规则失败，保留现有调度: {}", e.getMessage());
            return;
        }
        generation++;
        for (ScheduledFuture<?> future : futures.values()) {
            future.cancel(false);
        }
        futures.clear();
        try {
            for (TriggerRule rule : enabled) {
                if (TriggerEventType.CRON.name().equals(rule.getEventType())) {
                    scheduleRule(rule, generation);
                }
            }
        } catch (Exception e) {
            log.warn("重建 Cron 触发调度失败: {}", e.getMessage());
        }
    }

    private void scheduleRule(TriggerRule rule, long gen) {
        CronExpression cron;
        try {
            cron = CronExpression.parse(rule.getCronExpression());
        } catch (Exception e) {
            log.warn("Cron 规则 {} 表达式非法，跳过调度: {}", rule.getId(), e.getMessage());
            return;
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(zone);
        LocalDateTime next = cron.next(now);
        if (next == null) {
            return;
        }
        long delay = Math.max(0L, Duration.between(now, next).toMillis());
        ScheduledFuture<?> future = executor.schedule(
                () -> fire(rule.getId(), rule.getCronExpression(), gen), delay, TimeUnit.MILLISECONDS);
        futures.put(rule.getId(), future);
        log.debug("已调度 Cron 规则 {} 下次执行 {}（{}）", rule.getId(), next, zone.getId());
    }

    private void fire(Long ruleId, String expression, long gen) {
        try {
            TriggerRule fresh = ruleRepository.findById(ruleId).orElse(null);
            if (fresh == null || !Boolean.TRUE.equals(fresh.getEnabled())
                    || !TriggerEventType.CRON.name().equals(fresh.getEventType())
                    || !Objects.equals(expression, fresh.getCronExpression())) {
                return;
            }
            TriggerEventContext ctx = new TriggerEventContext(fresh.getProjectId(), null, null, null,
                    "cron", null, null, "CRON " + fresh.getCronExpression());
            executionService.execute(fresh, "CRON", ctx, "cron", null);
        } catch (Exception e) {
            log.warn("Cron 规则 {} 触发异常（已忽略）: {}", ruleId, e.getMessage());
        } finally {
            try {
                synchronized (this) {
                    if (gen != generation) {
                        return;
                    }
                    TriggerRule latest = ruleRepository.findById(ruleId).orElse(null);
                    if (latest != null && Boolean.TRUE.equals(latest.getEnabled())
                            && TriggerEventType.CRON.name().equals(latest.getEventType())
                            && Objects.equals(expression, latest.getCronExpression())) {
                        scheduleRule(latest, gen);
                    }
                }
            } catch (Exception e) {
                log.warn("重新调度 Cron 规则 {} 失败: {}", ruleId, e.getMessage());
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        for (ScheduledFuture<?> future : futures.values()) {
            future.cancel(false);
        }
        futures.clear();
        executor.shutdownNow();
    }
}
