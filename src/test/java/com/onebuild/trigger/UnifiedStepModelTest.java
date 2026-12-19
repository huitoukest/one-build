package com.onebuild.trigger;

import com.onebuild.common.ApiException;
import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import com.onebuild.task.TaskEnums;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 统一步骤模型：排序/重算/内置种子与保护/排序值校验/resolvePlan（REQ-1/3/9）。 */
@SpringBootTest(properties = {
        "one-build.workspace.root=target/test-home-unified-model/workspace-root",
        "logging.file.name=target/test-home-unified-model/logs/one-build.log",
        "test.context=unified-model"})
class UnifiedStepModelTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-unified-model").toAbsolutePath().normalize();
            if (Files.exists(home)) {
                try (Stream<Path> walk = Files.walk(home)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try {
                            p.toFile().setWritable(true);
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
            Files.createDirectories(home);
            System.setProperty("one-build.home", home.toString());
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Autowired
    private StepCatalogService catalog;
    @Autowired
    private TriggerStepRepository stepRepository;
    @Autowired
    private TriggerConfigRepository configRepository;
    @Autowired
    private ProjectRepository projectRepository;

    private TriggerConfig config;
    private Project project;

    @BeforeEach
    void setUp() {
        project = new Project();
        project.setName("model-" + System.nanoTime());
        project.setRepoUrl("target/test-home-unified-model/repo-" + System.nanoTime());
        project.setRepoType("FILE_PATH");
        project.setBaseBranch("master");
        project.setAutoPush(true);
        project.setEnabled(true);
        project.setDeleteBatchId(0L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projectRepository.saveAndFlush(project);
        config = new TriggerConfig();
        config.setProjectId(project.getId());
        config.setEnvironmentId(1L);
        config.setEnabled(true);
        config.setOverallTimeoutSeconds(120);
        config.setDeleteBatchId(0L);
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        config = configRepository.saveAndFlush(config);
    }

    @Test
    void ensureBuiltinsIsIdempotentAndExactlyThree() {
        catalog.ensureBuiltins(config.getId());
        catalog.ensureBuiltins(config.getId());
        List<TriggerStep> builtins = stepRepository
                .findByTriggerConfigIdAndDeleteBatchIdAndBuiltinKeyIsNotNull(config.getId(), 0L);
        assertEquals(3, builtins.size());
        assertEquals(10, builtins.stream()
                .filter(s -> BuiltinStepKeys.AUTO_CHECK_OR_PULL.equals(s.getBuiltinKey())).findFirst()
                .orElseThrow().getSortValue());
        assertEquals(20, builtins.stream()
                .filter(s -> BuiltinStepKeys.AUTO_MERGE_LOCAL.equals(s.getBuiltinKey())).findFirst()
                .orElseThrow().getSortValue());
        assertEquals(30, builtins.stream()
                .filter(s -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(s.getBuiltinKey())).findFirst()
                .orElseThrow().getSortValue());
        assertEquals(List.of(0, 1, 2), catalog.activeSorted(config.getId()).stream()
                .map(TriggerStep::getStepIndex).toList());
    }

    @Test
    void recomputeUsesCategorySortValueIdAndRecoversFromTemps() {
        step("legacy-user", TaskEnums.StepCategory.CUSTOM.code(), 500, 900);
        step("pre", TaskEnums.StepCategory.PRE.code(), 0, 901);
        step("post", TaskEnums.StepCategory.POST.code(), 0, 902);
        catalog.ensureBuiltins(config.getId());
        catalog.recomputeStepIndex(config.getId());
        List<TriggerStep> sorted = catalog.activeSorted(config.getId());
        assertEquals(6, sorted.size());
        assertEquals("pre", sorted.get(0).getName());
        assertTrue(sorted.get(1).getBuiltinKey() != null);
        assertTrue(sorted.get(2).getBuiltinKey() != null);
        assertTrue(sorted.get(3).getBuiltinKey() != null);
        assertEquals("legacy-user", sorted.get(4).getName());
        assertEquals("post", sorted.get(5).getName());
        assertEquals(List.of(0, 1, 2, 3, 4, 5), sorted.stream().map(TriggerStep::getStepIndex).toList());
    }

    @Test
    void sortValueAndCategoryValidation() {
        assertEquals(0, catalog.validateSortValue(null, 0));
        assertEquals(1000, catalog.validateSortValue(1000, 0));
        assertThrows(ApiException.class, () -> catalog.validateSortValue(-1, 0));
        assertThrows(ApiException.class, () -> catalog.validateSortValue(1001, 0));
        assertEquals(3, catalog.validateUserCategory(null, 3));
        assertTrue(catalog.validateUserCategory(1, 3) == 1);
        assertThrows(ApiException.class, () -> catalog.validateUserCategory(2, 3));
    }

    @Test
    void builtinOrderConstraintEnforced() {
        catalog.ensureBuiltins(config.getId());
        TriggerStep auto3 = stepRepository.findByTriggerConfigIdAndBuiltinKeyAndDeleteBatchId(
                config.getId(), BuiltinStepKeys.AUTO_PUSH_REMOTE, 0L).orElseThrow();
        assertThrows(ApiException.class, () -> catalog.updateBuiltin(config.getId(), auto3, 5));
        // 合法：把 AUTO1 调到 0（仍 <= 20 <= 30）
        TriggerStep auto1 = stepRepository.findByTriggerConfigIdAndBuiltinKeyAndDeleteBatchId(
                config.getId(), BuiltinStepKeys.AUTO_CHECK_OR_PULL, 0L).orElseThrow();
        catalog.updateBuiltin(config.getId(), auto1, 0);
        assertEquals(0, stepRepository.findById(auto1.getId()).orElseThrow().getSortValue());
    }

    @Test
    void resolvePlanFiltersDisabledAndAppliesAuto3OnlyForRemoteWithSources() {
        catalog.ensureBuiltins(config.getId());
        TriggerStep disabled = step("disabled", TaskEnums.StepCategory.CUSTOM.code(), 10, 900);
        disabled.setEnabled(false);
        stepRepository.save(disabled);
        step("post", TaskEnums.StepCategory.POST.code(), 10, 901);
        // FILE_PATH + 无来源：AUTO3 不纳入；禁用步骤不纳入
        List<StepCatalogService.PlannedStep> plan = catalog.resolvePlan(config, project, false);
        assertEquals(3, plan.size()); // AUTO1, AUTO2, post（AUTO3/禁用步骤排除）
        assertFalse(plan.stream().anyMatch(p -> BuiltinStepKeys.AUTO_PUSH_REMOTE.equals(p.builtinKey())));
        assertEquals(List.of(0, 1, 2), plan.stream()
                .map(StepCatalogService.PlannedStep::executionIndex).toList());
    }

    private TriggerStep step(String name, int category, int sort, int index) {
        TriggerStep step = new TriggerStep();
        step.setTriggerConfigId(config.getId());
        step.setStepIndex(index);
        step.setStepCategory(category);
        step.setSortValue(sort);
        step.setName(name);
        step.setStepType("SCRIPT");
        step.setConfigJson("{}");
        step.setWorkdir(".");
        step.setEnvJson("{}");
        step.setTimeoutSeconds(60);
        step.setPollIntervalSeconds(0);
        step.setEnabled(true);
        step.setDeleteBatchId(0L);
        step.setCreatedAt(LocalDateTime.now());
        step.setUpdatedAt(LocalDateTime.now());
        return stepRepository.saveAndFlush(step);
    }
}
