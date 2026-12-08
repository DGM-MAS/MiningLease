package com.mas.gov.bt.mas.primary.services;

import com.mas.gov.bt.mas.primary.mapper.MiningLeaseMapper;
import com.mas.gov.bt.mas.primary.repository.*;
import com.mas.gov.bt.mas.primary.utility.CustomRuntimeException;

import com.mas.gov.bt.mas.primary.dto.UserWorkloadProjection;
import com.mas.gov.bt.mas.primary.dto.request.ReassignTaskRequest;
import com.mas.gov.bt.mas.primary.dto.request.ReviewTerminationApplicationCMSHead;
import com.mas.gov.bt.mas.primary.dto.request.TerminationApplicationRequest;
import com.mas.gov.bt.mas.primary.dto.response.TerminationApplicationResponse;
import com.mas.gov.bt.mas.primary.entity.*;
import com.mas.gov.bt.mas.primary.exception.BusinessException;
import com.mas.gov.bt.mas.primary.exception.ResourceNotFoundException;
import com.mas.gov.bt.mas.primary.integration.MenuIdResolver;
import com.mas.gov.bt.mas.primary.integration.NotificationClient;
import com.mas.gov.bt.mas.primary.mapper.TerminationMapper;
import com.mas.gov.bt.mas.primary.utility.ErrorCodes;
import com.mas.gov.bt.mas.primary.utility.SuccessResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.Year;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class TerminationService {

    private static final String SERVICE_CODE = "TERMINATION_SERVICE";
    private static final int DEFAULT_TAT_DAYS = 2;

    private static final String SURFACE_COLLECTION_CATEGORY   = "SURFACE_COLLECTION_PERMIT";
    private static final String STOCK_LIFTING_CATEGORY   = "STOCK_LIFTING";
    // Real sidebar menu ids (permissions.id) per recipient role for this service — used to target
    // notification.serviceId so the sidebar dot/click-through lands on the correct menu item.
    // NOT the same thing as SERVICE_CODE above, which is an unrelated t_application_master.service_code value.
    // Resolved against the live permissions table at startup (see MenuIdResolver); the string
    // literals below are only fallbacks if masters is unreachable.
    private String MENU_ID_CMS_HEAD;  // "CMS Termination Application List" (/mtcdecisionlist)
    private String MENU_ID_APPLICANT; // "Promoter Termination Application List" (/promoterrectificationlist)

    private final TerminationApplicationRepository terminationApplicationRepository;

    private final ApplicationMasterRepository applicationMasterRepository;

    private final TaskManagementRepository taskManagementRepository;

    private final NotificationClient notificationClient;

    private final MenuIdResolver menuIdResolver;

    private final TerminationMapper terminationMapper;

    private final MiningLeaseMapper mapper;

    private final SiteProvisioningService siteProvisioningService;

    private final MiningLeaseApplicationRepository miningLeaseApplicationRepository;

    private final QuarryLeaseApplicationRepository quarryLeaseApplicationRepository;

    private final SurfaceCollectionPermitRepository surfaceCollectionPermitRepository;

    private final StockLiftingRepository stockLiftingRepository;

    private final HouseholdPermitThresholdRepository householdPermitThresholdRepository;

    @jakarta.annotation.PostConstruct
    private void resolveMenuIds() {
        MENU_ID_CMS_HEAD = menuIdResolver.resolve("/mtcdecisionlist", "114");
        MENU_ID_APPLICANT = menuIdResolver.resolve("/promoterrectificationlist", "115");
    }

    @Transactional
    public List<TerminationApplicationResponse> submitTerminationApplication(
            @Valid TerminationApplicationRequest request, Long userId) {

        String terminationId = generateTerminationId();

        List<TerminationApplicationResponse> responseList = new ArrayList<>();

        // ✅ Assign once (better design)
        UserWorkloadProjection assignedCMSHead = assignCMSHead();

        for (String appNo : request.getApplicationNumber()) {

            LeaseApplicationRef leaseRef = resolveAndMarkUnderReview(appNo);

            // While the termination is under review the site is out of service and the
            // household permit row carries the under-review status.
            markSiteAndHouseholdUnderReview(appNo, leaseRef.applicationType());

            TerminationApplicationEntity entity = new TerminationApplicationEntity();

            entity.setTerminationId(terminationId);
            entity.setApplicationNumber(appNo);
            entity.setPromoterUserId(request.getPromoterUserId());

            entity.setNameOfSite(leaseRef.siteName);
            entity.setApplicationType(leaseRef.applicationType);

            entity.setFileId(request.getFileId());
            entity.setCreatedBy(userId);
            entity.setCreatedAt(LocalDateTime.now());
            entity.setRemarksChief(request.getRemarksChief());
            entity.setLatestRemarks(request.getRemarksChief());
            entity.setCurrentStatus("SUBMITTED");
            entity.setPermanentTermination(request.isPermanentTermination());
            if(!request.isPermanentTermination()) {
               entity.setTerminationEndDate(request.getTerminationEndDate());
            }
            entity.setApplicantName(leaseRef.applicantName());
            entity.setApplicantEmail(leaseRef.applicantEmail());

            // Application master — this row belongs to the ORIGINAL lease (site-tagging,
            // sidebar gating, and "my applications" all key off its serviceCode); a
            // termination is a status overlay on that same record, not a new service,
            // so serviceCode/applicantUserId must stay exactly as the lease set them.
            ApplicationMaster master = leaseRef.applicationMaster();
            master.setCurrentStatus("SUBMITTED");
            applicationMasterRepository.save(master);

            entity.setApplicationMaster(master);

            try {
                terminationApplicationRepository.save(entity);
            } catch (Exception e) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION);
            }


            // Task creation
            createTask(master, entity, "CMS HEAD", userId, assignedCMSHead.getUserId());

            // Notifications
            if (assignedCMSHead.getEmail() != null) {
                notificationClient.sendTerminationMailToCMSHeadAssigned(
                        assignedCMSHead.getEmail(),
                        assignedCMSHead.getUsername(),
                        entity.getTerminationId());
            }

            if (assignedCMSHead.getUserId() != null) {
                String title = "Termination application has been assigned.";
                String message = "Application No. " + entity.getTerminationId() + " assigned for review.";
                String serviceId = MENU_ID_CMS_HEAD;
                notificationClient.sendUserNotification(title, message, assignedCMSHead.getUserId(), serviceId, "STAFF", true, entity.getTerminationId());
            }

            // ✅ Add to response list
            responseList.add(terminationMapper.toResponse(entity));
        }

        return responseList;
    }



    private static final String UNDER_REVIEW_TERMINATION_STATUS = "UNDER-REVIEW-TERMINATION";

    /**
     * On submission: deactivates the site and sets the household permit threshold row
     * to UNDER-REVIEW-TERMINATION. The CMS Head decision later moves both on
     * (TERMINATED, or back to active when the termination is cancelled).
     *
     * applicationType is the value resolveAndMarkUnderReview returns:
     * MINING_LEASE, QUARRY_LEASE, SURFACE_COLLECTION_PERMIT or STOCK_LIFTING.
     */
    private void markSiteAndHouseholdUnderReview(String appNo, String applicationType) {

        // Surface collection sites are stored as SURFACE_COLLECTION; every other
        // service uses the same value for site and household.
        String siteServiceType = SURFACE_COLLECTION_CATEGORY.equals(applicationType)
                ? "SURFACE_COLLECTION"
                : applicationType;

        siteProvisioningService.setSiteActive(siteServiceType, appNo, false);

        householdPermitThresholdRepository
                .findByApplicationNoAndServiceType(appNo, applicationType)
                .ifPresentOrElse(
                        threshold -> {
                            threshold.setStatus(UNDER_REVIEW_TERMINATION_STATUS);
                            householdPermitThresholdRepository.save(threshold);
                        },
                        () -> log.warn("No household permit threshold row for {} {} at termination submission",
                                applicationType, appNo)
                );
    }

    /** Common fields the rest of submitTerminationApplication needs, regardless of lease type. */
    private record LeaseApplicationRef(String applicantName, String applicantEmail, ApplicationMaster applicationMaster, String siteName, String applicationType) {}

    /**
     * Looks up the application across every lease type that can be terminated (Mining Lease,
     * Quarry Lease), validates it's currently in the approved state, and flips it to
     * Under-Review-Termination. Surface Collection and Stock Lifting are not supported here yet —
     * they don't share this status/ApplicationMaster shape with Mining/Quarry Lease.
     */
    @Transactional
    private LeaseApplicationRef resolveAndMarkUnderReview(String appNo) {
        Optional<MiningLeaseApplication> miningLeaseApplication =
                miningLeaseApplicationRepository.findByApplicationNumber(appNo);

        if (miningLeaseApplication.isPresent()) {
            MiningLeaseApplication application = miningLeaseApplication.get();
            if (!"MINING LEASE APPROVED".equalsIgnoreCase(application.getCurrentStatus())) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION);
            }
            application.setCurrentStatus("UNDER-REVIEW-TERMINATION");
            miningLeaseApplicationRepository.save(application);
            return new LeaseApplicationRef(
                    application.getApplicantName(),
                    application.getApplicantEmail(),
                    application.getApplicationMaster(),
                    application.getNameOfMine(),
                    "MINING_LEASE"
            );
        }

        Optional<QuarryLeaseApplication> quarryLeaseApplication =
                quarryLeaseApplicationRepository.findByApplicationNumber(appNo);

        if (quarryLeaseApplication.isPresent()) {
            QuarryLeaseApplication application = quarryLeaseApplication.get();
            if (!"QUARRY LEASE APPROVED".equalsIgnoreCase(application.getCurrentStatus())) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION);
            }
            application.setCurrentStatus("UNDER-REVIEW-TERMINATION");
            quarryLeaseApplicationRepository.save(application);
            return new LeaseApplicationRef(
                    application.getApplicantName(),
                    application.getApplicantEmail(),
                    application.getApplicationMaster(),
                    application.getNameOfQuarry(),
                    "QUARRY_LEASE"
            );
        }

        Optional<SurfaceCollectionPermitEntity> surfaceCollectionPermitEntity =
                surfaceCollectionPermitRepository
                        .findByApplicationNo(appNo);

        if (surfaceCollectionPermitEntity.isPresent()) {
            SurfaceCollectionPermitEntity application = surfaceCollectionPermitEntity.get();

            if (!"PERMIT_ISSUED".equalsIgnoreCase(application.getStatus())) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION);
            }
            application.setStatus("UNDER-REVIEW-TERMINATION");

            surfaceCollectionPermitRepository.save(application);

            Optional<ApplicationMaster> applicationMaster = applicationMasterRepository
                    .findByApplicationNumberAndServiceCode(appNo, SURFACE_COLLECTION_CATEGORY);

            ApplicationMaster applicationMaster1 = null;

            if (applicationMaster.isPresent()) {
                applicationMaster1 = applicationMaster.get();
            }
            return new LeaseApplicationRef(
                    application.getApplicantName(),
                    application.getEmail(),
                    applicationMaster1,
                    application.getNameOfSurfaceCollection(),
                    SURFACE_COLLECTION_CATEGORY
            );
        }

        Optional<StockLiftingApplication> stockLiftingApplication = stockLiftingRepository.findByApplicationNo(appNo);

        if (stockLiftingApplication.isPresent()) {

            StockLiftingApplication application = stockLiftingApplication.get();

            if (!"APPROVED".equalsIgnoreCase(application.getStatus())) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION, "The Permit has to be in APPROVED state.");
            }
            application.setStatus("UNDER-REVIEW-TERMINATION");

            stockLiftingRepository.save(application);

            Optional<ApplicationMaster> applicationMaster = applicationMasterRepository
                    .findByApplicationNumberAndServiceCode(appNo, STOCK_LIFTING_CATEGORY);

            ApplicationMaster applicationMaster1 = null;

            if (applicationMaster.isPresent()) {
                applicationMaster1 = applicationMaster.get();
            }
            return new LeaseApplicationRef(
                    application.getApplicantName(),
                    application.getApplicantEmail(),
                    applicationMaster1,
                    application.getNameOfStockLifting(),
                    STOCK_LIFTING_CATEGORY
            );
        }


        throw new CustomRuntimeException("Invalid application number: " + appNo);
    }

    /**
     * Updates the underlying lease application's status once a termination is decided, trying
     * Mining Lease first and falling back to Quarry Lease, mirroring resolveAndMarkUnderReview.
     */
    private void updateLeaseApplicationStatus(
            String appNo,
            String miningStatus,
            String quarryStatus,
            String surfaceCollectionStatus,
            String stockLiftingStatus) {

        String siteServiceType = null;
        String householdServiceType = null;
        String status = null;

        /*
         * 1. Mining Lease
         */
        Optional<MiningLeaseApplication> miningLeaseApplication =
                miningLeaseApplicationRepository.findByApplicationNumber(appNo);

        if (miningLeaseApplication.isPresent()) {

            MiningLeaseApplication application = miningLeaseApplication.get();

            application.setCurrentStatus(miningStatus);

            ApplicationMaster master = application.getApplicationMaster();
            if (master != null) {
                master.setCurrentStatus(miningStatus);
                applicationMasterRepository.save(master);
            }

            miningLeaseApplicationRepository.save(application);

            siteServiceType = "MINING_LEASE";
            householdServiceType = "MINING_LEASE";
            status = miningStatus;
        }

        /*
         * 2. Quarry Lease
         */
        Optional<QuarryLeaseApplication> quarryApplication =
                quarryLeaseApplicationRepository.findByApplicationNumber(appNo);

        if (quarryApplication.isPresent()) {

            QuarryLeaseApplication application = quarryApplication.get();

            application.setCurrentStatus(quarryStatus);

            ApplicationMaster master = application.getApplicationMaster();
            if (master != null) {
                master.setCurrentStatus(quarryStatus);
                applicationMasterRepository.save(master);
            }

            quarryLeaseApplicationRepository.save(application);

            siteServiceType = "QUARRY_LEASE";
            householdServiceType = "QUARRY_LEASE";
            status = quarryStatus;
        }

        /*
         * 3. Surface Collection
         *
         * Site master:
         *     SURFACE_COLLECTION
         *
         * Household master:
         *     SURFACE_COLLECTION_PERMIT
         */
        Optional<SurfaceCollectionPermitEntity> surfaceCollectionApplication =
                surfaceCollectionPermitRepository.findByApplicationNo(appNo);

        if (surfaceCollectionApplication.isPresent()) {

            SurfaceCollectionPermitEntity application =
                    surfaceCollectionApplication.get();

            application.setStatus(surfaceCollectionStatus);

            Optional<ApplicationMaster> master =
                    applicationMasterRepository
                            .findByApplicationNumberAndServiceCode(
                                    appNo,
                                    SURFACE_COLLECTION_CATEGORY
                            );

            if (master.isPresent()) {
                master.get().setCurrentStatus(surfaceCollectionStatus);
                applicationMasterRepository.save(master.get());
            }

            surfaceCollectionPermitRepository.save(application);

            siteServiceType = "SURFACE_COLLECTION";
            householdServiceType = "SURFACE_COLLECTION_PERMIT";
            status = surfaceCollectionStatus;
        }

        /*
         * 4. Stock Lifting
         */
        Optional<StockLiftingApplication> stockLiftingApplication =
                stockLiftingRepository.findByApplicationNo(appNo);

        if (stockLiftingApplication.isPresent()) {

            StockLiftingApplication application =
                    stockLiftingApplication.get();

            application.setStatus(stockLiftingStatus);

            Optional<ApplicationMaster> master =
                    applicationMasterRepository
                            .findByApplicationNumberAndServiceCode(
                                    appNo,
                                    STOCK_LIFTING_CATEGORY
                            );

            if (master.isPresent()) {
                master.get().setCurrentStatus(stockLiftingStatus);
                applicationMasterRepository.save(master.get());
            }

            stockLiftingRepository.save(application);

            siteServiceType = STOCK_LIFTING_CATEGORY;
            householdServiceType = STOCK_LIFTING_CATEGORY;
            status = stockLiftingStatus;
        }

        /*
         * No application found
         */
        if (siteServiceType == null) {
            throw new BusinessException(
                    ErrorCodes.BUSINESS_RULE_VIOLATION,
                    "Application not found."
            );
        }

        /*
         * 5. Update household permit threshold
         *
         * IMPORTANT:
         * Surface Collection uses:
         *
         * Site     -> SURFACE_COLLECTION
         * Household -> SURFACE_COLLECTION_PERMIT
         */
        Optional<HouseholdPermitThresholdEntity> threshold =
                householdPermitThresholdRepository
                        .findByApplicationNoAndServiceType(
                                appNo,
                                householdServiceType
                        );

        if (threshold.isPresent()) {

            HouseholdPermitThresholdEntity thresholdEntity =
                    threshold.get();

            // Household rows use ACTIVE for a live permit (that is what the permit cap counts),
            // not the licence status, so a cancelled termination goes back to ACTIVE.
            thresholdEntity.setStatus("TERMINATED".equalsIgnoreCase(status) ? "TERMINATED" : "ACTIVE");

            householdPermitThresholdRepository.save(thresholdEntity);

        } else {

            throw new BusinessException(
                    ErrorCodes.BUSINESS_RULE_VIOLATION,
                    "The application is not present in household permit table."
            );
        }

        /*
         * 6. Update site provisioning
         *
         * Site uses the site service type.
         */
        boolean active = !"TERMINATED".equalsIgnoreCase(status);

        siteProvisioningService.setSiteActive(
                siteServiceType,
                appNo,
                active
        );
    }

    @Transactional(readOnly = true)
    private UserWorkloadProjection assignCMSHead() {
        UserWorkloadProjection cmsHead =
                terminationApplicationRepository.findCMSTermination();

        return cmsHead;
    }


    @Transactional
    private void createTask(ApplicationMaster master, TerminationApplicationEntity application, String role, Long userId, Long directorId) {
        LocalDateTime now = LocalDateTime.now();

        TaskManagement task = new TaskManagement();
        task.setApplicationNumber(application.getTerminationId());
        task.setServiceCode(SERVICE_CODE);
        task.setAssignedToRole(role);
        task.setAssignedByUserId(userId);
        task.setAssignedToUserId(directorId);
        task.setAssignedAt(now);
        task.setTaskStatus(master.getCurrentStatus());

        task.setDeadlineDate(now.plusDays(DEFAULT_TAT_DAYS));
        task.setCreatedBy(userId);

        taskManagementRepository.save(task);
        log.info("Created task for role {}", role);
    }

    public long countAssignedToCMSHead(Long userId) {
        return terminationApplicationRepository.countAssignedToUserMI(userId);
    }

    public SuccessResponse<List<TerminationApplicationResponse>> getAssignedToCMSHead(Long userId, Pageable pageable, String search) {
        Page<TerminationApplicationEntity> page;

        if (search == null || search.isBlank()) {

            page = terminationApplicationRepository
                    .findAssignedToUserMI(userId, pageable);

        } else {

            page = terminationApplicationRepository
                    .findAssignedToUserAndSearchMI(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<TerminationApplicationResponse> responsePage =
                page.map(terminationMapper::toResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    @Transactional
    public void reassignTaskCMS(@Valid ReassignTaskRequest request, Long userId) {
        // Validate the new assignee before any task is changed or email is sent.
        UserWorkloadProjection userDetails = request.getNewAssigneeUserId() != null
                ? miningLeaseApplicationRepository.findUserDetails(request.getNewAssigneeUserId())
                : null;
        if (userDetails == null || userDetails.getUserId() == null) {
            throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND,
                    "The selected assignee was not found or is not active.");
        }

        List<String> assignedRoles = new ArrayList<>();

        assignedRoles.add("CMS HEAD");

        TerminationApplicationEntity app = findApplicationById(request.getId());

        app.setLatestRemarks(request.getRemarks());

        List<TaskManagement> task = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleInAndServiceCode(
                app.getTerminationId(),
                "SUBMITTED",
                assignedRoles,
                SERVICE_CODE
        );

        if (task == null || task.isEmpty()) {
            throw new BusinessException("No Task Found");
        }

        // One CMS HEAD task exists per lease in the termination: move all of them,
        // otherwise the old CMS Head keeps the other leases in their inbox.
        for (TaskManagement t : task) {
            t.setAssignedToUserId(request.getNewAssigneeUserId());
            t.setAssignedByUserId(userId);
            t.setAssignedAt(LocalDateTime.now());
            t.setReassignmentCount(t.getReassignmentCount() + 1);
            t.setActionRemarks(request.getRemarks());
        }
        taskManagementRepository.saveAll(task);

        TaskManagement taskManagement = task.getFirst();

        notificationClient.sendTaskReassignmentNotificationTermination(
                userDetails.getEmail(),
                userDetails.getUsername(),
                app.getTerminationId() ,
                taskManagement.getAssignedToRole());

        if(userDetails.getUserId()!= null) {
            String title = "An new application has been reassigned.";
            String message = "An application for termination has been assigned for review. Application No. " +app.getTerminationId() +" Please login to review the application";
            String serviceId = MENU_ID_CMS_HEAD;
            notificationClient.sendUserNotification(title, message, userDetails.getUserId(), serviceId, "STAFF", true, app.getTerminationId());
        }else {
            throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
        }


        log.info("CMS Head task {} reassigned to user {}", taskManagement.getId(), request.getNewAssigneeUserId());
    }

    @Transactional
    public TerminationApplicationResponse reviewApplicationCMSHead(@Valid ReviewTerminationApplicationCMSHead request, Long userId) {
        log.info("Reviewing Termination application by CMS Head user: {}", userId);

        TerminationApplicationEntity app = findApplicationById(request.getId());
        ApplicationMaster master = app.getApplicationMaster();

        if (request.getStatus() != null) {
            switch (request.getStatus()) {

                case "Approved" -> {
                    LocalDateTime now = LocalDateTime.now();
                    app.setCurrentStatus("TERMINATED");
                    app.setRemarksCMSHead(request.getRemarks());
                    app.setLatestRemarks(request.getRemarks());
                    app.setCmsHeadReviewedAt(now);
                    app.setCmsHeadFileId(request.getFileId());
                    app.setApprovedAt(now);

                    if (master != null) {
                        master.setCurrentStatus("TERMINATED");
                        master.setApprovedAt(now);
                        master.setCompletedAt(now);
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask( master, app, "DIRECTOR CMS APPROVED", userId, app.getCreatedBy());

                    updateLeaseApplicationStatus(app.getApplicationNumber(), "TERMINATED", "TERMINATED", "TERMINATED", "TERMINATED");

                    // Notify only once the lease update has succeeded (it can throw and roll back).
                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendTerminationNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getTerminationId()
                        );
                    }
                    if (app.getPromoterUserId() != null) {
                        String title = "Termination Application Approved";
                        String message = "Your termination application " + app.getTerminationId()
                                + " has been approved. The lease has been terminated.";
                        notificationClient.sendUserNotification(title, message, app.getPromoterUserId(), MENU_ID_APPLICANT, "CITIZEN", false, app.getTerminationId());
                    }
                }
                case "Rectification" -> {
                    LocalDateTime now = LocalDateTime.now();
                    app.setCurrentStatus("RECTIFICATION BY CMS");
                    app.setRemarksCMSHead(request.getRemarks());
                    app.setLatestRemarks(request.getRemarks());
                    app.setCmsHeadReviewedAt(now);
                    app.setCmsHeadFileId(request.getFileId());

                    if (master != null) {
                        master.setCurrentStatus("RECTIFICATION BY CMS");
                        master.setRemarks(request.getRemarks());
                        applicationMasterRepository.save(master);
                    }

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendTerminationRevisionRequestNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getTerminationId(),
                                app.getCurrentStatus(),
                                app.getRemarksCMSHead());
                    }
                    if (app.getPromoterUserId() != null) {
                        String title = "Termination Application Needs Rectification";
                        String message = "Your termination application " + app.getTerminationId()
                                + " requires rectification. Please review and resubmit.";
                        notificationClient.sendUserNotification(title, message, app.getPromoterUserId(), MENU_ID_APPLICANT, "CITIZEN", true, app.getTerminationId());
                    }

                    assert master != null;
                    createTask(master, app, "APPLICANT", userId, app.getPromoterUserId());
                }
                case "Lift suspension" -> {
                    LocalDateTime now = LocalDateTime.now();
                    app.setCurrentStatus("TERMINATION CANCELED");
                    app.setRemarksCMSHead(request.getRemarks());
                    app.setLatestRemarks(request.getRemarks());
                    app.setCmsHeadReviewedAt(now);
                    if (request.getFileId() != null) {
                        app.setCmsHeadFileId(request.getFileId());
                    }
                    app.setApprovedAt(now);

                    if (master != null) {
                        master.setCurrentStatus("TERMINATION CANCELED");
                        master.setApprovedAt(now);
                        master.setCompletedAt(now);
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask( master, app, "TERMINATION CANCELED", userId, app.getCreatedBy());

                    updateLeaseApplicationStatus(app.getApplicationNumber(), "MINING LEASE APPROVED", "QUARRY LEASE APPROVED", "PERMIT_ISSUED", "APPROVED");

                    // Notify only once the lease update has succeeded (it can throw and roll back).
                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendTerminationCancellationNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getTerminationId()
                        );
                    }
                    if (app.getPromoterUserId() != null) {
                        String title = "Termination Cancelled";
                        String message = "The termination for application " + app.getTerminationId()
                                + " has been cancelled; your lease remains active.";
                        notificationClient.sendUserNotification(title, message, app.getPromoterUserId(), MENU_ID_APPLICANT, "CITIZEN", false, app.getTerminationId());
                    }
                }
                default -> throw new IllegalArgumentException("Application status not recognized");
            }
            terminationApplicationRepository.save(app);
        }
        return terminationMapper.toResponse(app);
    }

    private TerminationApplicationEntity findApplicationById(Long id) {
        return terminationApplicationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Application not found with ID: " + id));
    }

    public long countAssignedToPromoter(Long userId) {
        return terminationApplicationRepository.countAssignedToUserPromoter(userId);
    }

    public SuccessResponse<List<TerminationApplicationResponse>> getAssignedToPromoter(Long userId, Pageable pageable, String search) {
        Page<TerminationApplicationEntity> page;

        if (search == null || search.isBlank()) {

            page = terminationApplicationRepository
                    .findAssignedToUserPromoter(userId, pageable);

        } else {

            page = terminationApplicationRepository
                    .findAssignedToUserAndSearchPromoter(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<TerminationApplicationResponse> responsePage =
                page.map(terminationMapper::toResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    @Transactional
    public TerminationApplicationResponse reviewApplicationPromoter(@Valid ReviewTerminationApplicationCMSHead request, Long userId) {
        log.info("Reviewing Termination application by Promoter: {}", userId);

        TerminationApplicationEntity app = findApplicationById(request.getId());
        ApplicationMaster master = app.getApplicationMaster();

        // A termination covering several leases has one CMS HEAD task per lease, so read
        // the list (the single-result query fails with more than one row).
        List<TaskManagement> cmsTasks = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleInAndServiceCode(
                app.getTerminationId(),
                "SUBMITTED",
                List.of("CMS HEAD"),
                SERVICE_CODE
        );
        Long cmsHeadUserId = (cmsTasks != null && !cmsTasks.isEmpty())
                ? cmsTasks.getFirst().getAssignedToUserId()
                : null;
        if (request.getStatus() != null) {

            if (request.getStatus().equals("Rectification")) {
                app.setCurrentStatus("RECTIFICATION BY PROMOTER");
                app.setPromoterFileId(request.getFileId());

                if (master != null) {
                    master.setCurrentStatus("RECTIFICATION BY PROMOTER");
                    master.setRemarks(request.getRemarks());
                    applicationMasterRepository.save(master);
                }

                // Acknowledge to the promoter; the CMS Head (who has to review) is emailed below.
                if (app.getApplicantEmail() != null) {
                    notificationClient.sendStatusUpdateNotification(
                            app.getApplicantEmail(),
                            app.getApplicantName(),
                            app.getTerminationId(),
                            app.getCurrentStatus(),
                            "Your rectification has been submitted and is under review by the department.");
                }
                if (cmsHeadUserId != null) {
                    String title = "Termination Rectification Submitted";
                    String message = "Promoter has resubmitted rectification for termination application "
                            + app.getTerminationId() + ". Please review.";
                    notificationClient.sendUserNotification(title, message, cmsHeadUserId, MENU_ID_CMS_HEAD, "STAFF", true, app.getTerminationId());

                    UserWorkloadProjection cmsHead = miningLeaseApplicationRepository.findUserDetails(cmsHeadUserId);
                    if (cmsHead != null) {
                        notificationClient.sendStaffActionRequiredNotification(
                                cmsHead.getEmail(), cmsHead.getUsername(), app.getTerminationId(), title,
                                "The promoter has submitted a rectification for this termination application."
                                        + (request.getRemarks() != null && !request.getRemarks().isBlank()
                                                ? " Promoter remarks: " + request.getRemarks()
                                                : ""));
                    }
                } else {
                    log.warn("No CMS Head task found for termination {}; rectification not routed", app.getTerminationId());
                }

                assert master != null;
                createTask(master, app, "CMS HEAD", userId, cmsHeadUserId);
            } else {
                throw new IllegalArgumentException("Application status not recognized");
            }
            terminationApplicationRepository.save(app);
}
        return terminationMapper.toResponse(app);

    }

//    public SuccessResponse<List<TerminationApplicationResponse>> getAllApplications(
//            Long userId, Pageable pageable, String search) {
//
//        // Normalize search
//        if (search != null && search.isBlank()) {
//            search = null;
//        }
//
//        Page<TerminationGroupedProjection> page =
//                terminationApplicationRepository.findGroupedApplications(userId, search, pageable);
//
//        Page<TerminationApplicationResponse> responsePage = page.map(p -> {
//
//            TerminationApplicationResponse res = new TerminationApplicationResponse();
//
//            res.setTerminationId(p.getTerminationId());
//
//            // Convert array → List
//            if (p.getApplicationNumbers() != null) {
//                res.setApplicationNumbers(Arrays.asList(p.getApplicationNumbers()));
//            }
//
//            res.setCurrentStatus(p.getCurrentStatus());
//            res.setCreatedAt(p.getCreatedAt());
//
//            // ✅ NEW FIELDS
//            res.setApplicantName(p.getApplicantName());
//            res.setPromoterUserId(p.getPromoterUserId());
//
//            return res;
//        });
//
//        return SuccessResponse.fromPage(
//                "Assigned applications fetched successfully",
//                responsePage
//        );
//    }

    public long countArchivedApplications(Long userId) {
        List<String> archivedStatuses = List.of("TERMINATED", "TERMINATION CANCELED");
        List<Long> role_id = terminationApplicationRepository.findUserDetails(userId);
        if (role_id != null && role_id.contains(35L)) {
            return terminationApplicationRepository.countArchivedAssignedToUserCMSHead(userId, archivedStatuses);
        }
        return terminationApplicationRepository.countArchivedAssignedToUser(userId, archivedStatuses);
    }

    public long countMyArchivedApplications(Long userId) {
        List<String> archivedStatuses = List.of("TERMINATED", "TERMINATION CANCELED");
        return terminationApplicationRepository.countByApplicantUserIdAndStatusIn(userId, archivedStatuses);
    }

    public Page<TerminationApplicationResponse> getArchivedApplications(Pageable pageable, String search, Long userId) {
        List<String> archivedStatuses = List.of(
                "TERMINATED",
                "TERMINATION CANCELED"
        );
        Page<TerminationApplicationEntity> applications;
        List<Long> role_id = terminationApplicationRepository.findUserDetails(userId);
        if(role_id !=null && role_id.contains(35L)){

            if (search == null || search.isBlank()) {
                applications = terminationApplicationRepository.findArchivedAssignedToUserCMSHead(
                        userId,
                        archivedStatuses,
                        pageable);
            }
            else {

                applications = terminationApplicationRepository.findArchivedAssignedToUserAndSearchCMSHead(
                        userId,
                        search.trim(),
                        archivedStatuses,
                        pageable
                );
            }

        }else {
        if (search == null || search.isBlank()) {
            applications = terminationApplicationRepository.findArchivedAssignedToUser(
                    userId,
                    archivedStatuses,
                    pageable);
        }
        else {

            applications = terminationApplicationRepository.findArchivedAssignedToUserAndSearch(
                    userId,
                    search.trim(),
                    archivedStatuses,
                    pageable
            );
        }
        }
        return applications.map(terminationMapper::toListResponse);
    }

    @Transactional(readOnly = true)
    public Page<TerminationApplicationResponse> getMyArchivedApplications(Long userId, Pageable pageable, String search) {
        List<String> archivedStatuses = List.of(
                "TERMINATED",
                "TERMINATION CANCELED"
        );
        Page<TerminationApplicationEntity> applications ;

        if (search == null || search.isBlank()) {
            applications =  terminationApplicationRepository.findByApplicantUserIdAndStatusIn(userId, archivedStatuses, pageable);
        } else {
            applications = terminationApplicationRepository.findByApplicantUserIdAndSearch(userId, archivedStatuses, search.trim(), pageable);
        }

        return applications.map(terminationMapper::toListResponse);
    }

    @Transactional
    private synchronized String generateTerminationId() {

        int year = Year.now().getValue();
        String prefix = String.format("TERMINATION-%d-", year);

        Integer maxSequence = terminationApplicationRepository.findMaxSequenceByPrefix(prefix);

        long nextSequence = (maxSequence == null ? 0 : maxSequence) + 1;

        return String.format("TERMINATION-%d-%06d", year, nextSequence);
    }

    public SuccessResponse<List<TerminationApplicationResponse>> getAllApplicationAdmin(Pageable pageable, String search) {
        Page<TerminationApplicationEntity> page;

        if (search == null || search.isBlank()) {
            page = terminationApplicationRepository.findAll(pageable);
        } else {
            page = terminationApplicationRepository.findAllBySearch(search.trim(), pageable);
        }

        return SuccessResponse.fromPage("Applications fetched successfully", page.map(terminationMapper::toResponse));
    }

    public TerminationApplicationResponse getApplicationByNumber(String applicationNo, String terminationId) {
        TerminationApplicationEntity application = terminationApplicationRepository.findByTerminationIdAndApplicationNumber(
                terminationId, applicationNo
                )
                .orElseThrow(() -> new ResourceNotFoundException("Application not found: " + applicationNo));

        return terminationMapper.toResponse(application);
    }

    public long countAssignedToUserChiefMD(Long currentUserId) {
        return terminationApplicationRepository.countAssignedToUserChiefMD(currentUserId);
    }

    public SuccessResponse<List<TerminationApplicationResponse>> getAllApplications(Long currentUserId, Pageable pageable, String search) {
        Page<TerminationApplicationEntity> page;

        if (search == null || search.isBlank()) {

            page = terminationApplicationRepository
                    .findAssignedToUserChiefMD(currentUserId, pageable);

        } else {

            page = terminationApplicationRepository
                    .findAssignedToUserAndSearchChiefMD(
                            currentUserId,
                            search.trim(),
                            pageable
                    );
        }

        Page<TerminationApplicationResponse> responsePage =
                page.map(terminationMapper::toResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }
}
