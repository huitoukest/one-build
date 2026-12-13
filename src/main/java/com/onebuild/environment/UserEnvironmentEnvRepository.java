package com.onebuild.environment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface UserEnvironmentEnvRepository extends JpaRepository<UserEnvironmentEnv, Long> {

    Optional<UserEnvironmentEnv> findByUsernameAndEnvironmentId(String username, Long environmentId);
}
