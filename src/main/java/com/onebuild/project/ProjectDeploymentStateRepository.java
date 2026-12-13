package com.onebuild.project;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ProjectDeploymentStateRepository
        extends JpaRepository<ProjectDeploymentState, Long> {
}
