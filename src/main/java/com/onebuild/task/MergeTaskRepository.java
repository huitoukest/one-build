package com.onebuild.task;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface MergeTaskRepository extends JpaRepository<MergeTask, Long>,
        JpaSpecificationExecutor<MergeTask> {

    /** 强制取消与编排器终态保存共用的行级写锁查询（原子防覆盖）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from MergeTask t where t.id = :id")
    Optional<MergeTask> findByIdForUpdate(@Param("id") Long id);

    List<MergeTask> findByStatusIn(List<String> statuses);

    Optional<MergeTask> findFirstByProjectIdAndTaskTypeOrderByIdDesc(Long projectId, String taskType);

    List<MergeTask> findByProjectIdOrderByIdDesc(Long projectId);

    Optional<MergeTask> findFirstByProjectIdOrderByIdDesc(Long projectId);

    Optional<MergeTask> findFirstByProjectIdAndEnvironmentIdOrderByIdDesc(
            Long projectId, Long environmentId);

    boolean existsByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    Optional<MergeTask> findFirstByProjectIdAndCreatedByNameIsNotNullOrderByCreatedAtDesc(Long projectId);

    Optional<MergeTask> findFirstByProjectIdAndStatusOrderByFinishedAtDesc(Long projectId, String status);

    Optional<MergeTask> findFirstByProjectIdAndEnvironmentIdAndStatusOrderByFinishedAtDesc(
            Long projectId, Long environmentId, String status);

    Optional<MergeTask> findFirstByProjectIdAndStatusInOrderByFinishedAtDesc(
            Long projectId, List<String> statuses);

    List<MergeTask> findTop20ByProjectIdAndStatusOrderByFinishedAtDesc(Long projectId, String status);

    List<MergeTask> findTop20ByProjectIdAndTaskTypeAndStatusOrderByFinishedAtDesc(
            Long projectId, String taskType, String status);

    /** 2.8 队列：按项目活跃任务 id 升序（DB 权威顺序）。 */
    List<MergeTask> findByProjectIdAndStatusInOrderByIdAsc(Long projectId, Collection<String> statuses);

    List<MergeTask> findByProjectIdAndStatusOrderByIdAsc(Long projectId, String status);

    Optional<MergeTask> findFirstByProjectIdAndStatusOrderByIdAsc(Long projectId, String status);

    List<MergeTask> findByStatusOrderByIdAsc(String status);

    boolean existsByProjectIdAndStatusIn(Long projectId, Collection<String> statuses);

    List<MergeTask> findByProjectIdAndStatusInOrderByFinishedAtDesc(
            Long projectId, Collection<String> statuses);
}
