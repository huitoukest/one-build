package com.onebuild.triggerrule;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Optional;

public interface TriggerHistoryRepository extends JpaRepository<TriggerHistory, Long>,
        JpaSpecificationExecutor<TriggerHistory> {

    Optional<TriggerHistory> findFirstByRuleIdOrderByCreatedAtDescIdDesc(Long ruleId);
}
