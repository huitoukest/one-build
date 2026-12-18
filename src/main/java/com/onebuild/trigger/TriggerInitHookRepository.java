package com.onebuild.trigger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface TriggerInitHookRepository extends JpaRepository<TriggerInitHook, Long> {

    Optional<TriggerInitHook> findByTriggerConfigId(Long triggerConfigId);

    void deleteByTriggerConfigId(Long triggerConfigId);
}
