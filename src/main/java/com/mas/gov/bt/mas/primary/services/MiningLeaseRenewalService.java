package com.mas.gov.bt.mas.primary.services;

import com.mas.gov.bt.mas.primary.utility.CustomRuntimeException;

import com.mas.gov.bt.mas.primary.client.MastersPaymentClient;
import com.mas.gov.bt.mas.primary.dto.UserWorkloadProjection;
import com.mas.gov.bt.mas.primary.dto.payment.PaymentInitiationRequest;
import com.mas.gov.bt.mas.primary.dto.payment.PaymentInitiationResponse;
import com.mas.gov.bt.mas.primary.dto.request.*;
import com.mas.gov.bt.mas.primary.dto.response.ApplicationListResponse;
import com.mas.gov.bt.mas.primary.dto.response.MiningLeaseRenewalApplicationResponse;
import com.mas.gov.bt.mas.primary.dto.response.MiningLeaseResponse;
import com.mas.gov.bt.mas.primary.entity.*;
import com.mas.gov.bt.mas.primary.exception.BusinessException;
import com.mas.gov.bt.mas.primary.exception.ResourceNotFoundException;
import com.mas.gov.bt.mas.primary.integration.MenuIdResolver;
import com.mas.gov.bt.mas.primary.integration.NotificationClient;
import com.mas.gov.bt.mas.primary.mapper.MiningLeaseMapper;
import com.mas.gov.bt.mas.primary.repository.*;
import com.mas.gov.bt.mas.primary.utility.ErrorCodes;
import com.mas.gov.bt.mas.primary.utility.SuccessResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class MiningLeaseRenewalService {

    private static final String SERVICE_CODE = "MINING LEASE RENEWAL";

    private static final int DEFAULT_TAT_DAYS = 2;

    // Real sidebar menu ids (permissions.id) per recipient role for this service — used to target
    // notification.serviceId so the sidebar dot/click-through lands on the correct menu item.
    // NOT the same thing as SERVICE_CODE above, which is an unrelated t_application_master.service_code value.
    private String MENU_ID_APPLICANT      = "86"; // "APPLICANT" — MINING LEASE RENEWAL (/renewalleaseapplicationlist)
    private String MENU_ID_MINE_ENGINEER   = "87"; // "MINE ENGINEER" (/mdrenewalleaseapproverejectlist)
    private String MENU_ID_GEOLOGIST       = "88"; // "GEOLOGIST" (/reviewdepositreassetreportlist)
    private String MENU_ID_MINING_CHIEF    = "89"; // "MINING_CHIEF_REVIEW" (/cheifmdrenewallist)
    private String MENU_ID_DIRECTOR        = "90"; // "DIRECTOR" / "DIRECTOR APPROVED FMFS" (/directorrenewalleaselist)

    private final MiningLeaseMapper mapper;

    private final MiningLeaseApplicationRepository miningLeaseApplicationRepository;

    private final DzongkhagLookupRepository dzongkhagLookupRepository;

    private final GewogLookupRepository gewogLookupRepository;

    private final VillageLookupRepository villageLookupRepository;

    private final ApplicationMasterRepository applicationMasterRepository;

    private final TaskManagementRepository taskManagementRepository;

    private final NotificationClient notificationClient;

    private final MenuIdResolver menuIdResolver;

    private final ApplicationRevisionHistoryRepository revisionHistoryRepository;

    private final MiningLeaseRenewalApplicationRepository  miningLeaseRenewalApplicationRepository;

    private final SiteProvisioningService siteProvisioningService;

    private final PaymentMasterRepository paymentMasterRepository;

    private final MastersPaymentClient mastersPaymentClient;

    private final QuarryLeaseApplicationRepository quarryLeaseApplicationRepository;

    private final HouseholdPermitThresholdRepository householdPermitThresholdRepository;

    private final com.mas.gov.bt.mas.primary.client.WorkflowAssignmentClient workflowAssignmentClient;

    private final com.mas.gov.bt.mas.primary.integration.SmsClient smsClient;

    /** payment_master.service_code for Mining Lease fee rows — deliberately the same value
     *  MiningLeaseService.SERVICE_CODE uses, NOT this class's own SERVICE_CODE constant
     *  above (which is a different, task-routing-only string, "MINING LEASE RENEWAL"). */
    private static final String PAYMENT_SERVICE_CODE = "MINING_LEASE";

    /** Reuses the main flow's service code — Director/Chief/Mine-Engineer eligibility is the same pool regardless of application/renewal. */
    private static final String ASSIGNMENT_POOL_SERVICE_CODE = "MINING_LEASE";

    @Value("${app.self.base-url}")
    private String selfBaseUrl;

    @Value("${payment.enabled:true}")
    private boolean paymentEnabled;

    @jakarta.annotation.PostConstruct
    private void resolveMenuIds() {
        MENU_ID_APPLICANT     = menuIdResolver.resolve("/renewalleaseapplicationlist", MENU_ID_APPLICANT);
        MENU_ID_MINE_ENGINEER = menuIdResolver.resolve("/mdrenewalleaseapproverejectlist", MENU_ID_MINE_ENGINEER);
        MENU_ID_GEOLOGIST     = menuIdResolver.resolve("/reviewdepositreassetreportlist", MENU_ID_GEOLOGIST);
        MENU_ID_MINING_CHIEF  = menuIdResolver.resolve("/cheifmdrenewallist", MENU_ID_MINING_CHIEF);
        MENU_ID_DIRECTOR      = menuIdResolver.resolve("/directorrenewalleaselist", MENU_ID_DIRECTOR);
    }

    public Page<ApplicationListResponse> getApplicationByApplicantId(Long userId, Pageable pageable, String search) {
        List<String> statusIns = new ArrayList<>();
        statusIns.add("MINING LEASE APPROVED");
        Page<MiningLeaseApplication> applications;
        if (search == null || search.isBlank()) {
            applications = miningLeaseApplicationRepository.findByApplicantUserIdAndStatusInApplication(
                    userId,
                    statusIns,
                    pageable);
        }
        else {

            applications = miningLeaseApplicationRepository.findArchivedAssignedToUserAndSearch(
                            userId,
                    statusIns,
                    search.trim(),
                            pageable
                    );
        }
        return applications.map(mapper::toListResponse);
    }

    @Transactional
    public MiningLeaseResponse createRenewalApplication(@Valid RenewalMiningLeaseRequest request, Long userId) {
        Optional<MiningLeaseApplication> miningLeaseApplication = miningLeaseApplicationRepository.findByApplicationNumber(request.getApplicationNumber());

        // Check if a renewal application (e.g. DRAFT) already exists for this application number
        Optional<MiningLeaseRenewalApplication> existingRenewal =
                miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNumber());

        if (existingRenewal.isPresent() && !"DRAFT".equals(existingRenewal.get().getCurrentStatus())) {
            throw new BusinessException(ErrorCodes.DUPLICATE_ENTRY);
        }

        MiningLeaseRenewalApplication miningLeaseRenewalApplication = existingRenewal.orElse(new MiningLeaseRenewalApplication());

        if (miningLeaseApplication.isPresent()) {
            MiningLeaseApplication miningLeaseApplication1 = miningLeaseApplication.get();

            // Renewal only makes sense for a lease that's currently active — a suspended,
            // terminated, or temporarily closed lease must not be renewable until reinstated.
            if (!"MINING LEASE APPROVED".equalsIgnoreCase(miningLeaseApplication1.getCurrentStatus())) {
                throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION,
                        "Renewal is not allowed while the lease is not in an active (approved) state.");
            }
            // 1
            // Map all data to renewal application table
            // IF THE DATA IS PRESENT
            miningLeaseRenewalApplication.setPreviousLeaseEndDate(miningLeaseApplication1.getLeaseEndDate());
            miningLeaseRenewalApplication.setPreviousLeaseStartDate(miningLeaseApplication1.getLeaseStartDate());
            miningLeaseRenewalApplication.setTypeOfMineralsProducts(miningLeaseApplication1.getTypeOfMineralsProducts());
            miningLeaseRenewalApplication.setTypeOfMines(miningLeaseApplication1.getTypeOfMines());
            miningLeaseRenewalApplication.setEcFileId(miningLeaseApplication1.getEcFileId());
            miningLeaseRenewalApplication.setECStatus(miningLeaseApplication1.getECStatus());
            miningLeaseRenewalApplication.setEcExpiryDate(miningLeaseApplication1.getEcExpiryDate());
            miningLeaseRenewalApplication.setEcNumber(miningLeaseApplication1.getEcNumber());
            miningLeaseRenewalApplication.setApprovedArea(miningLeaseApplication1.getApprovedArea());
            miningLeaseRenewalApplication.setApprovedErb(miningLeaseApplication1.getApprovedErb());
            miningLeaseRenewalApplication.setGeologicalReserve(miningLeaseApplication1.getGeologicalReserve());
            miningLeaseRenewalApplication.setMineableReserve(miningLeaseApplication1.getMineableReserve());
            miningLeaseRenewalApplication.setStrippingRatio(miningLeaseApplication1.getStrippingRatio());

            miningLeaseRenewalApplication.setApplicationNumber(request.getApplicationNumber());
            miningLeaseRenewalApplication.setApplicantCid(request.getApplicantCid());
            miningLeaseRenewalApplication.setApplicantName(request.getApplicantName());
            miningLeaseRenewalApplication.setApplicantContact(request.getApplicantContact());
            miningLeaseRenewalApplication.setApplicantEmail(request.getApplicantEmail());
            miningLeaseRenewalApplication.setApplicantType(request.getApplicantType());
            miningLeaseRenewalApplication.setPostalAddress(request.getPostalAddress());
            miningLeaseRenewalApplication.setTelephoneNo(request.getTelephoneNo());

//            miningLeaseRenewalApplication.setLeaseEndDate(request.getLeaseEndDate());
//            miningLeaseRenewalApplication.setLeasePeriodYears(request.getLeasePeriodYears());
            miningLeaseRenewalApplication.setProposedLeaseRenewalPeriod(request.getProposedLeaseRenewalPeriod());
            miningLeaseRenewalApplication.setCreatedBy(userId);
            miningLeaseRenewalApplication.setRegionId(miningLeaseApplication1.getRegionId());
            // Application master
            ApplicationMaster applicationMaster = miningLeaseApplication.get().getApplicationMaster();
            miningLeaseRenewalApplication.setApplicationMaster(applicationMaster);
            miningLeaseRenewalApplication.setPlaceOfMiningActivity(request.getPlaceOfMiningActivity());
            miningLeaseRenewalApplication.setDungkhag(request.getDungkhag());

            if (request.getDzongkhag() != null && !request.getDzongkhag().isEmpty()) {
                DzongkhagLookup dzongkhag = dzongkhagLookupRepository
                        .findById(request.getDzongkhag())
                        .orElseThrow(() -> new RuntimeException("Invalid Dzongkhag ID"));

                miningLeaseRenewalApplication.setDzongkhag(dzongkhag);
            }

            if (request.getGewog() != null && !request.getGewog().isEmpty()) {
                GewogLookup gewog = (GewogLookup) gewogLookupRepository
                        .findByGewogId(request.getGewog())
                        .orElseThrow(() -> new RuntimeException("Invalid gewog ID"));

                miningLeaseRenewalApplication.setGewog(gewog);
            }

            if (request.getNearestVillage() != null && !request.getNearestVillage().isEmpty()) {
                VillageLookup villageLookup = (VillageLookup) villageLookupRepository
                        .findByVillageSerialNo(Integer.parseInt(request.getNearestVillage()))
                        .orElseThrow(() -> new RuntimeException("Invalid village ID"));

                miningLeaseRenewalApplication.setNearestVillage(villageLookup);
            }

            miningLeaseRenewalApplication.setDepositAssessmentReportId(request.getDepositAssessmentReportId());
            miningLeaseRenewalApplication.setGeologicalAssessmentReportId(request.getGeologicalAssessmentReportId());
            miningLeaseRenewalApplication.setGeologicalMapsCrossSectionsId(request.getGeologicalMapsCrossSectionsId());
            miningLeaseRenewalApplication.setKmzId(request.getKmzId());
            miningLeaseRenewalApplication.setValidTaxClearanceId(request.getValidTaxClearanceId());
            miningLeaseRenewalApplication.setDeclarationStatus(request.isDeclarationStatus());
            miningLeaseRenewalApplication.setCurrentStatus("RENEWAL APPLICATION");


            // =====================================================
            // 2. ASSIGN DIRECTOR
            // =====================================================
            UserWorkloadProjection assignedDirector = assignDirector(
                    miningLeaseRenewalApplication.getRegionId(), miningLeaseRenewalApplication.getApplicationNumber());

            try {
                if (assignedDirector.getEmail() != null && !assignedDirector.getEmail().trim().isEmpty()) {
                    try {
                        notificationClient.sendMiningLeaseMailToDirectorAssigned(
                                assignedDirector.getEmail(),
                                assignedDirector.getUsername(),
                                miningLeaseApplication1.getApplicationNumber());
                        log.info("Email notification sent to director: {}", assignedDirector.getEmail());
                    } catch (Exception ex) {
                        log.warn("Failed to send email notification to director", ex);
                    }
                }

                if(assignedDirector.getUserId()!= null) {
                    try {
                        String title = "Mining lease application has been assigned.";
                        String message = "An application for mining lease has been assigned for review. Application No. " + miningLeaseApplication1.getApplicationNumber();
                        String serviceId = MENU_ID_DIRECTOR;
                        notificationClient.sendUserNotification(
                                title,
                                message,
                                assignedDirector.getUserId(),
                                serviceId,
                                "STAFF",
                                true,
                                miningLeaseApplication1.getApplicationNumber()
                        );
                    }catch (Exception ex) {
                        log.warn("Failed to send in-app notification to director", ex);
                    }
                }
            } catch (Exception ex) {
                log.error("Unexpected error sending notifications", ex);
            }
            // =====================================================
            // 3. APPLICATION MASTER CREATION
            // =====================================================
            applicationMaster.setCurrentStatus("RENEWAL APPLICATION");
            applicationMaster.setSubmittedAt(LocalDateTime.now());
            applicationMaster.setServiceCode(SERVICE_CODE);


            miningLeaseApplication1.setCurrentStatus("RENEWAL APPLICATION");

            // =====================================================
            // 4. TASK CREATION FOR DIRECTOR
            // =====================================================
            createTask(applicationMaster, miningLeaseRenewalApplication, "DIRECTOR", userId, assignedDirector.getUserId());
            miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);
            applicationMasterRepository.save(applicationMaster);
            miningLeaseApplicationRepository.save(miningLeaseApplication1);

        } else {
            throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
        }


        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    @Transactional
    private void createTask(ApplicationMaster master, MiningLeaseRenewalApplication application, String role, Long userId, Long assignedUserId) {
        if (assignedUserId == null) {
            // No eligible candidate — the resolver already recorded this application in the
            // escalation queue (see WorkflowAssignmentClient), nothing to create locally.
            log.info("Skipping task creation for role {} on application {} — escalated, no assignee",
                    role, application.getApplicationNumber());
            return;
        }
        LocalDateTime now = LocalDateTime.now();

        TaskManagement task = new TaskManagement();
        task.setApplicationNumber(application.getApplicationNumber());
        task.setServiceCode(SERVICE_CODE);
        task.setAssignedToRole(role);
        task.setAssignedByUserId(userId);
        task.setAssignedToUserId(assignedUserId);
        task.setAssignedAt(now);
        task.setTaskStatus(master.getCurrentStatus());

        task.setDeadlineDate(now.plusDays(DEFAULT_TAT_DAYS));
        task.setCreatedBy(userId);

        taskManagementRepository.save(task);
        log.info("Created task for role {}", role);
    }

    /**
     * Resolves the Director for this renewal flow via the same t_workflow_step
     * rule the main application flow uses (MINING_LEASE/GR SUBMITTED) —
     * Director eligibility doesn't depend on whether the application is fresh
     * or a renewal. When no eligible candidate is found, the returned
     * projection has a null userId — masters has already recorded it in the
     * escalation queue, createTask() skips creating its own task row in that case.
     */
    @Transactional
    public UserWorkloadProjection assignDirector(Long regionId, String applicationNumber) {
        var resolved = workflowAssignmentClient.resolve(ASSIGNMENT_POOL_SERVICE_CODE, "GR SUBMITTED", regionId, applicationNumber);
        return toProjection(resolved);
    }

    /**
     * Resolves the Mine Engineer for this renewal flow via the same
     * t_workflow_step rule the main flow uses.
     */
    @Transactional
    public UserWorkloadProjection assignMineEngineer(Long regionId, String applicationNumber) {
        var resolved = workflowAssignmentClient.resolve(ASSIGNMENT_POOL_SERVICE_CODE, "FMFS SUBMITTED", regionId, applicationNumber);
        return toProjection(resolved);
    }

    private UserWorkloadProjection toProjection(com.mas.gov.bt.mas.primary.dto.workflow.ResolvedAssigneeDto dto) {
        return new UserWorkloadProjection() {
            @Override public Long getUserId() { return dto.getUserId(); }
            @Override public String getEmail() { return dto.getEmail(); }
            @Override public Long getWorkload() { return dto.getWorkload(); }
            @Override public String getUsername() { return dto.getUsername(); }
        };
    }

    public SuccessResponse<List<MiningLeaseResponse>> getAssignedToDirector(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserDirector(userId, pageable);

        } else {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserAndSearchDirector(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<MiningLeaseResponse> responsePage =
                page.map(mapper::toRenewalResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    @Transactional
    public MiningLeaseResponse assignApplicationDirector(@Valid RenewalTaskAssignedDirector request, Long userId) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication ;

        miningLeaseRenewalApplication = findApplicationById(request.getApplicationId());

        ApplicationMaster applicationMaster ;

        applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();

        if (request.getMiningEngineerId() != null && request.getGeologistId() != null) {
            miningLeaseRenewalApplication.setCurrentStatus("ASSIGNED");
            applicationMaster.setCurrentStatus("ASSIGNED");
        }else {
            miningLeaseRenewalApplication.setCurrentStatus("GEOLOGIST ASSIGNED");
            applicationMaster.setCurrentStatus("GEOLOGIST ASSIGNED");
        }

        applicationMasterRepository.save(applicationMaster);
        miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);

        if (request.getGeologistId() != null) {
            createTask(
                    applicationMaster,
                    miningLeaseRenewalApplication,
                    "GEOLOGIST",
                    userId,
                    request.getGeologistId());

            UserWorkloadProjection userGeologist = miningLeaseApplicationRepository.findUserDetailsME(request.getGeologistId());

            if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                notificationClient.sendStatusUpdateNotification(
                        miningLeaseRenewalApplication.getApplicantEmail(),
                        miningLeaseRenewalApplication.getApplicantName(),
                        miningLeaseRenewalApplication.getApplicationNumber(),
                        miningLeaseRenewalApplication.getCurrentStatus(),
                        "ASSIGNED");
            }

            if (userGeologist != null) {
                notificationClient.sendAssignmentNotification(
                        userGeologist.getEmail(),
                        userGeologist.getUsername(),
                        miningLeaseRenewalApplication.getApplicationNumber(),
                        "ASSIGNED");

                String title = "A new mining application has been assigned.";
                String message = "A new mining application has been assigned.";
                String serviceId = MENU_ID_GEOLOGIST;
                notificationClient.sendUserNotification(title, message, userGeologist.getUserId(), serviceId, "STAFF", true, miningLeaseRenewalApplication.getApplicationNumber());
            }
        }

        if(request.getMiningEngineerId() != null){

            createTask(
                    applicationMaster,
                    miningLeaseRenewalApplication,
                    "MINE ENGINEER",
                    userId,
                    request.getMiningEngineerId());

            UserWorkloadProjection userMineEngineer = miningLeaseApplicationRepository.findUserDetailsME(request.getMiningEngineerId());

            if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                notificationClient.sendStatusUpdateNotification(
                        miningLeaseRenewalApplication.getApplicantEmail(),
                        miningLeaseRenewalApplication.getApplicantName(),
                        miningLeaseRenewalApplication.getApplicationNumber(),
                        miningLeaseRenewalApplication.getCurrentStatus(),
                        "ASSIGNED");
            }

            if (userMineEngineer != null) {
                notificationClient.sendAssignmentNotification(
                        userMineEngineer.getEmail(),
                        userMineEngineer.getUsername(),
                        miningLeaseRenewalApplication.getApplicationNumber(),
                        "ASSIGNED");

                String title = "A new mining application has been assigned.";
                String message = "A new mining application has been assigned.";
                String serviceId = MENU_ID_MINE_ENGINEER;
                notificationClient.sendUserNotification(title, message, userMineEngineer.getUserId(), serviceId, "STAFF", true, miningLeaseRenewalApplication.getApplicationNumber());
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    public MiningLeaseResponse getApplicationById(Long id) {
        return mapper.toRenewalResponse(findApplicationById(id));
    }

    private MiningLeaseRenewalApplication findApplicationById(Long id) {
        return miningLeaseRenewalApplicationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Application not found with ID: " + id));
    }

    private void completeCurrentTask(ApplicationMaster master, String action, String remarks) {
        if (master == null) return;
        List<TaskManagement> pendingTasks = taskManagementRepository.findByApplicationNumber(master.getApplicationNumber());
        pendingTasks.stream()
                .filter(t -> "PENDING".equals(t.getTaskStatus()))
                .findFirst()
                .ifPresent(task -> {
                    task.setTaskStatus("COMPLETED");
                    task.setActionTaken(action);
                    task.setActionRemarks(remarks);
                    taskManagementRepository.save(task);
                });
    }

    @Transactional
    public MiningLeaseResponse reviewApplicationDirector(@Valid ReviewMiningLeaseApplicationDirector request, Long userId) {
        log.info("Reviewing renewal mining lease application by Director user: {}", userId);

        MiningLeaseRenewalApplication app = findApplicationById(request.getId());
        ApplicationMaster master = app.getApplicationMaster();

        app.setLatestRemarkFocal(request.getRemarks());

        completeCurrentTask(master, request.getStatus(), request.getRemarks());

        if (request.getStatus() != null) {
            switch (request.getStatus()) {

                case "Accepted" -> {
                    Optional<MiningLeaseApplication> miningLeaseApplication =
                            miningLeaseApplicationRepository.findByApplicationNumber(app.getApplicationNumber());

                    if (miningLeaseApplication.isPresent()) {

                        MiningLeaseApplication application = miningLeaseApplication.get();
                        String ecStatus = application.getECStatus();
                        Date ecExpiryDate = application.getEcExpiryDate();

                        if (ecStatus != null && (ecStatus.equalsIgnoreCase("VALID") || ecStatus.equalsIgnoreCase("Active")) && ecExpiryDate != null) {

                            // Convert Date → LocalDate
                            LocalDate expiryDate = ecExpiryDate.toInstant()
                                    .atZone(ZoneId.systemDefault())
                                    .toLocalDate();

                            if (!expiryDate.isBefore(LocalDate.now())) {
                                // ✅ EC is valid and not expired
                                // continue process

                                LocalDateTime now = LocalDateTime.now();
                                app.setCurrentStatus("DIRECTOR APPROVED FMFS");
                                app.setRemarksDirector(request.getRemarks());
                                app.setDirectorReviewedAt(now);
                                app.setApprovedAt(now);

                                List<TaskManagement> taskManagement = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(app.getApplicationNumber(),"FMFS SUBMITTED","MINE ENGINEER", SERVICE_CODE);
                                Long mineEngineerId = null;
                                if (taskManagement != null && !taskManagement.isEmpty()) {
                                    TaskManagement taskManagement1 = taskManagement.getFirst();
                                    mineEngineerId = taskManagement1.getAssignedToUserId();
                                }

                                if (master != null) {
                                    master.setCurrentStatus("DIRECTOR APPROVED FMFS");
                                    master.setApprovedAt(now);
                                    master.setCompletedAt(now);
                                    applicationMasterRepository.save(master);
                                }

                                if (app.getApplicantEmail() != null) {
                                    notificationClient.sendApprovalNotification(
                                            app.getApplicantEmail(),
                                            app.getApplicantName(),
                                            app.getApplicationNumber(),
                                            "Your FMFS for the mining lease renewal has been approved by the Director.");
                                }

                                assert master != null;
                                createTask( master, app, "DIRECTOR APPROVED FMFS", userId, mineEngineerId);
                            } else {
                                throw new CustomRuntimeException("EC has expired.");
                            }
                        } else {
                            throw new CustomRuntimeException("EC Status is not valid.");
                        }
                    }
                }
                case "Approved" -> {
                    LocalDateTime now = LocalDateTime.now();
                    app.setRemarksDirector(request.getRemarks());
                    app.setMlaSignedAt(now);
                    app.setMlaStatus("SIGNED");
                    app.setDirectorReviewedAt(now);
                    app.setApprovedAt(now);

                    Boolean erbRequired = app.getErbRegularizationRequired();

                    // Only actually route through a payment step if the ERB fee is enabled —
                    // otherwise this behaves exactly like "not required at all" (falls into the
                    // else branch below: straight to APPROVED BY DIRECTOR, no citizen action).
                    PaymentMaster erbFeeRow = paymentMasterRepository
                            .resolveApplicable(PAYMENT_SERVICE_CODE, "ERB_REGULARIZATION_FEE", "PAYMENT PENDING").orElse(null);
                    boolean erbFeeEnabled = erbFeeRow != null && Boolean.TRUE.equals(erbFeeRow.getIsEnabled());

                    if (Boolean.TRUE.equals(erbRequired) && erbFeeEnabled && paymentEnabled) {
                        app.setCurrentStatus("PAYMENT PENDING");
                        if (master != null) {
                            master.setCurrentStatus("PAYMENT PENDING");
                            applicationMasterRepository.save(master);
                        }

                        if (app.getApplicantEmail() != null) {
                            notificationClient.sendStatusUpdateNotification(
                                    app.getApplicantEmail(),
                                    app.getApplicantName(),
                                    app.getApplicationNumber(),
                                    "Payment Required",
                                    "ERB regularization payment is required to proceed with your mining lease renewal.");
                        }
                    } else {
                        app.setCurrentStatus("APPROVED BY DIRECTOR");
                        if (master != null) {
                            master.setCurrentStatus("APPROVED BY DIRECTOR");
                            master.setApprovedAt(now);
                            applicationMasterRepository.save(master);
                        }

                        // Region -> HQ region -> escalate is now handled natively by the resolver.
                        UserWorkloadProjection meTasks = assignMineEngineer(app.getRegionId(), app.getApplicationNumber());

                        // Notify ME to upload work order
//                        List<TaskManagement> meTasks = taskManagementRepository
//                                .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
//                                        app.getApplicationNumber(), "FMFS SUBMITTED", "MINE ENGINEER", SERVICE_CODE);
//                        Long meId = (meTasks != null && !meTasks.isEmpty()) ? meTasks.getFirst().getAssignedToUserId() : null;

                        assert master != null;
                        createTask(master, app, "MINE ENGINEER", userId, meTasks.getUserId());

                        UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meTasks.getUserId());

                        if (me != null && me.getUserId() != null) {
                            notificationClient.sendUserNotification(
                                    "Director has given final approval.",
                                    "Please upload the work order for application " + app.getApplicationNumber() + ".",
                                    me.getUserId(), MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
                        }

                        // The MLA-signed / bank guarantee email below is the approval email for this step.
                        notifyPromoterBankGuaranteeRequired(app);
                    }
                }
                case "Rejected" -> {
                    if (request.getRemarks() == null || request.getRemarks().trim().isEmpty()) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Remarks are mandatory for rejection.");
                    }
                    app.setCurrentStatus("REJECTED");
                    app.setRemarksDirector(request.getRemarks());
                    app.setDirectorReviewedAt(LocalDateTime.now());
                    app.setRejectedAt(LocalDateTime.now());
                    app.setRejectionReason(request.getRemarks());

                    if (master != null) {
                        master.setCurrentStatus("REJECTED");
                        master.setRejectedAt(LocalDateTime.now());
                        master.setRejectionRemarks(request.getRemarks());
                        master.setCompletedAt(LocalDateTime.now());
                        applicationMasterRepository.save(master);
                    }

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRejectionNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                request.getRemarks());
                    }
                }
                default -> throw new IllegalArgumentException("Application status not recognized");
            }
            miningLeaseRenewalApplicationRepository.save(app);
        }
        return mapper.toRenewalResponse(app);
    }

    /**
     * Citizen/applicant pays the ERB regularization fee through BIRMS, once a Director has
     * marked erbRegularizationRequired=true and the application is in PAYMENT PENDING.
     * Mirrors SurfaceCollectionRenewalService.payEcFee's pattern: the reviewer's approval
     * step only flips status and notifies — payment initiation itself is a separate,
     * citizen-triggered action, not something fired automatically inside the review flow.
     */
    @Transactional
    public MiningLeaseResponse payErbFee(String applicationNo, Long userId) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository.findByApplicationNumber(applicationNo)
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND, "Application not found: " + applicationNo));

        if (!userId.equals(app.getCreatedBy())) {
            throw new BusinessException(ErrorCodes.ACCESS_DENIED, "You are not authorized to pay for this application.");
        }
        if (!"PAYMENT PENDING".equalsIgnoreCase(app.getCurrentStatus())) {
            throw new BusinessException(ErrorCodes.INVALID_STATE,
                    "ERB regularization fee can only be paid while the application is in PAYMENT PENDING.");
        }

        PaymentMaster erbFeeRow = paymentMasterRepository
                .resolveApplicable(PAYMENT_SERVICE_CODE, "ERB_REGULARIZATION_FEE", "PAYMENT PENDING").orElse(null);
        boolean erbFeeEnabled = erbFeeRow != null && Boolean.TRUE.equals(erbFeeRow.getIsEnabled());

        if (!erbFeeEnabled || !paymentEnabled) {
            onErbPaymentConfirmed(applicationNo);
            return mapper.toRenewalResponse(app);
        }

        if (app.getPayableAmount() == null) {
            throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Payable amount is required for ERB regularization");
        }

        PaymentInitiationResponse paymentResp = mastersPaymentClient.initiate(
                buildErbPaymentRequest(app, erbFeeRow.getServiceCode(), app.getPayableAmount()));

        MiningLeaseResponse response = mapper.toRenewalResponse(app);
        response.setRedirectUrl(paymentResp.getRedirectUrl());
        log.info("ERB regularization payment initiated for application {}", applicationNo);
        return response;
    }

    /**
     * Called by the payment callback once the ERB regularization payment is confirmed as
     * PAID. Converges to the same next step reviewApplicationDirector's non-ERB branch
     * already takes: APPROVED BY DIRECTOR, notify the assigned ME to upload the work order.
     */
    @Transactional
    public void onErbPaymentConfirmed(String applicationNo) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository.findByApplicationNumber(applicationNo)
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND, "Application not found: " + applicationNo));

        app.setCurrentStatus("APPROVED BY DIRECTOR");
        ApplicationMaster master = app.getApplicationMaster();
        if (master != null) {
            master.setCurrentStatus("APPROVED BY DIRECTOR");
            master.setApprovedAt(LocalDateTime.now());
            applicationMasterRepository.save(master);
        }
        miningLeaseRenewalApplicationRepository.save(app);

        List<TaskManagement> meTasks = taskManagementRepository
                .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
                        app.getApplicationNumber(), "FMFS SUBMITTED", "MINE ENGINEER", SERVICE_CODE);
        Long meId = (meTasks != null && !meTasks.isEmpty()) ? meTasks.getFirst().getAssignedToUserId() : null;

        if (master != null) {
            createTask(master, app, "MINE ENGINEER", app.getCreatedBy(), meId);
        }

        if (meId != null) {
            UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meId);

            if (me != null && me.getUserId() != null) {
                notificationClient.sendUserNotification(
                        "ERB regularization payment confirmed.",
                        "Please upload the work order for application " + app.getApplicationNumber() + ".",
                        me.getUserId(), MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
            }
        }

        // The MLA-signed / bank guarantee email below is the approval email for this step.
        notifyPromoterBankGuaranteeRequired(app);

        log.info("ERB regularization payment confirmed — application {} transitioned to APPROVED BY DIRECTOR", applicationNo);
    }

    /**
     * Tells the promoter, once the Director has signed the renewal MLA (APPROVED BY
     * DIRECTOR), to deposit the upfront EBB amount or an equivalent Bank Guarantee —
     * by email, in-app notification and SMS, mirroring MiningLeaseService.
     */
    private void notifyPromoterBankGuaranteeRequired(MiningLeaseRenewalApplication app) {

        if (app.getApplicantEmail() != null && !app.getApplicantEmail().isBlank()) {
            notificationClient.sendApprovalMLANotification(
                    app.getApplicantEmail(),
                    app.getApplicantName(),
                    app.getApplicationNumber(),
                    app.getApprovedErb()
            );
        }

        if (app.getCreatedBy() != null) {
            String title = "Mining lease renewal MLA has been signed by the Director.";
            String message = "Director has signed the MLA for renewal Application No. " + app.getApplicationNumber()
                    + ". Please deposit an upfront EBB amount of Nu: " + app.getApprovedErb()
                    + " or an equivalent amount of Bank Guarantee in system and submit the original to the DGM"
                    + (app.getLeaseEndDate() != null ? " with validity till " + app.getLeaseEndDate() : "")
                    + ".";
            notificationClient.sendUserNotification(title, message, app.getCreatedBy(), MENU_ID_APPLICANT, "CITIZEN", true, app.getApplicationNumber());
        }

        smsClient.sendApplicationStatusSms(app.getCreatedBy(), app.getApplicationNumber(), "MLA Issued");
    }

    private PaymentInitiationRequest buildErbPaymentRequest(MiningLeaseRenewalApplication app, String serviceCode, BigDecimal payableAmount) {
        PaymentInitiationRequest.PaymentItemRequest item = new PaymentInitiationRequest.PaymentItemRequest();
        item.setFeeType("ERB_REGULARIZATION_FEE");
        item.setServiceCode(serviceCode);
        item.setDescription("Mining Lease ERB Regularization Fee");
        item.setQuantity(1);
        item.setAmount(payableAmount); // caller-supplied — Director-entered, inherently case-specific

        PaymentInitiationRequest req = new PaymentInitiationRequest();
        req.setApplicationId(app.getApplicationNumber());
        req.setApplicationType("MINING_LEASE_RENEWAL");
        req.setTaxPayerName(app.getApplicantName());
        req.setTaxPayerDocumentNo(app.getApplicantCid());
        req.setTaxPayerNo(app.getApplicantCid());
        req.setPlatform("MAS");
        req.setOnPaidStatus("APPROVED BY DIRECTOR");
        req.setCallbackUrl(selfBaseUrl + "/api/mining-lease/renewal/erb-payment-callback");
        req.setPaymentItems(List.of(item));
        return req;
    }

    @Transactional
    public MiningLeaseResponse reviewApplicationME(@Valid ReviewMiningLeaseApplicationME request, Long userId) {
        log.info("Reviewing renewal mining lease application by Mining Engineer user: {}", userId);

        MiningLeaseRenewalApplication app = findApplicationById(request.getId());
        ApplicationMaster master = app.getApplicationMaster();

        app.setLatestRemarkFocal(request.getRemarks());

        if (request.getStatus() != null) {
            switch (request.getStatus()) {
                case "Approved" -> {
                    // The ME approves the renewal application (after app + DAR both reviewed)
                    // Next step: applicant must submit updated FMFS
                    app.setCurrentStatus("APPLICATION-APPROVED");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("APPLICATION-APPROVED");
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask(master, app, "APPLICANT", userId, app.getCreatedBy());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "FMFS Required",
                                "Your application " + app.getApplicationNumber() + " for Mining Lease Renewal has been approved. Please submit the updated FMFS to proceed.");
                    }
                }
                case "ACCEPTED APP" -> {
                    List<TaskManagement> taskManagement = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(app.getApplicationNumber(),"ASSIGNED","GEOLOGIST", SERVICE_CODE);
                    Long geologistId = null;
                    if (taskManagement != null) {
                        TaskManagement taskManagement1 = taskManagement.getFirst();
                        geologistId = taskManagement1.getAssignedToUserId();
                    }
                    app.setCurrentStatus("GEOLOGIST_REVIEW");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("GEOLOGIST_REVIEW");
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask(master, app, "GEOLOGIST", userId, geologistId);

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Geologist Review",
                                "Your application " + app.getApplicationNumber() + " has been forwarded to the Geologist for review.");
                    }

                    String title = "Application status updated.";
                    String message = "Your application " + app.getApplicationNumber() + " has been forwarded to geologist to review.";
                    String serviceId = MENU_ID_APPLICANT;
                    notificationClient.sendUserNotification(title, message, app.getCreatedBy(), serviceId, "CITIZEN", false, app.getApplicationNumber());
                }
                case "Forwarded FMFS" -> {
                    app.setCurrentStatus("MINING_CHIEF_REVIEW");
                    app.setRemarksME(request.getRemarks());
                    app.setFmfsStatus(request.getFmfsStatus());
                    app.setMeReviewedAt(LocalDateTime.now());

                    // Final data change this data to be included as the mining engineer will edit this data if needed
                    app.setApprovedArea(request.getApprovedArea());
                    app.setApprovedErb(request.getApprovedErb());
                    app.setGeologicalReserve(request.getGeologicalReserve());
                    app.setMineableReserve(request.getMineableReserve());
                    app.setStrippingRatio(request.getStrippingRatio());

                    if (master != null) {
                        master.setCurrentStatus("MINING_CHIEF_REVIEW");
                        applicationMasterRepository.save(master);
                    }

                    // =====================================================
                    // 8. ASSIGN DIRECTOR + CREATE TASK
                    // =====================================================
                    // Region -> HQ region -> escalate is now handled natively by the resolver.
                    UserWorkloadProjection assignedMiningChief =
                            assignMiningChief("MINING_CHIEF_REVIEW", app.getRegionId(), app.getApplicationNumber());

                    assert master != null;
                    createTask(master, app, "MINING_CHIEF_REVIEW", userId, assignedMiningChief.getUserId());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Mining Chief Review",
                                "Your application " + app.getApplicationNumber() + " has been forwarded to the Mining Chief for review.");
                    }

                    if (assignedMiningChief.getEmail() != null) {
                        notificationClient.sendAssignmentNotification(
                                assignedMiningChief.getEmail(),
                                assignedMiningChief.getUsername(),
                                app.getApplicationNumber(),
                                "Mining Chief Review");

                        if(assignedMiningChief.getUserId()!= null) {
                            String title = "An new application has been assigned.";
                            String message = "An application for mining lease has been assigned for review. Application No. "+ app.getApplicationNumber() +" Please login in review the application";
                            String serviceId = MENU_ID_MINING_CHIEF;
                            notificationClient.sendUserNotification(title, message, assignedMiningChief.getUserId(), serviceId, "STAFF", true, app.getApplicationNumber());
                        }else {
                            throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
                        }
                    }
                }
                case "Rejected" -> {
                    if (request.getRemarks() == null || request.getRemarks().trim().isEmpty()) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Remarks are mandatory for rejection.");
                    }
                    app.setCurrentStatus("REJECTED");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());
                    app.setRejectedAt(LocalDateTime.now());
                    app.setRejectionReason(request.getRemarks());

                    if (master != null) {
                        master.setCurrentStatus("REJECTED");
                        applicationMasterRepository.save(master);
                    }

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRejectionNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                request.getRemarks());
                    }
                }
                case "Resubmit FMFS" -> {
                    app.setCurrentStatus("RESUBMIT FMFS");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("RESUBMIT FMFS");
                        applicationMasterRepository.save(master);
                    }

                    createRevisionRecord(app, "ME_REVIEW_FMFS", request.getRemarks(), userId);
                    createTask(master, app, "APPLICANT", userId, app.getCreatedBy());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Mining Engineer Review",
                                request.getRemarks());
                    }
                }
                case "Resubmit Application" -> {
                    app.setCurrentStatus("RESUBMIT APP");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("RESUBMIT APP");
                        applicationMasterRepository.save(master);
                    }

                    createRevisionRecord(app, "ME_REVIEW_APP", request.getRemarks(), userId);
                    createTask(master, app, "APPLICANT", userId, app.getCreatedBy());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Mining Engineer Review",
                                request.getRemarks());
                    }
                }
                case "Resubmit BG" -> {
                    app.setCurrentStatus("RESUBMIT BG");
                    app.setRemarksME(request.getRemarks());
                    app.setMeReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("RESUBMIT BG");
                        applicationMasterRepository.save(master);
                    }

                    createRevisionRecord(app, "ME_REVIEW", request.getRemarks(), userId);
                    createTask(master, app, "APPLICANT", userId, app.getCreatedBy());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Mining Engineer BG Review",
                                request.getRemarks());
                    }
                    if (app.getCreatedBy() != null) {
                        String title = "Bank Guarantee resubmission required.";
                        String message = "Mining Engineer has requested resubmission of the Bank Guarantee for renewal Application No. "
                                + app.getApplicationNumber()
                                + (request.getRemarks() != null && !request.getRemarks().isBlank()
                                        ? ". Remarks: " + request.getRemarks()
                                        : "")
                                + ". Please upload the revised Bank Guarantee in the system.";
                        String serviceId = MENU_ID_APPLICANT;
                        notificationClient.sendUserNotification(title, message, app.getCreatedBy(), serviceId, "CITIZEN", true, app.getApplicationNumber());
                    }
                    smsClient.sendApplicationStatusSms(app.getCreatedBy(), app.getApplicationNumber(), "Revision Required");
                }
                default -> throw new IllegalArgumentException("Application status not recognized");
            }
            miningLeaseRenewalApplicationRepository.save(app);
        }
        return mapper.toRenewalResponse(app);
    }

    /**
     * Resolves the Mining Chief for this renewal flow via the same
     * t_workflow_step rule the main flow uses for its Mining Chief steps.
     */
    @Transactional
    public UserWorkloadProjection assignMiningChief(String triggerStatus, Long regionId, String applicationNumber) {
        var resolved = workflowAssignmentClient.resolve(ASSIGNMENT_POOL_SERVICE_CODE, triggerStatus, regionId, applicationNumber);
        return toProjection(resolved);
    }

    @Transactional
    private void createRevisionRecord(MiningLeaseRenewalApplication miningLeaseApplication, String reviewStage, String geologistRemarks, Long userId) {
        long revisionCount = revisionHistoryRepository.countByApplicationIdAndRevisionStage(miningLeaseApplication.getId(), reviewStage);

        ApplicationRevisionHistory revision = ApplicationRevisionHistory.builder()
                .applicationId(miningLeaseApplication.getId())
                .applicationNumber(miningLeaseApplication.getApplicationNumber())
                .revisionStage(reviewStage)
                .revisionNumber((int) revisionCount + 1)
                .remarks(geologistRemarks)
                .requestedBy(userId)
                .requestedAt(LocalDateTime.now())
                .status("PENDING")
                .createdBy(userId)
                .build();

        revisionHistoryRepository.save(revision);
        log.info("Created revision record #{} for application {} at stage {}", revision.getRevisionNumber(), miningLeaseApplication.getApplicationNumber(), reviewStage);
    }

    public SuccessResponse<List<MiningLeaseResponse>> getAssignedToMineEngineer(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserMineEngineer(userId, pageable);

        } else {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserIdAndSearchMineEngineer(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<MiningLeaseResponse> responsePage =
                page.map(mapper::toRenewalResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    public SuccessResponse<List<MiningLeaseResponse>> getAssignedToGeologist(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserGeologist(userId, pageable);

        } else {

            page = miningLeaseRenewalApplicationRepository
                    .findAssignedToUserAndSearchGeologist(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<MiningLeaseResponse> responsePage =
                page.map(mapper::toRenewalResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    public SuccessResponse<List<MiningLeaseResponse>> getAssignedToMiningChief(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {
            page = miningLeaseRenewalApplicationRepository.findAssignedToUserMiningChief(userId, pageable);
        } else {
            page = miningLeaseRenewalApplicationRepository.findAssignedToUserAndSearchMiningChief(userId, search.trim(), pageable);
        }

        return SuccessResponse.fromPage("Assigned applications fetched successfully", page.map(mapper::toRenewalResponse));
    }

    @Transactional
    public MiningLeaseResponse reviewApplicationGeologist(@Valid ReviewMiningLeaseApplicationGeologist reviewQuarryLeaseApplicationGeologist, Long userId) {
        log.info("Reviewing renewal mining lease application by Geologist user: {}", userId);

        MiningLeaseRenewalApplication miningLeaseRenewalApplication = findApplicationById(reviewQuarryLeaseApplicationGeologist.getId());
        ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();

        miningLeaseRenewalApplication.setLatestRemarkFocal(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());

        if(reviewQuarryLeaseApplicationGeologist.getStatus() != null) {
            switch (reviewQuarryLeaseApplicationGeologist.getStatus()) {
                case "ACCEPTED" -> {
                    if (Objects.equals(miningLeaseRenewalApplication.getCurrentStatus(), "ACCEPTED DAR MPCD")) {
                        miningLeaseRenewalApplication.setCurrentStatus("APPROVED");
                    }else {
                        miningLeaseRenewalApplication.setCurrentStatus("ACCEPTED DAR");
                    }

                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus(miningLeaseRenewalApplication.getCurrentStatus());
                        applicationMasterRepository.save(applicationMaster);
                    }

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Mining Engineer Review",
                                "Your application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been forwarded to the Mining Engineer for review.");
                    }

                    String title = "Application status updated.";
                    String message = "Your application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been forwarded to geologist to review.";
                    String serviceId = MENU_ID_APPLICANT;
                    notificationClient.sendUserNotification(title, message, miningLeaseRenewalApplication.getCreatedBy(), serviceId, "CITIZEN", false, miningLeaseRenewalApplication.getApplicationNumber());
                }
                case "ACCEPTED GR" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("APPROVED GR");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("APPROVED GR");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    assert applicationMaster != null;
                    createTask(applicationMaster, miningLeaseRenewalApplication, "APPLICANT", userId, miningLeaseRenewalApplication.getCreatedBy());

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "GR APPROVED",
                                "Geological Report for application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been accepted. Please upload mining lease application and PFS to proceed further.");
                    }

                    if(miningLeaseRenewalApplication.getCreatedBy() != null) {
                        String title = "Geological report has been approved.";
                        String message = "Geological Report for application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been accepted. Please upload mining lease application and PFS to proceed further.";
                        String serviceId = MENU_ID_APPLICANT;
                        notificationClient.sendUserNotification(title, message, miningLeaseRenewalApplication.getCreatedBy(), serviceId, "CITIZEN", true, miningLeaseRenewalApplication.getApplicationNumber());
                    }else {
                        throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
                    }
                }
                case "ACCEPTED FMFS" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("ACCEPTED FMFS");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("ACCEPTED FMFS");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    assert applicationMaster != null;
                    createTask(applicationMaster, miningLeaseRenewalApplication, "MINING_ENGINEER", userId, userId);

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Mining Engineer Review",
                                "Your application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been forwarded to the Mining Engineer for review.");
                    }
                }
                case "Rejected" -> {
                    if (reviewQuarryLeaseApplicationGeologist.getGeologistRemarks() == null
                            || reviewQuarryLeaseApplicationGeologist.getGeologistRemarks().trim().isEmpty()) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Remarks are mandatory for rejection.");
                    }
                    miningLeaseRenewalApplication.setCurrentStatus("REJECTED");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());
                    miningLeaseRenewalApplication.setRejectedAt(LocalDateTime.now());
                    miningLeaseRenewalApplication.setRejectionReason(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("REJECTED");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendRejectionNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    }
                }
                case "Resubmit PFS" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("RESUBMIT PFS");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("RESUBMIT PFS");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    createRevisionRecord(miningLeaseRenewalApplication, "GEOLOGIST_REVIEW", reviewQuarryLeaseApplicationGeologist.getGeologistRemarks(), userId);
                    createTask(applicationMaster, miningLeaseRenewalApplication, "APPLICANT", userId, miningLeaseRenewalApplication.getCreatedBy());

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Geologist Review",
                                reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    }
                }
                case "Resubmit Application" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("RESUBMIT APP GEOLOGIST");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("RESUBMIT APP GEOLOGIST");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    createRevisionRecord(miningLeaseRenewalApplication, "GEOLOGIST_REVIEW", reviewQuarryLeaseApplicationGeologist.getGeologistRemarks(), userId);
                    createTask(applicationMaster, miningLeaseRenewalApplication, "APPLICANT", userId, miningLeaseRenewalApplication.getCreatedBy());

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Geologist Review",
                                reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    }
                }
                case "FMFS Review" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("ADDITIONAL DATA NEEDED FMFS");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("ADDITIONAL DATA NEEDED FMFS");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    createRevisionRecord(miningLeaseRenewalApplication, "GEOLOGIST_REVIEW", reviewQuarryLeaseApplicationGeologist.getGeologistRemarks(), userId);
                    createTask(applicationMaster, miningLeaseRenewalApplication, "APPLICANT", userId, userId);

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Geologist Review",
                                reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    }
                }
                case "RESUBMIT-RENEWAL" -> {
                    miningLeaseRenewalApplication.setCurrentStatus("RESUBMIT-RENEWAL");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("RESUBMIT-RENEWAL");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    createRevisionRecord(miningLeaseRenewalApplication, "GEOLOGIST_REVIEW", reviewQuarryLeaseApplicationGeologist.getGeologistRemarks(), userId);
                    assert applicationMaster != null;
                    createTask(applicationMaster, miningLeaseRenewalApplication, "APPLICANT", userId, miningLeaseRenewalApplication.getCreatedBy());

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Geologist Review",
                                reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    }
                }
                case "GEOLOGIST-APPROVED" -> {
                    if (reviewQuarryLeaseApplicationGeologist.getApprovedGeologicalFileId() == null
                            || reviewQuarryLeaseApplicationGeologist.getApprovedGeologicalFileId().isBlank()) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD,
                                "Approval Letter must be attached before approving.");
                    }
                    miningLeaseRenewalApplication.setCurrentStatus("GEOLOGIST-APPROVED");
                    miningLeaseRenewalApplication.setRemarksGeologist(reviewQuarryLeaseApplicationGeologist.getGeologistRemarks());
                    miningLeaseRenewalApplication.setGeologistReviewedAt(LocalDateTime.now());
                    miningLeaseRenewalApplication.setApprovedGeologicalFileId(reviewQuarryLeaseApplicationGeologist.getApprovedGeologicalFileId());

                    if (applicationMaster != null) {
                        applicationMaster.setCurrentStatus("GEOLOGIST-APPROVED");
                        applicationMasterRepository.save(applicationMaster);
                    }

                    // Route back to the previously assigned Mining Engineer
                    List<TaskManagement> meTasks = taskManagementRepository
                            .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
                                    miningLeaseRenewalApplication.getApplicationNumber(), "ASSIGNED", "MINE ENGINEER", SERVICE_CODE);
                    Long meId = (meTasks != null && !meTasks.isEmpty()) ? meTasks.getFirst().getAssignedToUserId() : null;

                    assert applicationMaster != null;
                    createTask(applicationMaster, miningLeaseRenewalApplication, "MINE ENGINEER", userId, meId);

                    if (miningLeaseRenewalApplication.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                miningLeaseRenewalApplication.getApplicantEmail(),
                                miningLeaseRenewalApplication.getApplicantName(),
                                miningLeaseRenewalApplication.getApplicationNumber(),
                                "Mining Engineer Review",
                                "Your application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been forwarded to the Mining Engineer for review.");
                    }

                    if (meId != null) {
                        UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meId);
                        if (me != null && me.getEmail() != null) {
                            notificationClient.sendAssignmentNotification(
                                    me.getEmail(),
                                    me.getUsername(),
                                    miningLeaseRenewalApplication.getApplicationNumber(),
                                    "Mining Engineer Review");
                        }
                    }
                }
                default -> throw new IllegalArgumentException("Application status not recognized");
            }
            miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    @Transactional
    public MiningLeaseResponse submitLLC(@Valid MiningLeaseLLCRequest request) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        if (request.getApplicationNo() != null) {
            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());
            if (miningLeaseRenewalApplication1.isPresent()) {
                miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();
                ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();
                applicationMaster.setCurrentStatus("LLC UPLOADED");
                miningLeaseRenewalApplication.setLlcMineEngineerDocId(request.getLLCDocId());
                miningLeaseRenewalApplication.setCurrentStatus("LLC UPLOADED");
                applicationMasterRepository.save(applicationMaster);
                miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);

                if(miningLeaseRenewalApplication.getCreatedBy() != null) {
                    String title = "LLC has been uploaded by mine engineer.";
                    String message = "LLC for you application has been uploaded by mine engineer.";
                    String serviceId = MENU_ID_APPLICANT;
                    notificationClient.sendUserNotification(title, message, miningLeaseRenewalApplication.getCreatedBy(), serviceId, "CITIZEN", false, miningLeaseRenewalApplication.getApplicationNumber());
                }

            }else {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    @Transactional
    public MiningLeaseResponse submitFMFS(@Valid MiningLeaseFMFSRequest request, Long userId) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        new TaskManagement();
        TaskManagement taskManagement;
        if (request.getApplicationNo() != null) {
            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());
            List<TaskManagement> taskManagements = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(request.getApplicationNo(),"ASSIGNED", "MINE ENGINEER", SERVICE_CODE);
            if (miningLeaseRenewalApplication1.isPresent()) {
                if (taskManagements != null && !taskManagements.isEmpty()) {
                    taskManagement = taskManagements.getFirst();
                    miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();
                    ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();
                    miningLeaseRenewalApplication.setFmfsDocId(request.getFmfsDocId());
                    miningLeaseRenewalApplication.setTorFileId(request.getTorFileId());
                    miningLeaseRenewalApplication.setCurrentStatus("FMFS SUBMITTED");
                    applicationMaster.setCurrentStatus("FMFS SUBMITTED");
                    applicationMasterRepository.save(applicationMaster);
                    miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);


                    createTask(applicationMaster, miningLeaseRenewalApplication, "MINE ENGINEER", userId, taskManagement.getAssignedToUserId());
                    UserWorkloadProjection userWorkloadProjection = miningLeaseRenewalApplicationRepository.findUserDetailsME(taskManagement.getAssignedToUserId());

                    notifyApplicantAndMineEngineerOfSubmission(miningLeaseRenewalApplication, userWorkloadProjection, "FMFS");

                    if (userWorkloadProjection != null && userWorkloadProjection.getUserId() != null) {
                        String title = "Mining lease application has been assigned for FMFS review.";
                        String message = "Mining lease application has been  assigned for FMFS review.";
                        String serviceId = MENU_ID_MINE_ENGINEER;
                        notificationClient.sendUserNotification(title, message, userWorkloadProjection.getUserId(), serviceId, "STAFF", true, miningLeaseRenewalApplication.getApplicationNumber());
                    }
                }

            }else {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    /**
     * After an FMFS / EC submission: acknowledge to the applicant and email the
     * Mine Engineer who has to review it. {@code document} is "FMFS" or "EC".
     */
    private void notifyApplicantAndMineEngineerOfSubmission(MiningLeaseRenewalApplication app,
                                                            UserWorkloadProjection mineEngineer,
                                                            String document) {
        if (app.getApplicantEmail() != null && !app.getApplicantEmail().isBlank()) {
            notificationClient.sendStatusUpdateNotification(
                    app.getApplicantEmail(),
                    app.getApplicantName(),
                    app.getApplicationNumber(),
                    document + " SUBMITTED",
                    "Your " + document + " for renewal application " + app.getApplicationNumber()
                            + " has been submitted and assigned for review.");
        }

        if (mineEngineer != null && mineEngineer.getEmail() != null && !mineEngineer.getEmail().isBlank()) {
            notificationClient.sendAssignmentNotification(
                    mineEngineer.getEmail(),
                    mineEngineer.getUsername(),
                    app.getApplicationNumber(),
                    "Renewal " + document + " Review");
        } else {
            log.warn("No active Mine Engineer email for {} review of renewal application {}", document, app.getApplicationNumber());
        }
    }

    @Transactional
    public MiningLeaseResponse submitEC(@Valid MiningLeaseFMFSRequest request, Long userId) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        new TaskManagement();
        TaskManagement taskManagement;

        if (request.getApplicationNo() != null) {
            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());
            List<TaskManagement> taskManagements = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(request.getApplicationNo(),"ASSIGNED", "MINE ENGINEER", SERVICE_CODE);

            if (miningLeaseRenewalApplication1.isPresent()) {
                if (taskManagements != null && !taskManagements.isEmpty()) {
                    taskManagement = taskManagements.getFirst();

                    miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();

                    ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();

                    // New Requirement from client side
                    if(request.getEcFileId() != null && request.getEcNumber() != null && request.getEcExpiryDate() != null) {
                        miningLeaseRenewalApplication.setEcFileId(request.getEcFileId());
                        miningLeaseRenewalApplication.setEcNumber(request.getEcNumber());
                        miningLeaseRenewalApplication.setEcExpiryDate(request.getEcExpiryDate());
                        miningLeaseRenewalApplication.setECStatus("ACTIVE");
                    }else{
                        throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION, "EC DETAILS HAS TO BE SUBMITTED");
                    }

                    miningLeaseRenewalApplication.setCurrentStatus("EC SUBMITTED");
                    applicationMaster.setCurrentStatus("EC SUBMITTED");
                    applicationMasterRepository.save(applicationMaster);
                    miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);


                    createTask(applicationMaster, miningLeaseRenewalApplication, "MINE ENGINEER", userId, taskManagement.getAssignedToUserId());

                    UserWorkloadProjection userWorkloadProjection = miningLeaseRenewalApplicationRepository.findUserDetailsME(taskManagement.getAssignedToUserId());

                    notifyApplicantAndMineEngineerOfSubmission(miningLeaseRenewalApplication, userWorkloadProjection, "EC");

                    if (userWorkloadProjection != null && userWorkloadProjection.getUserId() != null) {
                        String title = "Mining lease application has been assigned for EC review.";
                        String message = "Mining lease application has been  assigned for EC review.";
                        String serviceId = MENU_ID_MINE_ENGINEER;
                        notificationClient.sendUserNotification(title, message, userWorkloadProjection.getUserId(), serviceId, "STAFF", true, miningLeaseRenewalApplication.getApplicationNumber());
                    }
                }

            }else {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    @Transactional
    public MiningLeaseResponse reviewApplicationChief(@Valid ReviewMiningLeaseApplicationChief request, Long userId) {
        log.info("Reviewing quarry lease application by Mining Chief user: {}", userId);

        MiningLeaseRenewalApplication app = findApplicationById(request.getId());
        ApplicationMaster master = app.getApplicationMaster();

        TaskManagement task = taskManagementRepository.findByApplicationNumberAndAssignedToRoleAndTaskStatusAndServiceCode
                (app.getApplicationNumber(),"DIRECTOR", "RENEWAL APPLICATION", SERVICE_CODE);

        // Null when the Director assignment at renewal submission was escalated (no task created).
        Long directorId = task != null ? task.getAssignedToUserId() : null;

        app.setLatestRemarkFocal(request.getRemarks());

        if (request.getStatus() != null) {
            switch (request.getStatus()) {
                case "Approved" -> {
                    app.setCurrentStatus("FORWARDED TO DIRECTOR");
                    app.setRemarksChief(request.getRemarks());
                    app.setChiefReviewedAt(LocalDateTime.now());
                    app.setFmfsId(generateFMFSId());
                    if (master != null) {
                        master.setCurrentStatus("FORWARDED TO DIRECTOR");
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask(master, app, "DIRECTOR", userId, directorId);

                    UserWorkloadProjection fetchDirectorDetails  = directorId != null
                            ? miningLeaseApplicationRepository.findUserDetails(directorId)
                            : null;

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendStatusUpdateNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Director Review",
                                request.getRemarks());
                    }

                    if (fetchDirectorDetails != null && fetchDirectorDetails.getEmail() != null && !fetchDirectorDetails.getEmail().isBlank()) {
                        notificationClient.sendAssignmentNotification(
                                fetchDirectorDetails.getEmail(),
                                fetchDirectorDetails.getUsername(),
                                app.getApplicationNumber(),
                                "Director Review");
                    }
                }
                case "Rejected" -> {
                    if (request.getRemarks() == null || request.getRemarks().trim().isEmpty()) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Remarks are mandatory for rejection.");
                    }
                    app.setCurrentStatus("REJECTED");
                    app.setRemarksChief(request.getRemarks());
                    app.setChiefReviewedAt(LocalDateTime.now());
                    app.setRejectedAt(LocalDateTime.now());
                    app.setRejectionReason(request.getRemarks());

                    if (master != null) {
                        master.setCurrentStatus("REJECTED");
                        applicationMasterRepository.save(master);
                    }

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRejectionNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                request.getRemarks());
                    }
                }
                case "Return" -> {
                    // Return to Mining Engineer for additional info
                    app.setCurrentStatus("ME_REVIEW");
                    app.setRemarksChief(request.getRemarks());
                    app.setChiefReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("ME_REVIEW");
                        applicationMasterRepository.save(master);
                    }

                    // Region -> HQ region -> escalate is now handled natively by the resolver.
                    UserWorkloadProjection meTasks = assignMineEngineer(app.getRegionId(), app.getApplicationNumber());

