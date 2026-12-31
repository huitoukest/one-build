package com.onebuild.task;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TriggerEnvInjectionTest {

    @Test
    void injectsAllObTriggerVariables() {
        TaskOrchestrator orchestrator = new TaskOrchestrator(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        MergeTask task = new MergeTask();
        task.setTriggerSource("WEBHOOK");
        task.setTriggerEventType("PUSH");
        task.setTriggerRuleId(123456789012345678L);
        task.setTriggerRuleName("push-feature");
        task.setTriggerBranch("feature/login");
        task.setTriggerTag("v1.0.0");
        task.setTriggerCommitSha("a1b2c3d4");
        task.setTriggerActor("alice");
        task.setTriggerMrId("42");
        task.setTriggerDeliveryId("delivery-1");
        task.setTriggerParams("{\"changeId\":\"CHG-1\"}");
        task.setTriggerRevision(42L);
        task.setTriggerChangedPaths("[\"/branches/a1/x.md\"]");

        Map<String, String> env = new HashMap<>();
        orchestrator.injectTriggerVars(env, task);

        assertEquals("WEBHOOK", env.get("OB_TRIGGER_SOURCE"));
        assertEquals("PUSH", env.get("OB_TRIGGER_EVENT"));
        assertEquals("42", env.get("OB_TRIGGER_REVISION"));
        assertEquals("[\"/branches/a1/x.md\"]", env.get("OB_TRIGGER_CHANGED_PATHS"));
        assertEquals("123456789012345678", env.get("OB_TRIGGER_RULE_ID"));
        assertEquals("push-feature", env.get("OB_TRIGGER_RULE_NAME"));
        assertEquals("feature/login", env.get("OB_TRIGGER_BRANCH"));
        assertEquals("v1.0.0", env.get("OB_TRIGGER_TAG"));
        assertEquals("a1b2c3d4", env.get("OB_TRIGGER_COMMIT_SHA"));
        assertEquals("alice", env.get("OB_TRIGGER_ACTOR"));
        assertEquals("42", env.get("OB_TRIGGER_MR_ID"));
        assertEquals("delivery-1", env.get("OB_TRIGGER_DELIVERY_ID"));
        assertEquals("{\"changeId\":\"CHG-1\"}", env.get("OB_TRIGGER_PARAMS"));
    }

    @Test
    void nullTriggerFieldsBecomeEmptyStrings() {
        TaskOrchestrator orchestrator = new TaskOrchestrator(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        Map<String, String> env = new HashMap<>();
        orchestrator.injectTriggerVars(env, new MergeTask());

        assertEquals("", env.get("OB_TRIGGER_SOURCE"));
        assertEquals("", env.get("OB_TRIGGER_EVENT"));
        assertEquals("", env.get("OB_TRIGGER_RULE_ID"));
        assertEquals("", env.get("OB_TRIGGER_RULE_NAME"));
        assertEquals("", env.get("OB_TRIGGER_BRANCH"));
        assertEquals("", env.get("OB_TRIGGER_TAG"));
        assertEquals("", env.get("OB_TRIGGER_COMMIT_SHA"));
        assertEquals("", env.get("OB_TRIGGER_ACTOR"));
        assertEquals("", env.get("OB_TRIGGER_MR_ID"));
        assertEquals("", env.get("OB_TRIGGER_DELIVERY_ID"));
        assertEquals("", env.get("OB_TRIGGER_PARAMS"));
        assertEquals("", env.get("OB_TRIGGER_REVISION"));
        assertEquals("", env.get("OB_TRIGGER_CHANGED_PATHS"));
    }
}
