package com.onebuild;

import com.onebuild.audit.AuditService;
import com.onebuild.cleanup.BranchCleanupPolicyRepository;
import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.common.OwnerService;
import com.onebuild.common.SnowflakeIdGenerator;
import com.onebuild.config.AppProperties;
import com.onebuild.credential.Credential;
import com.onebuild.credential.CredentialRepository;
import com.onebuild.environment.Environment;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.ownership.OwnershipService;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.svn.SvnChangedPath;
import com.onebuild.svn.SvnService;
import com.onebuild.task.TriggerParamsService;
import com.onebuild.token.TriggerToken;
import com.onebuild.token.TriggerTokenRepository;
import com.onebuild.token.TriggerTokenService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import com.onebuild.trigger.TriggerStepRepository;
import com.onebuild.triggerrule.TriggerExecutionService;
import com.onebuild.triggerrule.TriggerHistory;
import com.onebuild.triggerrule.TriggerHistoryService;
import com.onebuild.triggerrule.TriggerRule;
import com.onebuild.triggerrule.TriggerRuleMatcher;
import com.onebuild.triggerrule.TriggerRuleRepository;
import com.onebuild.triggerrule.TriggerScheduler;
import com.onebuild.triggerrule.WebhookDeliveryRepository;
import com.onebuild.verify.HttpProbeClient;
import com.onebuild.webhook.SvnTriggerService;
import com.onebuild.webhook.WebhookEvent;
import com.onebuild.webhook.WebhookPayloadParser;
import com.onebuild.webhook.WebhookService;
import com.onebuild.webhook.WebhookSignatures;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Sprint 2.8 闭环审计修复聚焦单测补齐（原 Sprint28ClosureFixTest 被其他迭代重写后恢复）：
 * P1-1 未绑定规则归属、P1-2 令牌归属与级联、P1-3 SVN 基线连续性、
 * P2-5 Webhook 早退验签、P2-6 Cron 调度失败保留、P2-7 系统引用冲突、P2-9 摘要截断。
 */
