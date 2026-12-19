package com.onebuild.trigger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TriggerStepRepository extends JpaRepository<TriggerStep, Long> {

    List<TriggerStep> findByTriggerConfigIdAndDeleteBatchIdOrderByStepIndexAsc(
            Long triggerConfigId, Long deleteBatchId);

    /** 统一排序公式：(stepCategory ASC, sortValue ASC, id ASC)。 */
    List<TriggerStep> findByTriggerConfigIdAndDeleteBatchIdOrderByStepCategoryAscSortValueAscIdAsc(
            Long triggerConfigId, Long deleteBatchId);

    Optional<TriggerStep> findByTriggerConfigIdAndStepIndexAndDeleteBatchId(
            Long triggerConfigId, Integer stepIndex, Long deleteBatchId);

    List<TriggerStep> findByTriggerConfigIdOrderByStepIndexAsc(Long triggerConfigId);

    Optional<TriggerStep> findByTriggerConfigIdAndBuiltinKeyAndDeleteBatchId(
            Long triggerConfigId, String builtinKey, Long deleteBatchId);

    List<TriggerStep> findByTriggerConfigIdAndDeleteBatchIdAndBuiltinKeyIsNotNull(
            Long triggerConfigId, Long deleteBatchId);
}