//                    List<TaskManagement> meTasks = taskManagementRepository
//                            .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
//                                    app.getApplicationNumber(), "FMFS SUBMITTED", "MINE ENGINEER", SERVICE_CODE);
//                    Long meId = (meTasks != null && !meTasks.isEmpty()) ? meTasks.getFirst().getAssignedToUserId() : null;

                    assert master != null;
                    createTask(master, app, "MINE ENGINEER", userId, meTasks.getUserId());

                    if (meTasks.getUserId() != null) {
                        UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meTasks.getUserId());

                        if (me != null && me.getUserId() != null) {
                            notificationClient.sendUserNotification(
                                    "Application returned for review.",
                                    "The Mining Chief has returned application " + app.getApplicationNumber() + " for additional review.",
                                    me.getUserId(), MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
                        }
                    }
                }
                case "Send Comments" -> {
                    // Chief requests additional info directly from applicant
                    app.setCurrentStatus("CHIEF-RESUBMIT");
                    app.setRemarksChief(request.getRemarks());
                    app.setChiefReviewedAt(LocalDateTime.now());

                    if (master != null) {
                        master.setCurrentStatus("CHIEF-RESUBMIT");
                        applicationMasterRepository.save(master);
                    }

                    assert master != null;
                    createTask(master, app, "APPLICANT", userId, app.getCreatedBy());

                    if (app.getApplicantEmail() != null) {
                        notificationClient.sendRevisionRequestNotification(
                                app.getApplicantEmail(),
                                app.getApplicantName(),
                                app.getApplicationNumber(),
                                "Mining Chief Review",
                                request.getRemarks());
                    }
                }
                default -> throw new IllegalArgumentException("Application status not recognized");
            }
            miningLeaseRenewalApplicationRepository.save(app);
        }
        return mapper.toRenewalResponse(app);
    }

    private synchronized String generateFMFSId() {

        String year = String.valueOf(LocalDate.now().getYear());
        String prefix = "FMFS-" + year + "-";

        String lastFmfsId = miningLeaseApplicationRepository.findLastFmfsId(prefix);

        int nextNumber = 1;

        if (lastFmfsId != null && !lastFmfsId.isBlank()) {
            // Example: FMFS-2026-00012
            String lastNumber = lastFmfsId.substring(prefix.length());
            nextNumber = Integer.parseInt(lastNumber) + 1;
        }

        return prefix + String.format("%05d", nextNumber);
    }

    @Transactional
    public MiningLeaseResponse submitWorkOrder(@Valid MiningLeaseWorkOrderRequest request) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        if (request.getApplicationNo() != null) {
            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());
            if (miningLeaseRenewalApplication1.isPresent()) {
                miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();
                ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();
                LocalDateTime now = LocalDateTime.now();
                applicationMaster.setCurrentStatus("MINING RENEWAL APPROVED");
                applicationMaster.setApprovedAt(now);
                applicationMaster.setCompletedAt(now);
                miningLeaseRenewalApplication.setWorkOrderDocId(request.getWorkOrderDocId());
                miningLeaseRenewalApplication.setWorkOrderRemarks(request.getRemarks());
                miningLeaseRenewalApplication.setCurrentStatus("MINING RENEWAL APPROVED");
                applicationMasterRepository.save(applicationMaster);
                miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);

                siteProvisioningService.refreshSiteLocationForRenewal(miningLeaseRenewalApplication);

                updateLeaseApplicationStatus(miningLeaseRenewalApplication, request.getApplicationNo(), "MINING RENEWAL APPROVED", "MINING RENEWAL APPROVED");

                if(miningLeaseRenewalApplication.getCreatedBy() != null) {
                    String title = "Work order has been uploaded by mine engineer.";
                    String message = "Work order for your application has been uploaded by mine engineer. Your application " + miningLeaseRenewalApplication.getApplicationNumber() + " for Mining Lease Renewal has been approved.";
                    String serviceId = MENU_ID_APPLICANT;
                    notificationClient.sendUserNotification(title, message, miningLeaseRenewalApplication.getCreatedBy(), serviceId, "CITIZEN", false, miningLeaseRenewalApplication.getApplicationNumber());
                }



            }else {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }


    private void updateLeaseApplicationStatus(MiningLeaseRenewalApplication miningLeaseRenewalApplication, String appNo, String miningStatus, String quarryStatus) {
        String serviceType = "";
        ApplicationMaster master = null;

        Optional<MiningLeaseApplication> miningLeaseApplication =
                miningLeaseApplicationRepository.findByApplicationNumber(appNo);

        LocalDate now = LocalDate.now();
        LocalDate endDate = now.plusYears(miningLeaseRenewalApplication.getProposedLeaseRenewalPeriod());

        if (miningLeaseApplication.isPresent()) {
            MiningLeaseApplication application = miningLeaseApplication.get();
            application.setApplicantEmail(miningLeaseRenewalApplication.getApplicantEmail());
            application.setApplicantContact(miningLeaseRenewalApplication.getApplicantContact());
            application.setLlcDocId(miningLeaseRenewalApplication.getLlcMineEngineerDocId());
            application.setFmfsDocId(miningLeaseRenewalApplication.getFmfsDocId());
            application.setNotesheetDocId(miningLeaseRenewalApplication.getNoteSheetDocId());
            application.setWorkOrderDocId(miningLeaseRenewalApplication.getWorkOrderDocId());
            application.setMlaDocId(miningLeaseRenewalApplication.getMlaDocId());
            application.setApprovedLeasePeriod(String.valueOf(miningLeaseRenewalApplication.getProposedLeaseRenewalPeriod()));
            application.setLeaseStartDate(now);
            application.setLeaseEndDate(endDate);

            // Update data to be populated in main application table
            // These data will be updated by the Mining engineer
            // New change after final UAT
            application.setApprovedArea(miningLeaseRenewalApplication.getApprovedArea());
            application.setApprovedErb(miningLeaseRenewalApplication.getApprovedErb());
            application.setGeologicalReserve(miningLeaseRenewalApplication.getGeologicalReserve());
            application.setMineableReserve(miningLeaseRenewalApplication.getMineableReserve());
            application.setStrippingRatio(miningLeaseRenewalApplication.getStrippingRatio());

            application.setCurrentStatus(miningStatus);
            master = application.getApplicationMaster();
            master.setCurrentStatus(miningStatus);
            serviceType = "MINING_LEASE";
            applicationMasterRepository.save(master);
            miningLeaseApplicationRepository.save(application);
        }

        Optional<HouseholdPermitThresholdEntity> householdPermitThresholdEntity = householdPermitThresholdRepository.findByApplicationNoAndServiceType(appNo, serviceType);

        if (householdPermitThresholdEntity.isPresent()) {
            HouseholdPermitThresholdEntity thresholdEntity = householdPermitThresholdEntity.get();
            thresholdEntity.setStatus(quarryStatus);

            householdPermitThresholdRepository.save(thresholdEntity);
        }else {
            throw new BusinessException(ErrorCodes.BUSINESS_RULE_VIOLATION, "The application is not present in household permit table.");
        }
    }

    @Transactional
    public MiningLeaseResponse submitMLA(@Valid MiningLeaseMLARequest request, Long userId) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        if (request.getApplicationNo() != null) {
            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());

            if (miningLeaseRenewalApplication1.isPresent()) {

                miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();
                ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();

                miningLeaseRenewalApplication.setMlaDocId(request.getMlaDocId());
                miningLeaseRenewalApplication.setWorkOrderDocId(request.getWorkOrderDocId());

                miningLeaseRenewalApplication.setMlaStatus("SUBMITTED");
                miningLeaseRenewalApplication.setCurrentStatus("MLA SUBMITTED");

//                miningLeaseRenewalApplication.setLeaseStartDate(request.getLeaseStartDate());
//                miningLeaseRenewalApplication.setLeaseEndDate(request.getLeaseEndDate());

                applicationMaster.setCurrentStatus("MLA SUBMITTED");

                applicationMasterRepository.save(applicationMaster);
                miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);


                List<String> status = new ArrayList<>();

                status.add("SUBMITTED");
                status.add("PAYMENT PENDING");

                List<TaskManagement> taskManagement = taskManagementRepository.findByApplicationNumberAndTaskStatusInAndAssignedToRole(miningLeaseRenewalApplication.getApplicationNumber(),status,"DIRECTOR");

                Long directorId = null;

                if (taskManagement != null) {
                    TaskManagement taskManagement1 = taskManagement.getFirst();
                    directorId = taskManagement1.getAssignedToUserId();
                }

                createTask(applicationMaster,miningLeaseRenewalApplication,"DIRECTOR", userId, directorId);

                UserWorkloadProjection assignedDirectorDetails = miningLeaseApplicationRepository.findUserDetails(directorId);

                if(assignedDirectorDetails.getUserId() != null) {
                    String title = "Mining lease application has been assigned for MLA review.";
                    String message = "Mining lease application has been  assigned for MLA review.";
                    String serviceId = MENU_ID_DIRECTOR;
                    notificationClient.sendUserNotification(title, message, assignedDirectorDetails.getUserId(), serviceId, "STAFF", true, miningLeaseRenewalApplication.getApplicationNumber());
                }

            }else {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    @Transactional
    public MiningLeaseResponse submitNotesheetAndMLA(@Valid RenewalNotesheetMlaRequest request, Long userId) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(request.getApplicationNo())
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

        String currentStatus = app.getCurrentStatus();
        if (!"DIRECTOR APPROVED FMFS".equals(currentStatus) && !"APPROVED BY MINISTRY".equals(currentStatus)) {
            throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
        }

        ApplicationMaster master = app.getApplicationMaster();

        app.setNoteSheetDocId(request.getNoteSheetDocId());
        app.setMlaDocId(request.getMlaDocId());
        app.setMlaStatus("SUBMITTED");
        app.setErbRegularizationRequired(request.isErbRegularizationRequired());
        app.setPayableAmount(request.getPayableAmount());
        app.setCurrentStatus("MLA SUBMITTED");

        app.setLeaseStartDate(request.getLeaseStartDate());
        app.setLeaseEndDate(request.getLeaseEndDate());

        if (master != null) {
            master.setCurrentStatus("MLA SUBMITTED");
            applicationMasterRepository.save(master);
        }

        // Route to Director for final approval
        UserWorkloadProjection director = assignDirector(app.getRegionId(), app.getApplicationNumber());
        assert master != null;
        createTask(master, app, "DIRECTOR", userId, director.getUserId());

        if (director.getEmail() != null) {
            notificationClient.sendAssignmentNotification(
                    director.getEmail(),
                    director.getUsername(),
                    app.getApplicationNumber(),
                    "Final Approval - MLA Review");
        }

        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    @Transactional
    public MiningLeaseResponse submitNoteSheet(@Valid MiningLeaseNoteSheetRequest request) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(request.getApplicationNo())
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

        ApplicationMaster master = app.getApplicationMaster();
        app.setNoteSheetDocId(request.getNoteSheetDocId());
        app.setCurrentStatus("APPROVED BY MINISTRY");
        app.setLeaseStartDate(request.getLeaseStartDate());
        app.setLeaseEndDate(request.getLeaseEndDate());

        if (master != null) {
            master.setCurrentStatus("APPROVED BY MINISTRY");
            applicationMasterRepository.save(master);
        }

        if (app.getCreatedBy() != null) {
            notificationClient.sendUserNotification(
                    "Note sheet has been uploaded.",
                    "The note sheet for your application " + app.getApplicationNumber() + " has been uploaded by the Mine Engineer.",
                    app.getCreatedBy(), MENU_ID_APPLICANT, "CITIZEN", false, app.getApplicationNumber());
        }

        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    @Transactional
    public MiningLeaseResponse saveDraft(@Valid RenewalMiningLeaseRequest request, Long userId) {
        Optional<MiningLeaseRenewalApplication> existing =
                miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNumber());

        MiningLeaseRenewalApplication app;
        if (existing.isPresent()) {
            app = existing.get();
            if (!"DRAFT".equals(app.getCurrentStatus())) {
                throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
            }
        } else {
            MiningLeaseApplication miningLeaseApplication = miningLeaseApplicationRepository
                    .findByApplicationNumber(request.getApplicationNumber())
                    .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

            app = new MiningLeaseRenewalApplication();
            app.setApplicationMaster(miningLeaseApplication.getApplicationMaster());
            app.setCreatedBy(userId);
        }

        mapRequestToApplication(request, app);
        app.setCurrentStatus("DRAFT");
        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    @Transactional
    public MiningLeaseResponse resubmitApplication(@Valid RenewalApplicationResubmitRequest request, Long userId) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(request.getApplicationNumber())
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

        String currentStatus = app.getCurrentStatus();
        // "RESUBMIT GR"/"RESUBMIT PFS" are also geologist-review revision requests (same switch
        // block as RESUBMIT-RENEWAL) and route back to the geologist just like it — without these,
        // a promoter asked to resubmit their GR or PFS by the geologist was permanently stuck.
        boolean isGeologistResubmit = Set.of("RESUBMIT-RENEWAL", "RESUBMIT GR", "RESUBMIT PFS").contains(currentStatus);
        if (!"RESUBMIT APP".equals(currentStatus) && !isGeologistResubmit) {
            throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND);
        }

        app.setApplicantCid(request.getApplicantCid());
        app.setApplicantContact(request.getApplicantContact());
        app.setApplicantEmail(request.getApplicantEmail());
        app.setApplicantType(request.getApplicantType());
        app.setPostalAddress(request.getPostalAddress());
        app.setTelephoneNo(request.getTelephoneNo());
        app.setLeaseEndDate(request.getLeaseEndDate());
        app.setLeasePeriodYears(request.getLeasePeriodYears());
        app.setProposedLeaseRenewalPeriod(request.getProposedLeaseRenewalPeriod());
        app.setPlaceOfMiningActivity(request.getPlaceOfMiningActivity());
        app.setDungkhag(request.getDungkhag());
        app.setDepositAssessmentReportId(request.getDepositAssessmentReportId());
        app.setGeologicalAssessmentReportId(request.getGeologicalAssessmentReportId());
        app.setGeologicalMapsCrossSectionsId(request.getGeologicalMapsCrossSectionsId());
        app.setKmzId(request.getKmzId());
        app.setValidTaxClearanceId(request.getValidTaxClearanceId());
        app.setDeclarationStatus(request.isDeclarationStatus());

        if (request.getDzongkhag() != null && !request.getDzongkhag().isEmpty()) {
            DzongkhagLookup dzongkhag = dzongkhagLookupRepository
                    .findById(request.getDzongkhag())
                    .orElseThrow(() -> new RuntimeException("Invalid Dzongkhag ID"));
            app.setDzongkhag(dzongkhag);
        }

        if (request.getGewog() != null && !request.getGewog().isEmpty()) {
            GewogLookup gewog = (GewogLookup) gewogLookupRepository
                    .findByGewogId(request.getGewog())
                    .orElseThrow(() -> new RuntimeException("Invalid Gewog ID"));
            app.setGewog(gewog);
        }

        if (request.getNearestVillage() != null && !request.getNearestVillage().isEmpty()) {
            VillageLookup village = (VillageLookup) villageLookupRepository
                    .findByVillageSerialNo(Integer.parseInt(request.getNearestVillage()))
                    .orElseThrow(() -> new RuntimeException("Invalid Village ID"));
            app.setNearestVillage(village);
        }

        ApplicationMaster master = app.getApplicationMaster();

        if (isGeologistResubmit) {
            // Resubmission after Geologist sent back → re-assign to Geologist
            app.setCurrentStatus("RESUBMITTED APPLICATION GEO");
            if (master != null) {
                master.setCurrentStatus("RESUBMITTED APPLICATION GEO");
                applicationMasterRepository.save(master);
            }

            List<TaskManagement> geologistTasks = taskManagementRepository
                    .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
                            app.getApplicationNumber(), "ASSIGNED", "GEOLOGIST", SERVICE_CODE);
            Long geologistId = (geologistTasks != null && !geologistTasks.isEmpty())
                    ? geologistTasks.getFirst().getAssignedToUserId() : null;

            if (master != null && geologistId != null) {
                createTask(master, app, "GEOLOGIST", userId, geologistId);
                UserWorkloadProjection geologist = miningLeaseRenewalApplicationRepository.findUserDetailsME(geologistId);
                if (geologist != null && geologist.getUserId() != null) {
                    notificationClient.sendUserNotification(
                            "Renewal application resubmitted.",
                            "The applicant has resubmitted the renewal application " + app.getApplicationNumber() + " for your review.",
                            geologist.getUserId(), MENU_ID_GEOLOGIST, "STAFF", true, app.getApplicationNumber());
                }
            }
        } else {
            // Resubmission after ME sent back → re-assign to ME
            app.setCurrentStatus("RESUBMITTED APPLICATION ME");
            if (master != null) {
                master.setCurrentStatus("RESUBMITTED APPLICATION ME");
                applicationMasterRepository.save(master);
            }

            List<TaskManagement> tasks = taskManagementRepository
                    .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
                            app.getApplicationNumber(), "ASSIGNED", "MINE ENGINEER", SERVICE_CODE);
            Long meId = (tasks != null && !tasks.isEmpty()) ? tasks.getFirst().getAssignedToUserId() : null;

            if (master != null && meId != null) {
                createTask(master, app, "MINE ENGINEER", userId, meId);
                UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meId);
                if (me != null && me.getUserId() != null) {
                    notificationClient.sendUserNotification(
                            "Renewal application resubmitted.",
                            "The applicant has resubmitted the renewal application " + app.getApplicationNumber() + " for your review.",
                            me.getUserId(), MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
                }
            }
        }

        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    @Transactional
    public MiningLeaseResponse resubmitFMFS(@Valid MiningLeaseFMFSRequest request, Long userId) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(request.getApplicationNo())
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

        ApplicationMaster master = app.getApplicationMaster();
        app.setFmfsDocId(request.getFmfsDocId());

        if ("CHIEF-RESUBMIT".equals(app.getCurrentStatus())) {
            // Resubmission after Chief sent back → re-assign to Chief
            app.setCurrentStatus("MINING_CHIEF_REVIEW");
            if (master != null) {
                master.setCurrentStatus("MINING_CHIEF_REVIEW");
                applicationMasterRepository.save(master);
            }

            // Region -> HQ region -> escalate is now handled natively by the resolver.
            UserWorkloadProjection assignedMiningChief = assignMiningChief("MINING_CHIEF_REVIEW", app.getRegionId(), app.getApplicationNumber());

            if (master != null) {
                createTask(master, app, "MINING_CHIEF", userId, assignedMiningChief.getUserId());
                if (assignedMiningChief.getUserId() != null) {
                    notificationClient.sendUserNotification(
                            "FMFS resubmitted.",
                            "The applicant has resubmitted the FMFS for application " + app.getApplicationNumber() + ".",
                            assignedMiningChief.getUserId(), MENU_ID_MINING_CHIEF, "STAFF", true, app.getApplicationNumber());
                }
            }
        } else {
            // Resubmission after ME sent back → re-assign to ME
            app.setCurrentStatus("FMFS SUBMITTED");
            if (master != null) {
                master.setCurrentStatus("FMFS SUBMITTED");
                applicationMasterRepository.save(master);
            }

            List<TaskManagement> tasks = taskManagementRepository
                    .findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(
                            app.getApplicationNumber(), "FMFS SUBMITTED", "MINE ENGINEER", SERVICE_CODE);
            Long meId = (tasks != null && !tasks.isEmpty()) ? tasks.getFirst().getAssignedToUserId() : null;

            if (master != null && meId != null) {
                createTask(master, app, "MINE ENGINEER", userId, meId);
                UserWorkloadProjection me = miningLeaseRenewalApplicationRepository.findUserDetailsME(meId);
                if (me != null && me.getUserId() != null) {
                    notificationClient.sendUserNotification(
                            "FMFS resubmitted.",
                            "The applicant has resubmitted the FMFS for application " + app.getApplicationNumber() + ".",
                            me.getUserId(), MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
                }
            }
        }

        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    @Transactional
    public MiningLeaseResponse applicantSignMLA(@Valid MiningLeaseMLARequest request, Long userId) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(request.getApplicationNo())
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));

        ApplicationMaster master = app.getApplicationMaster();
        app.setMlaDocId(request.getMlaDocId());
        app.setMlaStatus("APPLICANT SIGNED");
        app.setCurrentStatus("APPLICANT SIGNED MLA");

        if (master != null) {
            master.setCurrentStatus("APPLICANT SIGNED MLA");
            applicationMasterRepository.save(master);
        }

        // Notify assigned ME to proceed with work order
        List<String> statuses = List.of("MLA SUBMITTED", "SUBMITTED");
        List<TaskManagement> tasks = taskManagementRepository
                .findByApplicationNumberAndTaskStatusInAndAssignedToRole(
                        app.getApplicationNumber(), statuses, "MINE ENGINEER");
        Long meId = (tasks != null && !tasks.isEmpty()) ? tasks.getFirst().getAssignedToUserId() : null;

        if (master != null && meId != null) {
            createTask(master, app, "MINE ENGINEER", userId, meId);
            notificationClient.sendUserNotification(
                    "Applicant has signed the MLA.",
                    "The applicant has signed the MLA for application " + app.getApplicationNumber() + ". Please proceed with work order issuance.",
                    meId, MENU_ID_MINE_ENGINEER, "STAFF", true, app.getApplicationNumber());
        }

        miningLeaseRenewalApplicationRepository.save(app);
        return mapper.toRenewalResponse(app);
    }

    public SuccessResponse<List<MiningLeaseResponse>> getMyApplications(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        List<String> ApplicationStatus = List.of(
                "REJECTED",
                "MINING RENEWAL APPROVED"
        );

        if (search == null || search.isBlank()) {
            page = miningLeaseRenewalApplicationRepository.findByCreatedByAndCurrentStatusNotIn(userId, ApplicationStatus, pageable);
        } else {
            page = miningLeaseRenewalApplicationRepository.findByCreatedByAndSearch(userId, search.trim(), ApplicationStatus, pageable);
        }

        return SuccessResponse.fromPage("Applications fetched successfully", page.map(mapper::toRenewalResponse));
    }

    public SuccessResponse<List<MiningLeaseResponse>> getAllApplications(Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {
            page = miningLeaseRenewalApplicationRepository.findAll(pageable);
        } else {
            page = miningLeaseRenewalApplicationRepository.findAllBySearch(search.trim(), pageable);
        }

        return SuccessResponse.fromPage("Applications fetched successfully", page.map(mapper::toRenewalResponse));
    }

    public MiningLeaseRenewalApplicationResponse getByApplicationNumber(String applicationNumber) {
        MiningLeaseRenewalApplication app = miningLeaseRenewalApplicationRepository
                .findByApplicationNumber(applicationNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Renewal application not found: " + applicationNumber));

        return mapper.toRenewalApplicationResponse(app);
    }

    private void mapRequestToApplication(RenewalMiningLeaseRequest request, MiningLeaseRenewalApplication app) {
        app.setApplicationNumber(request.getApplicationNumber());
        app.setApplicantCid(request.getApplicantCid());
        app.setApplicantContact(request.getApplicantContact());
        app.setApplicantEmail(request.getApplicantEmail());
        app.setApplicantType(request.getApplicantType());
        app.setPostalAddress(request.getPostalAddress());
        app.setTelephoneNo(request.getTelephoneNo());
        app.setLeaseEndDate(request.getLeaseEndDate());
        app.setLeasePeriodYears(request.getLeasePeriodYears());
        app.setProposedLeaseRenewalPeriod(request.getProposedLeaseRenewalPeriod());
        app.setPlaceOfMiningActivity(request.getPlaceOfMiningActivity());
        app.setDungkhag(request.getDungkhag());
        app.setDepositAssessmentReportId(request.getDepositAssessmentReportId());
        app.setGeologicalAssessmentReportId(request.getGeologicalAssessmentReportId());
        app.setGeologicalMapsCrossSectionsId(request.getGeologicalMapsCrossSectionsId());
        app.setKmzId(request.getKmzId());
        app.setValidTaxClearanceId(request.getValidTaxClearanceId());
        app.setDeclarationStatus(request.isDeclarationStatus());

        if (request.getDzongkhag() != null && !request.getDzongkhag().isEmpty()) {
            DzongkhagLookup dzongkhag = dzongkhagLookupRepository
                    .findById(request.getDzongkhag())
                    .orElseThrow(() -> new RuntimeException("Invalid Dzongkhag ID"));
            app.setDzongkhag(dzongkhag);
        }

        if (request.getGewog() != null && !request.getGewog().isEmpty()) {
            GewogLookup gewog = (GewogLookup) gewogLookupRepository
                    .findByGewogId(request.getGewog())
                    .orElseThrow(() -> new RuntimeException("Invalid Gewog ID"));
            app.setGewog(gewog);
        }

        if (request.getNearestVillage() != null && !request.getNearestVillage().isEmpty()) {
            VillageLookup village = (VillageLookup) villageLookupRepository
                    .findByVillageSerialNo(Integer.parseInt(request.getNearestVillage()))
                    .orElseThrow(() -> new RuntimeException("Invalid Village ID"));
            app.setNearestVillage(village);
        }
    }

    public SuccessResponse<List<MiningLeaseResponse>> getArchivedApplication(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {

            page = miningLeaseRenewalApplicationRepository
                    .findArchivedAssignedToUserMPCD(userId, pageable);

        } else {

            page = miningLeaseRenewalApplicationRepository
                    .findArchivedAssignedToUserAndSearchMPCD(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<MiningLeaseResponse> responsePage =
                page.map(mapper::toRenewalResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    @Transactional
    public MiningLeaseResponse deleteFileUpload(DeleteFileRequest request) {

        MiningLeaseRenewalApplication application =
                miningLeaseRenewalApplicationRepository
                        .findByApplicationNumber(request.getApplicationNumber())
                        .orElseThrow();

        String fmfsDocIds = application.getFmfsDocId();

        if (fmfsDocIds != null && !fmfsDocIds.isEmpty()) {

            List<String> ids = new ArrayList<>(Arrays.asList(fmfsDocIds.split(",")));

            // remove the requested id
            ids.remove(request.getFileType());

            // join remaining ids
            String updatedIds = ids.isEmpty() ? null : String.join(",", ids);

            application.setFmfsDocId(updatedIds);
        }

        miningLeaseRenewalApplicationRepository.save(application);

        return mapper.toRenewalResponse(application);
    }


    /**
     * Looks up the new assignee of a reassignment and fails fast, before any task
     * is changed or any email is sent, when the user is unknown or inactive.
     */
    private UserWorkloadProjection requireActiveAssignee(Long newAssigneeUserId) {
        UserWorkloadProjection userDetails = newAssigneeUserId != null
                ? miningLeaseApplicationRepository.findUserDetails(newAssigneeUserId)
                : null;
        if (userDetails == null || userDetails.getUserId() == null) {
            throw new BusinessException(ErrorCodes.RECORD_NOT_FOUND,
                    "The selected assignee was not found or is not active.");
        }
        return userDetails;
    }

    @Transactional
    public void reassignTaskGeologist(@Valid ReassignTaskRequest request, Long userId) {
        UserWorkloadProjection userDetails = requireActiveAssignee(request.getNewAssigneeUserId());
        List<String> assignedRoles = new ArrayList<>();
        assignedRoles.add("GEOLOGIST");
        List<TaskManagement> task = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleInAndServiceCode(request.getApplicationNumber(),"ASSIGNED",assignedRoles, SERVICE_CODE );

        if (task.isEmpty()) {
            throw new CustomRuntimeException("No tasks found");
        }

        for (TaskManagement taskManagement : task) {
            taskManagement.setAssignedToUserId(request.getNewAssigneeUserId());
            taskManagement.setAssignedByUserId(userId);
            taskManagement.setAssignedAt(LocalDateTime.now());
            taskManagement.setReassignmentCount(taskManagement.getReassignmentCount() + 1);
            taskManagement.setActionRemarks(request.getRemarks());
        }

        taskManagementRepository.saveAll(task);

        TaskManagement firstTask = task.getFirst();

        notificationClient.sendTaskReassignmentNotification(
                userDetails.getEmail(), userDetails.getUsername(),
                firstTask.getApplicationNumber(),
                firstTask.getAssignedToRole(),
                request.getRemarks());

        if(userDetails.getUserId()!= null) {
            String title = "An new application has been reassigned.";
            String message = "An application for mining lease renewal has been assigned for review. Application No. "+request.getApplicationNumber()+" Please login in review the application";
            String serviceId = MENU_ID_GEOLOGIST;
            notificationClient.sendUserNotification(title, message, userDetails.getUserId(), serviceId, "STAFF", true, request.getApplicationNumber());
        }else {
            throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
        }


        log.info("Geologist task {} reassigned to user {}", firstTask.getId(), request.getNewAssigneeUserId());
    }


    @Transactional
    public void reassignTaskME(@Valid ReassignTaskRequest request, Long userId) {
        UserWorkloadProjection userDetails = requireActiveAssignee(request.getNewAssigneeUserId());
        log.info("Reassigning task by mining engineer: {} by user: {}", request.getApplicationNumber(), userId);
        List<TaskManagement> tasks = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(request.getApplicationNumber(),"ASSIGNED","MINE ENGINEER", SERVICE_CODE);

        if (tasks.isEmpty()) {
            throw new CustomRuntimeException("No tasks found");
        }

        for (TaskManagement taskManagement : tasks) {
            taskManagement.setAssignedToUserId(request.getNewAssigneeUserId());
            taskManagement.setAssignedByUserId(userId);
            taskManagement.setAssignedAt(LocalDateTime.now());
            taskManagement.setReassignmentCount(taskManagement.getReassignmentCount() + 1);
            taskManagement.setActionRemarks(request.getRemarks());
        }

        taskManagementRepository.saveAll(tasks);

        TaskManagement firstTask = tasks.getFirst();

        notificationClient.sendTaskReassignmentNotification(
                userDetails.getEmail(), userDetails.getUsername(),
                firstTask.getApplicationNumber(),
                firstTask.getAssignedToRole(),
                request.getRemarks());

        if(userDetails.getUserId()!= null) {
            String title = "An new application has been reassigned.";
            String message = "An application for mining lease renewal has been assigned for review. Application No. "+request.getApplicationNumber()+" Please login in review the application";
            String serviceId = MENU_ID_MINE_ENGINEER;
            notificationClient.sendUserNotification(title, message, userDetails.getUserId(), serviceId, "STAFF", true, request.getApplicationNumber());
        }else {
            throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
        }

        log.info("Mining engineer task {} reassigned to user {}", request.getApplicationNumber(), request.getNewAssigneeUserId());

    }


    @Transactional
    public void reassignTaskMineChief(@Valid ReassignTaskRequest request, Long userId) {
        UserWorkloadProjection userDetails = requireActiveAssignee(request.getNewAssigneeUserId());
        log.info("Mine chief reassigning task: {} by user: {}", request.getApplicationNumber(), userId);

        List<TaskManagement> task = taskManagementRepository.findByApplicationNumberAndTaskStatusAndAssignedToRoleAndServiceCode(request.getApplicationNumber(),"MINING_CHIEF_REVIEW","MINING_CHIEF_REVIEW", SERVICE_CODE);

        if (task.isEmpty()) {
            throw new CustomRuntimeException("No tasks found");
        }

        for (TaskManagement taskManagement : task) {
            taskManagement.setAssignedToUserId(request.getNewAssigneeUserId());
            taskManagement.setAssignedByUserId(userId);
            taskManagement.setAssignedAt(LocalDateTime.now());
            taskManagement.setReassignmentCount(taskManagement.getReassignmentCount() + 1);
            taskManagement.setActionRemarks(request.getRemarks());

        }

        taskManagementRepository.saveAll(task);

        TaskManagement firstTask = task.getFirst();

        notificationClient.sendTaskReassignmentNotification(
                userDetails.getEmail(), userDetails.getUsername(),
                firstTask.getApplicationNumber(),
                firstTask.getAssignedToRole(),
                request.getRemarks());

        if(userDetails.getUserId()!= null) {
            String title = "An new application has been reassigned.";
            String message = "An application for mining lease renewal has been assigned for review. Application No. "+request.getApplicationNumber()+" Please login in review the application";
            String serviceId = MENU_ID_MINING_CHIEF;
            notificationClient.sendUserNotification(title, message, userDetails.getUserId(), serviceId, "STAFF", true, request.getApplicationNumber());
        }else {
            throw new CustomRuntimeException(ErrorCodes.DATA_TYPE_MISMATCH);
        }

        log.info("Task {} reassigned to user {}", firstTask.getId(), request.getNewAssigneeUserId());
    }

    public SuccessResponse<List<MiningLeaseResponse>> getMyArchivedApplication(Long userId, Pageable pageable, String search) {
        Page<MiningLeaseRenewalApplication> page;

        if (search == null || search.isBlank()) {

            page = miningLeaseRenewalApplicationRepository
                    .findArchivedAssignedToUserPromoter(userId, pageable);

        } else {

            page = miningLeaseRenewalApplicationRepository
                    .findArchivedAssignedToUserAndSearchPromoter(
                            userId,
                            search.trim(),
                            pageable
                    );
        }

        Page<MiningLeaseResponse> responsePage =
                page.map(mapper::toRenewalResponse);

        return SuccessResponse.fromPage(
                "Assigned applications fetched successfully",
                responsePage
        );
    }

    @Transactional
    public MiningLeaseResponse submitBankDetails(@Valid MiningLeaseBankDetailsRequest request) {
        MiningLeaseRenewalApplication miningLeaseRenewalApplication = null;
        if (request.getApplicationNo() != null) {

            Optional<MiningLeaseRenewalApplication> miningLeaseRenewalApplication1 = miningLeaseRenewalApplicationRepository.findByApplicationNumber(request.getApplicationNo());

            if (miningLeaseRenewalApplication1.isPresent()) {
                miningLeaseRenewalApplication = miningLeaseRenewalApplication1.get();

                ApplicationMaster applicationMaster = miningLeaseRenewalApplication.getApplicationMaster();

                miningLeaseRenewalApplication.setBankGuarantorDocId(request.getBankGuarantorDocId());
                miningLeaseRenewalApplication.setUpfrontPaymentAmount(request.getUpfrontPaymentAmount());

                PaymentMaster bgFeeRow = paymentMasterRepository
                        .resolveApplicable(SERVICE_CODE, "BG_UPFRONT_FEE", "BG SUBMITTED").orElse(null);

                boolean bgFeeEnabled = bgFeeRow != null && Boolean.TRUE.equals(bgFeeRow.getIsEnabled());

                if (bgFeeEnabled && paymentEnabled) {

                    if (request.getUpfrontPaymentAmount() == null) {
                        throw new BusinessException(ErrorCodes.MISSING_REQUIRED_FIELD, "Upfront payment amount is required");
                    }

                    miningLeaseRenewalApplication.setCurrentStatus("BG PAYMENT PENDING");
                    applicationMaster.setCurrentStatus("BG PAYMENT PENDING");
                    applicationMasterRepository.save(applicationMaster);
                    miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);

                    PaymentInitiationResponse paymentResp = mastersPaymentClient.initiate(
                            buildBgPaymentRequest(miningLeaseRenewalApplication, bgFeeRow.getServiceCode(), request.getUpfrontPaymentAmount()));

                    MiningLeaseResponse response = mapper.toRenewalResponse(miningLeaseRenewalApplication);
                    response.setRedirectUrl(paymentResp.getRedirectUrl());
                    log.info("BG upfront payment initiated for application {}", request.getApplicationNo());
                    return response;
                }

                miningLeaseRenewalApplication.setCurrentStatus("BG SUBMITTED");
                applicationMaster.setCurrentStatus("BG SUBMITTED");
                applicationMasterRepository.save(applicationMaster);
                miningLeaseRenewalApplicationRepository.save(miningLeaseRenewalApplication);

                if (miningLeaseRenewalApplication.getCreatedBy() != null) {
                    notificationClient.sendUserNotification(
                            "Bank guarantee details submitted.",
                            "Your Bank Guarantee for application " + miningLeaseRenewalApplication.getApplicationNumber() + " has been submitted.",
                            miningLeaseRenewalApplication.getCreatedBy(), MENU_ID_APPLICANT, "CITIZEN", false, miningLeaseRenewalApplication.getApplicationNumber());
                }
            }
        }
        return mapper.toRenewalResponse(miningLeaseRenewalApplication);
    }

    private PaymentInitiationRequest buildBgPaymentRequest(MiningLeaseRenewalApplication application, String serviceCode, BigDecimal upfrontAmount) {
        PaymentInitiationRequest.PaymentItemRequest item = new PaymentInitiationRequest.PaymentItemRequest();
        item.setFeeType("BG_UPFRONT_FEE");
        item.setServiceCode(serviceCode);
        item.setDescription("Mining Lease Bank Guarantee Upfront Payment");
        item.setQuantity(1);
        item.setAmount(upfrontAmount); // caller-supplied — this amount is inherently case-specific, never centrally configured

        String documentNo = resolveDocumentNo(application);

        PaymentInitiationRequest req = new PaymentInitiationRequest();
        req.setApplicationId(application.getApplicationNumber());
        req.setApplicationType("MINING_LEASE");
        req.setTaxPayerName(application.getApplicantName());
        req.setTaxPayerDocumentNo(documentNo);
        req.setTaxPayerNo(documentNo);
        req.setPlatform("MAS");
        req.setOnPaidStatus("BG SUBMITTED");
        req.setCallbackUrl(selfBaseUrl + "/api/mining-lease/bg-payment-callback");
        req.setPaymentItems(List.of(item));
        return req;
    }

    private String resolveDocumentNo(MiningLeaseRenewalApplication application) {
        String type = application.getApplicantType();
        if (type == null) return application.getApplicantCid();
        return switch (type.toUpperCase()) {
            case "REGISTERED_COMPANY" -> application.getCompanyRegistrationNo();
            case "BUSINESS_LICENSE"   -> application.getLicenseNo();
            default                   -> application.getApplicantCid();
        };
    }
}
