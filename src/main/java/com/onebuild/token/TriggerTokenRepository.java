package com.onebuild.token;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TriggerTokenRepository extends JpaRepository<TriggerToken, Long> {

    Optional<TriggerToken> findByTokenHash(String tokenHash);

    boolean existsByTokenHash(String tokenHash);

    List<TriggerToken> findAllByOrderByCreatedAtDescIdDesc();

    List<TriggerToken> findByScopeTypeAndScopeId(String scopeType, Long scopeId);
}
