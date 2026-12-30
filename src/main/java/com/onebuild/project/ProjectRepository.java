package com.onebuild.project;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ProjectRepository extends JpaRepository<Project, Long> {

    boolean existsByRepoUrl(String repoUrl);

    boolean existsByName(String name);

    Optional<Project> findByRepoUrl(String repoUrl);

    Optional<Project> findByName(String name);

    long countByCredentialId(Long credentialId);

    List<Project> findByCredentialIdAndDeletedAtIsNull(Long credentialId);

    List<Project> findByCredentialId(Long credentialId);

    Page<Project> findByDeletedAtIsNull(Pageable pageable);

    Page<Project> findByDeletedAtIsNullAndNameContainingIgnoreCase(String name, Pageable pageable);

    Page<Project> findByDeletedAtIsNullAndOwnerId(Long ownerId, Pageable pageable);

    Page<Project> findByDeletedAtIsNullAndOwnerIdAndNameContainingIgnoreCase(
            Long ownerId, String name, Pageable pageable);

    List<Project> findByDeletedAtIsNullAndOwnerId(Long ownerId);

    List<Project> findByOwnerIdOrderByIdDesc(Long ownerId);

    List<Project> findByDeletedAtIsNotNullAndOwnerIdOrderByDeletedAtDesc(Long ownerId);

    List<Project> findByDeletedAtIsNullOrderByIdDesc();

    List<Project> findByNameContainingIgnoreCase(String name);

    List<Project> findByDeletedAtIsNotNullOrderByDeletedAtDesc();

    List<Project> findByDeletedAtBefore(LocalDateTime cutoff);
}
