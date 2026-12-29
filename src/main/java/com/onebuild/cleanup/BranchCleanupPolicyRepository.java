package com.onebuild.cleanup;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface BranchCleanupPolicyRepository extends JpaRepository<BranchCleanupPolicy, Long> {

    Optional<BranchCleanupPolicy> findByProjectId(Long projectId);
}
