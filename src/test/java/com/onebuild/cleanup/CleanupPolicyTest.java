package com.onebuild.cleanup;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CleanupPolicyTest {

    private BranchCleanupPolicyRepository policyRepository;
    private ProjectRepository projectRepository;
    private AppProperties props;
    private BranchCleanupPolicyService service;

    @BeforeEach
    void setUp() {
        policyRepository = mock(BranchCleanupPolicyRepository.class);
        projectRepository = mock(ProjectRepository.class);
        props = new AppProperties();
        Project project = new Project();
        project.setId(3L);
        when(projectRepository.findById(3L)).thenReturn(Optional.of(project));
        when(policyRepository.findByProjectId(3L)).thenReturn(Optional.empty());
        service = new BranchCleanupPolicyService(policyRepository, projectRepository, props);
    }

    @Test
    void defaultsFollowExpectedContract() {
        Map<String, Object> view = service.getPolicy(3L);
        assertEquals(false, view.get("configured"));
        assertEquals(true, view.get("enabled"));
        assertEquals(30, view.get("retentionDays"));
        assertEquals("LAST_COMMIT_OR_LAST_USED", view.get("timeBasis"));
        assertEquals(List.of("DAILY"), view.get("triggerEvents"));
        assertEquals("DAILY", view.get("triggerEventsText"));
        assertEquals(20, view.get("keepLatestCount"));
        assertEquals("0 0 3 * * *", view.get("dailyCron"));
        assertEquals("^\\Qauto_merge/\\E.*", view.get("effectiveIncludeRegex"));
    }

    @Test
    void validationRejectsInvalidRangesRegexAndEnums() {
        assertThrows(ApiException.class, () -> service.validate(true, 0, "LAST_COMMIT", "", "", "MANUAL", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 3651, "LAST_COMMIT", "", "", "MANUAL", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "NOPE", "", "", "MANUAL", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "LAST_COMMIT", "[", "", "MANUAL", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "LAST_COMMIT", "", "(", "MANUAL", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "LAST_COMMIT", "", "", "", 10));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "LAST_COMMIT", "", "", "MANUAL", -1));
        assertThrows(ApiException.class, () -> service.validate(true, 30, "LAST_COMMIT", "", "", "MANUAL", 1001));
    }

    @Test
    void triggerEventsParseDedupsAndKeepsOrder() {
        List<CleanupTriggerEvent> events = CleanupTriggerEvent.parseList(
                List.of("DEPLOY_AFTER", "MANUAL", "DEPLOY_AFTER"));
        assertEquals(List.of(CleanupTriggerEvent.DEPLOY_AFTER, CleanupTriggerEvent.MANUAL), events);
        assertEquals(CleanupTimeBasis.LAST_USED, CleanupTimeBasis.parse("last_used"));
        assertThrows(ApiException.class, () -> CleanupTriggerEvent.parse("UNKNOWN"));
        assertThrows(ApiException.class, () -> CleanupTriggerEvent.parseList(List.of()));
    }

    @Test
    void savePolicyUpsertsWithValidationAndView() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("enabled", true);
        request.put("retentionDays", 45);
        request.put("timeBasis", "LAST_USED");
        request.put("includeRegex", "^auto_merge/.*");
        request.put("excludeRegex", "release");
        request.put("triggerEvents", "MANUAL,DAILY,MANUAL");
        request.put("keepLatestCount", 5);

        when(policyRepository.save(any(BranchCleanupPolicy.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        Map<String, Object> view = service.savePolicy(3L, request);

        assertEquals(true, view.get("configured"));
        assertEquals(45, view.get("retentionDays"));
        assertEquals("LAST_USED", view.get("timeBasis"));
        assertEquals(List.of("MANUAL", "DAILY"), view.get("triggerEvents"));
        assertEquals("MANUAL,DAILY", view.get("triggerEventsText"));
        assertEquals("^auto_merge/.*", view.get("effectiveIncludeRegex"));
        assertEquals(5, view.get("keepLatestCount"));
        verify(policyRepository).save(any(BranchCleanupPolicy.class));
    }

    @Test
    void updatePreservesOwnerAndCreatedAt() {
        BranchCleanupPolicy existing = new BranchCleanupPolicy();
        existing.setId(11L);
        existing.setProjectId(3L);
        existing.setOwnerId(99L);
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        existing.setEnabled(true);
        existing.setRetentionDays(30);
        existing.setTimeBasis("LAST_COMMIT");
        existing.setTriggerEvents("DEPLOY_AFTER");
        existing.setKeepLatestCount(10);
        when(policyRepository.findByProjectId(3L)).thenReturn(Optional.of(existing));
        when(policyRepository.save(any(BranchCleanupPolicy.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        BranchCleanupPolicyService.EffectivePolicy effective =
                service.validate(true, 20, "LAST_COMMIT", "", "", "DAILY", 0);
        assertTrue(effective.hasEvent("DAILY"));
        assertFalse(effective.hasEvent("MANUAL"));

        service.savePolicy(3L, Map.of("retentionDays", 20, "triggerEvents", "DAILY"));
        assertEquals(99L, existing.getOwnerId());
        assertEquals(LocalDateTime.of(2026, 1, 1, 0, 0), existing.getCreatedAt());
        assertEquals(20, existing.getRetentionDays());
        assertEquals("DAILY", existing.getTriggerEvents());
    }
}
