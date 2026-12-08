package com.mas.gov.bt.mas.primary.repository;

import com.mas.gov.bt.mas.primary.entity.TaskManagement;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface TaskManagementRepository extends JpaRepository<TaskManagement, Long> {

    List<TaskManagement> findByApplicationNumber(String applicationNumber);

    Page<TaskManagement> findByAssignedToUserId(Long assignedToUserId, Pageable pageable);

    Page<TaskManagement> findByAssignedToUserIdAndTaskStatus(Long assignedToUserId, String taskStatus, Pageable pageable);

    Page<TaskManagement> findByAssignedToRoleAndTaskStatus(String role, String taskStatus, Pageable pageable);

    @Query("SELECT t FROM TaskManagement t WHERE t.assignedToRole = :role AND t.taskStatus = 'PENDING' ORDER BY t.assignedAt ASC")
    Page<TaskManagement> findPendingTasksByRole(@Param("role") String role, Pageable pageable);

    @Query("SELECT t FROM TaskManagement t WHERE t.assignedToUserId = :userId AND t.taskStatus = 'PENDING' ORDER BY t.assignedAt ASC")
    Page<TaskManagement> findPendingTasksByUser(@Param("userId") Long userId, Pageable pageable);

    @Query("SELECT COUNT(t) FROM TaskManagement t WHERE t.assignedToUserId = :userId AND t.taskStatus = 'PENDING'")
    Long countPendingTasksByUser(@Param("userId") Long userId);

    @Query("SELECT COUNT(t) FROM TaskManagement t WHERE t.assignedToRole = :role AND t.taskStatus = 'PENDING'")
    Long countPendingTasksByRole(@Param("role") String role);

    /**
     * Overdue tasks that still need a reminder. Services store the application's
     * status in taskStatus (not "PENDING") and rarely mark old tasks completed, so a
     * task counts as open when it is the latest task of its application/service and
     * its status is not a closed one. Only deadlines in [:since, :now) are considered,
     * and each task is reminded once (overdueNotifiedAt).
     */
    @Query("""
        SELECT t FROM TaskManagement t
        WHERE t.deadlineDate IS NOT NULL
          AND t.deadlineDate < :now
          AND t.deadlineDate >= :since
          AND t.overdueNotifiedAt IS NULL
          AND (t.taskStatus IS NULL OR t.taskStatus NOT IN :closedStatuses)
          AND t.assignedAt = (
              SELECT MAX(t2.assignedAt) FROM TaskManagement t2
              WHERE t2.applicationNumber = t.applicationNumber
                AND t2.serviceCode = t.serviceCode
          )
    """)
    List<TaskManagement> findOverdueTasks(@Param("now") LocalDateTime now,
                                          @Param("since") LocalDateTime since,
                                          @Param("closedStatuses") List<String> closedStatuses);

//    List<TaskManagement> findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(String applicationNumber, String assigned, String geologist);

    List<TaskManagement> findByApplicationNumberAndTaskStatusInAndAssignedToRole(String applicationNumber, List<String> status, String director);

    List<TaskManagement> findByApplicationNumberAndTaskStatusAndAssignedToRoleIn(String applicationNumber, String assigned, List<String> geologist);

    List<TaskManagement> findByApplicationNumberAndTaskStatusAndAssignedToRoleInAndServiceCode(String applicationNumber, String assigned, List<String> assignedRoles, String serviceCode);

    List<TaskManagement> findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(String applicationNumber, String assigned, String mineEngineer, String serviceCode);

    TaskManagement findByAssignedToRoleAndTaskStatusAndServiceCode(String cmsHead, String submitted, String serviceCode);

    TaskManagement findByApplicationNumberAndAssignedToRoleAndTaskStatusAndServiceCode(String applicationNumber, String cmsHead, String submitted, String serviceCode);

    /** Most-recent task for an application, regardless of status — used by WorkflowTrackingService. */
    Optional<TaskManagement> findTopByApplicationNumberAndServiceCodeOrderByAssignedAtDesc(String applicationNumber, String serviceCode);

    TaskManagement findByApplicationNumberAndAssignedToRoleAndTaskStatusAndServiceCodeAndId(String applicationNumber, String cmsHead, String submitted, String serviceCode, Long id);
}
