package com.onebuild;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.svn.SvnChangedPath;
import com.onebuild.svn.SvnRevision;
import com.onebuild.svn.SvnService;
import com.onebuild.task.MergeTask;
import com.onebuild.task.MergeTaskRepository;
import com.onebuild.task.ProjectLock;
import com.onebuild.task.ProjectLockRepository;
import com.onebuild.task.ProjectLockService;
import com.onebuild.task.TriggerParamsService;
import com.onebuild.token.TriggerToken;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.triggerrule.TriggerEventType;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryService;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleRepository;
import com.onebuild.triggerrule.WebhookDelivery;
import com.onebuild.triggerrule.WebhookDeliveryRepository;
import com.onebuild.triggerrule.TriggerExecutionService;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.webhook.SvnTriggerService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 独立验收 P2 闭环：无锁 RUNNING 孤儿不阻塞队头提升；SVN 首次 hook 建立 null 轮询基线。 */
class Sprint28ClosureFixTest {

    @Test
    void promoteQueuedIgnoresLocklessRunningOrphans() {
        MergeTaskRepository taskRepository = mock(MergeTaskRepository.class);
        ProjectLockRepository lockRepository = mock(ProjectLockRepository.class);
        ProjectLockService lockService = new ProjectLockService(taskRepository, lockRepository);

        MergeTask queued = new MergeTask();
        queued.setId(200L);
        queued.setProjectId(7L);
        queued.setStatus("QUEUED");
        queued.setCreatedBy(3L);

        when(taskRepository.findByIdForUpdate(200L)).thenReturn(Optional.of(queued));
        when(lockRepository.findById(7L)).thenReturn(Optional.empty());
        // 模拟库中仍存在无锁 RUNNING 孤儿（若 promoteQueued 仍做该查询，将返回 true 阻止提升）
        when(taskRepository.existsByProjectIdAndStatusIn(eq(7L), any())).thenReturn(true);

        assertTrue(lockService.promoteQueued(200L), "无锁时应提升 QUEUED 队头，不被 RUNNING 孤儿阻塞");
        assertEquals("PENDING", queued.getStatus());
        verify(taskRepository, never()).existsByProjectIdAndStatusIn(eq(7L), any());
        ArgumentCaptor<ProjectLock> savedLock = ArgumentCaptor.forClass(ProjectLock.class);
        verify(lockRepository).saveAndFlush(savedLock.capture());
        assertEquals(200L, savedLock.getValue().getTaskId());
        assertEquals(7L, savedLock.getValue().getProjectId());
        assertEquals(3L, savedLock.getValue().getAcquiredBy());

        // 有锁时仍拒绝提升
        when(lockRepository.findById(7L)).thenReturn(Optional.of(savedLock.getValue()));
        assertFalse(lockService.promoteQueued(200L));
    }

    @Test
    void svnHookEstablishesNullBaselineAndOnlyAdvancesConsecutiveRevisions() throws Exception {
        SvnService svnService = mock(SvnService.class);
        TriggerTokenService tokenService = mock(TriggerTokenService.class);
        TriggerRuleRepository ruleRepository = mock(TriggerRuleRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TriggerHistoryService historyService = mock(TriggerHistoryService.class);
        TriggerExecutionService executionService = mock(TriggerExecutionService.class);
        WebhookDeliveryRepository deliveryRepository = mock(WebhookDeliveryRepository.class);
        SnowflakeIdGenerator idGenerator = mock(SnowflakeIdGenerator.class);

        Project project = new Project();
        project.setId(42L);
        project.setName("svn-closure");
        project.setRepoType("SVN");
        project.setRepoUrl("file:///svn-closure");
        project.setSvnLastRevision(null);
        when(projectRepository.findById(42L)).thenReturn(Optional.of(project));
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(project));

        TriggerToken token = new TriggerToken();
        token.setId(100L);
        token.setName("tok");
        token.setScopeType("GLOBAL");
        when(tokenService.authenticateBearer("Bearer tok")).thenReturn(token);
        when(tokenService.effectiveTokens(42L, null)).thenReturn(List.of(token));

        TriggerRule rule = new TriggerRule();
        rule.setId(500L);
        rule.setName("svn-rule");
        rule.setProjectId(42L);
        rule.setEnvironmentId(null);
        rule.setEventType(TriggerEventType.SVN_COMMIT.name());
        rule.setSourceBranches("");
        rule.setEnabled(true);
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(rule));

        TriggerHistory history = new TriggerHistory();
        history.setId(900L);
        when(historyService.record(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(history);
        when(historyService.view(any())).thenAnswer(inv -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("result", "TASK_CREATED");
            return view;
        });
        when(executionService.execute(any(), any(), any(), any(), any())).thenReturn(history);
        when(deliveryRepository.existsByProviderAndDeliveryId(eq("svn"), any())).thenReturn(false);
        when(idGenerator.nextId()).thenReturn(1000L, 1001L, 1002L, 1003L);

        List<SvnChangedPath> changes = List.of(new SvnChangedPath("/trunk/a.txt", "A", "file"));
        SvnTriggerService service = new SvnTriggerService(svnService, tokenService, ruleRepository,
                projectRepository, historyService, executionService, deliveryRepository,
                idGenerator, new AppProperties(), new TriggerParamsService());

        // 首次 hook（基线 null）建立基线 = revision
        when(svnService.logRevision(project, 5L))
                .thenReturn(new SvnRevision(5L, "alice", LocalDateTime.now(), "r5", changes));
        Map<String, String> headers = Map.of("Authorization", "Bearer tok");
        service.handleHook(headers, hookBody(42L, 5L));
        assertEquals(5L, project.getSvnLastRevision(), "null 基线首次 hook 应建立基线");

        // 不连续 revision 不推进；重复投递也不推进
        when(svnService.logRevision(project, 7L))
                .thenReturn(new SvnRevision(7L, "alice", LocalDateTime.now(), "r7", changes));
        service.handleHook(headers, hookBody(42L, 7L));
        assertEquals(5L, project.getSvnLastRevision(), "乱序修订不得推进基线");
        service.handleHook(headers, hookBody(42L, 7L));
        assertEquals(5L, project.getSvnLastRevision(), "重复投递不得推进基线");

        // 连续 revision 推进
        when(svnService.logRevision(project, 6L))
                .thenReturn(new SvnRevision(6L, "alice", LocalDateTime.now(), "r6", changes));
        service.handleHook(headers, hookBody(42L, 6L));
        assertEquals(6L, project.getSvnLastRevision());

        // 无匹配规则/candidates 为空时也不应推进基线
        when(svnService.logRevision(project, 9L))
                .thenReturn(new SvnRevision(9L, "alice", LocalDateTime.now(), "r9", changes));
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of());
        service.handleHook(headers, hookBody(42L, 9L));
        assertEquals(6L, project.getSvnLastRevision(), "无匹配规则不得推进基线");
    }

    private static String hookBody(long projectId, long revision) {
        return "{\"projectId\":" + projectId + ",\"revision\":" + revision + "}";
    }
}
