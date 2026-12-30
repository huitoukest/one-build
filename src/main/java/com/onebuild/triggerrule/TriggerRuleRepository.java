package com.onebuild.triggerrule;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.Optional;

public interface TriggerRuleRepository extends JpaRepository<TriggerRule, Long> {

    Optional<TriggerRule> findByConditionKey(String conditionKey);

    boolean existsByConditionKey(String conditionKey);

    List<TriggerRule> findByEnabledTrueOrderByIdAsc();

    List<TriggerRule> findAllByOrderByIdDesc();

    List<TriggerRule> findByProjectId(Long projectId);

    List<TriggerRule> findByEnvironmentId(Long environmentId);
}
