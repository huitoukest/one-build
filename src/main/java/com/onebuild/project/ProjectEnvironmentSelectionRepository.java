package com.onebuild.project;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectEnvironmentSelectionRepository
        extends JpaRepository<ProjectEnvironmentSelection, Long> {

    Optional<ProjectEnvironmentSelection> findByProjectIdAndEnvironmentId(
            Long projectId, Long environmentId);

    List<ProjectEnvironmentSelection> findByProjectId(Long projectId);
}