class Sprint28AuditFixTest {

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(target);
    }

    private static Project project(long id, long owner) {
        Project p = new Project();
        p.setId(id);
        p.setOwnerId(owner);
        return p;
    }

    private static Environment environment(long id, long owner) {
        Environment e = new Environment();
        e.setId(id);
        e.setOwnerId(owner);
        return e;
    }

    private static TriggerToken token(long id, String scopeType, Long scopeId, long owner) {
        TriggerToken t = new TriggerToken();
        t.setId(id);
        t.setScopeType(scopeType);
        t.setScopeId(scopeId);
        t.setOwnerId(owner);
        return t;
    }

    // --------------------------------------------------------------- P1-1

    @Test
    void unboundRuleAllowedOnlyForSystemOrMatchingOwner() {
        TriggerRule system = new TriggerRule();
        system.setOwnerId(0L);
        TriggerRule legacyNull = new TriggerRule();
        TriggerRule adminA = new TriggerRule();
        adminA.setOwnerId(1L);

        assertTrue(TriggerRuleMatcher.unboundRuleAllowed(system, project(10, 2)));
        assertTrue(TriggerRuleMatcher.unboundRuleAllowed(legacyNull, project(10, 2)));
        assertTrue(TriggerRuleMatcher.unboundRuleAllowed(adminA, project(10, 1)));
        assertFalse(TriggerRuleMatcher.unboundRuleAllowed(adminA, project(10, 2)));
        assertFalse(TriggerRuleMatcher.unboundRuleAllowed(adminA, null));
    }

    // --------------------------------------------------------------- P2-6

    @Test
    void schedulerReloadKeepsOldScheduleOnQueryFailureAndRestoresAfterRecovery() throws Exception {
        TriggerRuleRepository repo = mock(TriggerRuleRepository.class);
        TriggerExecutionService exec = mock(TriggerExecutionService.class);
        TriggerScheduler scheduler = new TriggerScheduler(repo, exec);
        when(repo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of());
        scheduler.reload();
        assertEquals(1L, (Long) field(scheduler, "generation"));

        ScheduledFuture<?> existing = mock(ScheduledFuture.class);
        Map<Long, ScheduledFuture<?>> futures = field(scheduler, "futures");
        futures.put(7L, existing);
        when(repo.findByEnabledTrueOrderByIdAsc()).thenThrow(new IllegalStateException("db down"));
        scheduler.reload();
        verify(existing, never()).cancel(any(Boolean.class));
        assertEquals(1L, (Long) field(scheduler, "generation"));
        assertTrue(futures.containsKey(7L));

        // 查询恢复后重建调度并取消旧 generation 的 future
        TriggerRule cronRule = new TriggerRule();
        cronRule.setId(88L);
        cronRule.setEventType("CRON");
        cronRule.setCronExpression("0 0 4 * * *");
        cronRule.setEnabled(true);
        org.mockito.Mockito.doReturn(List.of(cronRule)).when(repo).findByEnabledTrueOrderByIdAsc();
        scheduler.reload();
        assertEquals(2L, (Long) field(scheduler, "generation"));
        verify(existing).cancel(false);
        assertFalse(futures.containsKey(7L));
        assertTrue(futures.containsKey(88L));
        scheduler.shutdown();
    }

    // --------------------------------------------------------------- P2-9

    @Test
    void probeExcerptScrubsSecretsThenTruncatesTo500Chars() {
        String secret = "SECRET-VALUE-123456";
        String body = "A".repeat(800) + secret + "B".repeat(800);
        String excerpt = HttpProbeClient.excerpt(body, List.of(secret));
        assertTrue(excerpt.length() <= 500, "摘要长度=" + excerpt.length());
        assertFalse(excerpt.contains(secret));

        String lateSecretBody = "C".repeat(1200) + secret;
        String late = HttpProbeClient.excerpt(lateSecretBody, List.of(secret));
        assertTrue(late.length() <= 500);
        assertFalse(late.contains(secret));
        assertNull(HttpProbeClient.excerpt(null, List.of(secret)));
    }

    // --------------------------------------------------------------- P1-2

    @Test
    void effectiveTokensEnforcesScopedResourceOwnership() {
        TriggerTokenRepository repo = mock(TriggerTokenRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        EnvironmentRepository environmentRepository = mock(EnvironmentRepository.class);
        TriggerTokenService service = new TriggerTokenService(repo, mock(CryptoService.class),
                mock(OwnerService.class), mock(AuditService.class), mock(SnowflakeIdGenerator.class),
                projectRepository, environmentRepository);
        TriggerToken global = token(1L, "GLOBAL", null, 0L);
        TriggerToken goodProject = token(2L, "PROJECT", 10L, 1L);
        TriggerToken crossProject = token(3L, "PROJECT", 10L, 2L);
        TriggerToken crossEnv = token(4L, "ENVIRONMENT", 20L, 2L);
        TriggerToken missingScope = token(5L, "ENVIRONMENT", 99L, 1L);
        when(repo.findAll()).thenReturn(List.of(global, goodProject, crossProject, crossEnv, missingScope));
        when(projectRepository.findById(10L)).thenReturn(java.util.Optional.of(project(10, 1)));
        when(environmentRepository.findById(20L)).thenReturn(java.util.Optional.of(environment(20, 1)));
        when(environmentRepository.findById(99L)).thenReturn(java.util.Optional.empty());

        assertEquals(List.of(2L), service.effectiveTokens(10L, null).stream().map(TriggerToken::getId).toList());
        assertEquals(List.of(2L), service.effectiveTokens(10L, 20L).stream().map(TriggerToken::getId).toList());
        assertEquals(List.of(1L), service.effectiveTokens(null, null).stream().map(TriggerToken::getId).toList());
    }

    @Test
    void ownershipTransferCascadesTokensAndEnforcesReferences() {
        OwnerService ownerService = mock(OwnerService.class);
        when(ownerService.ownerName(any())).thenReturn("owner");
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        EnvironmentRepository environmentRepository = mock(EnvironmentRepository.class);
        CredentialRepository credentialRepository = mock(CredentialRepository.class);
        TriggerConfigRepository configRepository = mock(TriggerConfigRepository.class);
        TriggerStepRepository stepRepository = mock(TriggerStepRepository.class);
        BranchCleanupPolicyRepository policyRepository = mock(BranchCleanupPolicyRepository.class);
        TriggerRuleRepository ruleRepository = mock(TriggerRuleRepository.class);
        TriggerTokenRepository tokenRepository = mock(TriggerTokenRepository.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuditService auditService = mock(AuditService.class);
        OwnershipService service = new OwnershipService(ownerService, projectRepository, environmentRepository,
                credentialRepository, configRepository, stepRepository, policyRepository, ruleRepository,
                tokenRepository, jdbcTemplate, auditService);

        Project p = project(10, 1);
        TriggerConfig cfg = new TriggerConfig();
        cfg.setProjectId(10L);
        cfg.setEnvironmentId(20L);
        when(projectRepository.findById(10L)).thenReturn(java.util.Optional.of(p));
        when(configRepository.findByProjectIdAndDeleteBatchIdOrderByIdAsc(10L, 0L)).thenReturn(List.of(cfg));
        when(ruleRepository.findByProjectId(10L)).thenReturn(List.of());
        when(environmentRepository.findById(20L)).thenReturn(java.util.Optional.of(environment(20, 1)));
        when(configRepository.findByProjectId(10L)).thenReturn(List.of());
        when(policyRepository.findByProjectId(10L)).thenReturn(java.util.Optional.empty());
        TriggerToken projectToken = token(100L, "PROJECT", 10L, 1L);
        TriggerToken envToken = token(101L, "ENVIRONMENT", 20L, 1L);
        when(tokenRepository.findByScopeTypeAndScopeId("PROJECT", 10L)).thenReturn(List.of(projectToken));
        when(tokenRepository.findByScopeTypeAndScopeId("ENVIRONMENT", 20L)).thenReturn(List.of(envToken));

        service.transfer("PROJECT", 10L, 2L);
        assertEquals(2L, projectToken.getOwnerId());
        assertEquals(2L, envToken.getOwnerId());
        verify(auditService, times(2))
                .record(eq("TRANSFER"), eq("TRIGGER_TOKEN"), anyString(), anyString());

        p.setOwnerId(1L);
        TriggerToken scoped = token(200L, "PROJECT", 10L, 1L);
        when(tokenRepository.findById(200L)).thenReturn(java.util.Optional.of(scoped));
        ApiException conflict = assertThrows(ApiException.class,
                () -> service.transfer("TRIGGER_TOKEN", 200L, 2L));
        assertEquals("OWNER_REFERENCE_CONFLICT", conflict.getCode());
        assertEquals(409, conflict.getHttpStatus());

        // P2-7：系统归属凭证被普通管理员项目引用时，移交至另一管理员必须冲突
        Credential systemCred = new Credential();
        systemCred.setId(50L);
        systemCred.setOwnerId(0L);
        when(credentialRepository.findById(50L)).thenReturn(java.util.Optional.of(systemCred));
        when(projectRepository.findByCredentialIdAndDeletedAtIsNull(50L)).thenReturn(List.of(project(10, 1)));
        when(environmentRepository.findByTargetCredentialIdAndDeletedAtIsNull(50L)).thenReturn(List.of());
        ApiException credConflict = assertThrows(ApiException.class,
                () -> service.transfer("CREDENTIAL", 50L, 2L));
        assertEquals("OWNER_REFERENCE_CONFLICT", credConflict.getCode());
    }

    // --------------------------------------------------------------- P1-3

    @Test
    void svnHookDoesNotAdvanceBaselineOnGapOrDuplicate() {
        SvnService svnService = mock(SvnService.class);
        TriggerTokenService tokenService = mock(TriggerTokenService.class);
        TriggerRuleRepository ruleRepository = mock(TriggerRuleRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TriggerHistoryService historyService = mock(TriggerHistoryService.class);
        TriggerExecutionService executionService = mock(TriggerExecutionService.class);
        WebhookDeliveryRepository deliveryRepository = mock(WebhookDeliveryRepository.class);
        SnowflakeIdGenerator idGenerator = mock(SnowflakeIdGenerator.class);
        AppProperties props = new AppProperties();
        SvnTriggerService service = new SvnTriggerService(svnService, tokenService, ruleRepository,
                projectRepository, historyService, executionService, deliveryRepository,
                idGenerator, props, new TriggerParamsService());

        Project p = project(10, 1);
        p.setSvnLastRevision(5L);
        TriggerRule rule = new TriggerRule();
        rule.setId(1L);
        rule.setEventType("SVN_COMMIT");
        rule.setProjectId(10L);
        rule.setEnvironmentId(20L);
        rule.setEnabled(true);
        rule.setSourceBranches("/branches/a1");
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(rule));
        when(tokenService.effectiveTokens(any(), any())).thenReturn(List.of());
        when(deliveryRepository.existsByProviderAndDeliveryId(anyString(), anyString())).thenReturn(false);
        when(idGenerator.nextId()).thenReturn(9001L);
        when(historyService.record(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    TriggerHistory h = new TriggerHistory();
                    h.setResult(inv.getArgument(7));
                    return h;
                });
        when(historyService.view(any())).thenAnswer(inv ->
                Map.of("result", ((TriggerHistory) inv.getArgument(0)).getResult()));
        when(executionService.execute(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            TriggerHistory h = new TriggerHistory();
            h.setResult("TASK_CREATED");
            return h;
        });

        List<SvnChangedPath> paths = List.of(new SvnChangedPath("/branches/a1/a,b.txt", "A", "file"));
        // 基线 r5 收到乱序 r7 → 不得推进
        service.processPolledRevision(p, new com.onebuild.svn.SvnRevision(7L, "alice",
                LocalDateTime.now(), "gap", paths));
        assertEquals(5L, p.getSvnLastRevision());
        verify(projectRepository, never()).save(any(Project.class));

        // 连续 r6 → 推进到 r6
        service.processPolledRevision(p, new com.onebuild.svn.SvnRevision(6L, "alice",
                LocalDateTime.now(), "next", paths));
        assertEquals(6L, p.getSvnLastRevision());
        verify(projectRepository).save(p);

        // 重复投递 → 不推进
        p.setSvnLastRevision(5L);
        when(deliveryRepository.existsByProviderAndDeliveryId("svn", "10:8")).thenReturn(true);
        service.processPolledRevision(p, new com.onebuild.svn.SvnRevision(8L, "alice",
                LocalDateTime.now(), "dup", paths));
        assertEquals(5L, p.getSvnLastRevision());
    }

    // --------------------------------------------------------------- P2-5

    @Test
    void webhookEarlyExitsRequireValidSignature() throws Exception {
        WebhookPayloadParser parser = mock(WebhookPayloadParser.class);
        TriggerTokenService tokenService = mock(TriggerTokenService.class);
        TriggerRuleRepository ruleRepository = mock(TriggerRuleRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        TriggerHistoryService historyService = mock(TriggerHistoryService.class);
        TriggerExecutionService executionService = mock(TriggerExecutionService.class);
        WebhookDeliveryRepository deliveryRepository = mock(WebhookDeliveryRepository.class);
        SnowflakeIdGenerator idGenerator = mock(SnowflakeIdGenerator.class);
        AppProperties props = new AppProperties();
        WebhookService service = new WebhookService(parser, tokenService, ruleRepository, projectRepository,
                historyService, executionService, deliveryRepository, idGenerator, props);

        Project p = project(10, 1);
        p.setRepoUrl("https://example.com/repo.git");
        TriggerRule rule = new TriggerRule();
        rule.setId(1L);
        rule.setProjectId(10L);
        rule.setEnvironmentId(20L);
        rule.setEventType("PUSH");
        rule.setBranchFilter("feature/*");
        rule.setEnabled(true);
        TriggerToken envToken = token(1L, "ENVIRONMENT", 20L, 1L);
        when(tokenService.effectiveTokens(any(), any())).thenReturn(List.of(envToken));
        when(tokenService.decrypt(envToken)).thenReturn("secret");
        when(projectRepository.findByDeletedAtIsNullOrderByIdDesc()).thenReturn(List.of(p));
        when(ruleRepository.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(rule));
        when(historyService.record(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    TriggerHistory h = new TriggerHistory();
                    h.setResult(inv.getArgument(7));
                    return h;
                });
        when(historyService.view(any())).thenAnswer(inv ->
                Map.of("result", ((TriggerHistory) inv.getArgument(0)).getResult()));

        String autoBody = "{\"branch\":\"auto_merge/loop\"}";
        String unmatchedBody = "{\"branch\":\"other/branch\"}";
        WebhookEvent autoEvent = new WebhookEvent("github", "d1", "PUSH",
                "https://example.com/repo.git", "repo", "auto_merge/loop", null, "sha",
                "alice", null, null, null, null, "summary", null);
        WebhookEvent unmatchedEvent = new WebhookEvent("github", "d2", "PUSH",
                "https://example.com/repo.git", "repo", "other/branch", null, "sha",
                "alice", null, null, null, null, "summary", null);
        when(parser.parse(eq("github"), any(), any()))
                .thenAnswer(inv -> ((String) inv.getArguments()[2]).contains("auto_merge") ? autoEvent : unmatchedEvent);

        ApiException noSig = assertThrows(ApiException.class,
                () -> service.handle("github", Map.of(), autoBody));
        assertEquals(401, noSig.getHttpStatus());
        assertEquals("SIGNATURE_FAILED", ((Map<?, ?>) noSig.getData()).get("result"));
        verify(historyService, never()).record(any(), any(), any(), any(), any(), any(), any(),
                eq("IGNORED"), any(), any(), any());
        verify(executionService, never()).execute(any(), any(), any(), any(), any());

        ApiException badSig = assertThrows(ApiException.class,
                () -> service.handle("github", Map.of("X-Hub-Signature-256", "sha256=bad"), unmatchedBody));
        assertEquals(401, badSig.getHttpStatus());
        assertEquals("SIGNATURE_FAILED", ((Map<?, ?>) badSig.getData()).get("result"));
        verify(historyService, never()).record(any(), any(), any(), any(), any(), any(), any(),
                eq("UNMATCHED"), any(), any(), any());

        Map<String, Object> ignored = service.handle("github", Map.of("X-Hub-Signature-256",
                "sha256=" + WebhookSignatures.hmacSha256Hex("secret", autoBody)), autoBody);
        assertEquals("IGNORED", ignored.get("status"));
        Map<String, Object> unmatched = service.handle("github", Map.of("X-Hub-Signature-256",
                "sha256=" + WebhookSignatures.hmacSha256Hex("secret", unmatchedBody)), unmatchedBody);
        assertEquals("UNMATCHED", unmatched.get("status"));
    }
}
