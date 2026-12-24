package com.mas.gov.bt.mas.primary.services;

import com.mas.gov.bt.mas.primary.dto.UserWorkloadProjection;
import com.mas.gov.bt.mas.primary.dto.request.ManualMiningEntryRequestDTO;
import com.mas.gov.bt.mas.primary.dto.request.StockLiftingMaterialDTO;
import com.mas.gov.bt.mas.primary.dto.response.ManualMiningEntryResponseDTO;
import com.mas.gov.bt.mas.primary.entity.*;
import com.mas.gov.bt.mas.primary.exception.BusinessException;
import com.mas.gov.bt.mas.primary.integration.NotificationClient;
import com.mas.gov.bt.mas.primary.repository.*;
import com.mas.gov.bt.mas.primary.utility.ErrorCodes;
import com.mas.gov.bt.mas.primary.utility.SuccessResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@Slf4j
@RequiredArgsConstructor
public class ManualMiningEntryServiceImpl implements ManualMiningEntryService {

    private final MiningLeaseApplicationRepository mlRepo;
    private final QuarryLeaseApplicationRepository qlRepo;
    private final SurfaceCollectionPermitRepository scRepo;
    private final ManualMiningAttachmentRepository attachmentRepository;
    private final ApplicationMasterRepository applicationMasterRepository;
    private final NotificationClient notificationClient;
    private final ApplicantAccountProvisioningService applicantAccountProvisioningService;
    private final ManualEntryValidator validator;
    private final ManualMiningEntryRepository entryRepository; // user lookup only
    private final DzongkhagLookupRepository dzongkhagLookupRepository;
    private final GewogLookupRepository gewogLookupRepository;
    private final VillageLookupRepository villageLookupRepository;
    private final SiteProvisioningService siteProvisioningService;
    private final HouseholdPermitThresholdEntryRepository thresholdEntryRepository;
    private final HouseholdPermitThresholdRepository householdPermitThresholdRepository;
    private final ApplicantAccountRepository applicantAccountRepository;
    private final StockLiftingMaterialRepository stockLiftingMaterialRepository;
    private final ManualEntryApplicantLinker applicantLinker;

    @Autowired
    private StockLiftingRepository stockLiftingRepository;

    // Kill switch for the site-scoped TP menu rework — see application.yml for the
    // full rationale. false = don't stamp site_id on manual SC/SL entries, matching
    // the pre-rework behavior (visible under every site). Mining/Quarry Lease manual
    // entries are unaffected — they always stamped site_id, long before this rework.
    @org.springframework.beans.factory.annotation.Value("${masmenu.tp-site-scoping.enabled:true}")
    private boolean siteScopingEnabled;

    private static final String IS_MANUAL = "TRUE";

    // -------------------------------------------------------
    // CREATE
    // -------------------------------------------------------

    @Override
    @Transactional
    public ManualMiningEntryResponseDTO createApplication(ManualMiningEntryRequestDTO request, Long userId) {
        validator.validate(request);

        String type = request.getActivityType().toUpperCase();
        String prefix = resolvePrefix(type);
        String finalStatus = resolveFinalStatus(type);
        LocalDateTime now = LocalDateTime.now();

        ManualMiningEntryResponseDTO response = switch (type) {
            case "MINING_LEASE" -> createMlEntry(request, userId, prefix, finalStatus, now);
            case "QUARRY_LEASE" -> createQlEntry(request, userId, prefix, finalStatus, now);
            case "SURFACE_COLLECTION" -> createScEntry(request, userId, prefix, finalStatus, now);
            case "STOCK_LIFTING" -> createSLEntry(request, userId, prefix, finalStatus, now);
            default -> throw new BusinessException(ErrorCodes.INVALID_REQUEST, "Unknown activityType: " + type);
        };

        registerApplicantAccountAfterCommit(request, type, response.getApplicationNo());

        return response;
    }

    // Runs only once the submission has actually committed, in its own transaction,
    // so a failure provisioning the applicant's account/email can never roll back
    // (or be rolled back by) the manual-entry submission itself.
    // A new promoter's account only exists from this point on, so the entry (lease/permit,
    // application master, site) is linked to it here — the entry itself was saved with a
    // null applicant user id for them.
    private void registerApplicantAccountAfterCommit(ManualMiningEntryRequestDTO req, String activityType,
                                                     String applicationNo) {
        Runnable provision = () -> {
            // The entry is already saved: a failed account set-up or link must not report the
            // submission as failed (the user retries and creates duplicates).
            Long applicantUserId;
            try {
                applicantUserId = applicantAccountProvisioningService.provisionForApplicant(
                        req.getApplicantType(), req.getApplicantCid(), req.getApplicantName(),
                        req.getApplicantContact(), req.getApplicantEmail(),
                        req.getLicenseNo(), req.getBusinessLicenseNo(),
                        req.getCompanyRegistrationNo(), req.getCompanyName(), req.getCompanyType());
            } catch (Exception e) {
                log.error("Applicant account provisioning failed after manual entry {} was saved", applicationNo, e);
                return;
            }
            try {
                applicantLinker.linkApplicant(activityType, applicationNo, applicantUserId);
            } catch (Exception e) {
                log.error("Could not link manual entry {} to applicant account {}", applicationNo, applicantUserId, e);
            }
        };

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            provision.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                provision.run();
            }
        });
    }

    private ManualMiningEntryResponseDTO createMlEntry(ManualMiningEntryRequestDTO req, Long userId,
                                                        String prefix, String status, LocalDateTime now) {
        MiningLeaseApplication ml = new MiningLeaseApplication();

        GewogLookup gewog = resolveGewog(req.getGewog());
        Long regionId = resolveRegionId(gewog);
        ml.setApplicantType(req.getApplicantType());
        ml.setApplicantCid(req.getApplicantCid());
        ml.setApplicantName(req.getApplicantName());
        ml.setApplicantContact(req.getApplicantContact());
        ml.setApplicantEmail(req.getApplicantEmail());
        ml.setPostalAddress(req.getPostalAddress());
        ml.setTelephoneNo(req.getTelephoneNo());
        ml.setLicenseNo(req.getLicenseNo());
        ml.setBusinessLicenseNo(req.getBusinessLicenseNo());
        ml.setCompanyRegistrationNo(req.getCompanyRegistrationNo());
        ml.setCompanyName(req.getCompanyName());
        ml.setCompanyType(req.getCompanyType());
        ml.setApplicationType("Submitted");
        ml.setNameOfMine(req.getNameOfMine());
        ml.setEcFileId(req.getEcFileId());
        ml.setEcNumber(req.getEcNumber());
        ml.setPlaceOfMiningActivity(req.getPlaceOfActivity());
        ml.setDzongkhag(resolveDzongkhag(req.getDzongkhag()));
        ml.setGewog(gewog);
        ml.setNearestVillage(resolveVillage(req.getNearestVillage()));
        ml.setDungkhag(req.getDungkhag());
        ml.setTypeOfMines(req.getTypeOfMines());
        ml.setTypeOfMineralsProducts(req.getTypeOfMinerals());
        ml.setRequiredInvestment(req.getRequiredInvestment());
        ml.setSourceOfFinance(req.getSourceOfFinance());
        ml.setTechnicalCompetenceExperience(req.getTechnicalCompetenceExperience());
        ml.setWorkforceRequirementRecruitment(req.getWorkforceRequirementRecruitment());
        ml.setProposedLeasePeriod(req.getProposedLeasePeriod());
        ml.setSrf(req.getSrf());
        ml.setLandPrivate(req.getLandPrivate());
        ml.setTotalLand(req.getTotalLand());
        ml.setApprovedArea(req.getApprovedArea());
        ml.setApprovedErb(req.getApprovedErb());
        ml.setApprovedLeasePeriod(req.getApprovedLeasePeriod());
        ml.setApprovedMineral(req.getApprovedMineral());
        ml.setLeaseStartDate(req.getLeaseStartDate());
        ml.setLeaseEndDate(req.getLeaseEndDate());
        ml.setLeasePeriodYears(req.getLeasePeriodYears());
        ml.setUpfrontPaymentAmount(req.getUpfrontPaymentAmount());
        ml.setFmfsStatus(req.getFmfsStatus());
        ml.setFmfsId(req.getFmfsId());
        ml.setECStatus(req.getEcStatus());
        ml.setEcExpiryDate(toDate(req.getEcExpiryDate()));
        ml.setMlaStatus(req.getMlaStatus());
        ml.setGeologicalReportStatus(req.getGeologicalReportStatus());
        ml.setPfsDocId(req.getPfsDocId());
        ml.setLocationMapDocId(req.getLocationMapDocId());
        ml.setFinancialCapabilityDocId(req.getFinancialCapabilityDocId());
        ml.setExplorationReportDocId(req.getExplorationReportDocId());
        ml.setConsentLetterDocId(req.getConsentLetterDocId());
        ml.setGeologicalReportDocId(req.getGeologicalReportDocId());
        ml.setFmfsDocId(req.getFmfsDocId());
        ml.setLlcDocId(req.getLlcDocId());
        ml.setNotesheetDocId(req.getNotesheetDocId());
        ml.setMlaDocId(req.getMlaDocId());
        ml.setFileUploadIdGr(req.getFileUploadIdGr());
        ml.setFileUploadIdKmz(req.getFileUploadIdKmz());
        ml.setFileUploadIdPA(req.getFileUploadIdPA());
        ml.setFileUploadIdFC(req.getFileUploadIdFC());
        ml.setFileUploadIdPublicClearance(req.getFileUploadIdPublicClearance());
        ml.setMpcdFileUploadIdPA(req.getMpcdFileUploadIdPA());
        ml.setMpcdFileUploadIdMa(req.getMpcdFileUploadIdMa());
        ml.setSignedPFSId(req.getSignedPFSId());
        ml.setBankGuarantorDocId(req.getBankGuarantorDocId());
        ml.setWorkOrderDocId(req.getWorkOrderDocId());
        Long mlApplicantUserId = resolveApplicantUserId(req.getApplicantType(), req.getApplicantCid(),
                req.getLicenseNo(), req.getBusinessLicenseNo(), req.getCompanyRegistrationNo());
        ml.setApplicationNumber(generateMlAppNumber(prefix));
        ml.setCurrentStatus(status);
        ml.setApplicantUserId(mlApplicantUserId);
        ml.setCreatedBy(userId);
        ml.setIsManualEntry(IS_MANUAL);
        ml.setManualEntryBy(userId);
        ml.setManualEntryOn(now);
        ml.setSubmittedAt(now);
        ml.setApprovedAt(now);
        ml.setIsActive(true);
        ml.setRegionId(regionId);

        MiningLeaseApplication saved = mlRepo.save(ml);
        saveAttachments(req.getFileIds(), saved.getApplicationNumber());
        ApplicationMaster master = createApplicationMaster(saved.getApplicationNumber(), mlApplicantUserId, "MINING_LEASE", status, now);
        saved.setApplicationMaster(master);
        mlRepo.save(saved);

        SiteMaster provisionedSite = siteProvisioningService.provisionSiteForApprovedLease(saved);
        master.setSiteId(provisionedSite.getId());
        applicationMasterRepository.save(master);
        recordHouseholdThresholdEntry("MINING_LEASE", saved.getApplicationNumber(), saved.getApplicantCid());
        recordHouseholdThresholdEntity("MINING_LEASE", saved.getApplicationNumber(), saved.getApplicantCid(), saved.getExpPermitNo());

        notifyPromoter(req, saved.getApplicationNumber());

        return toResponseFromMl(saved, req.getFileIds());
    }

    private ManualMiningEntryResponseDTO createQlEntry(ManualMiningEntryRequestDTO req, Long userId,
                                                        String prefix, String status, LocalDateTime now) {
        QuarryLeaseApplication ql = new QuarryLeaseApplication();

        GewogLookup gewog = resolveGewog(req.getGewog());
        Long regionId = resolveRegionId(gewog);

        ql.setApplicantType(req.getApplicantType());
        ql.setApplicantCid(req.getApplicantCid());
        ql.setApplicantName(req.getApplicantName());
        ql.setApplicantContact(req.getApplicantContact());
        ql.setApplicantEmail(req.getApplicantEmail());
        ql.setPostalAddress(req.getPostalAddress());
        ql.setTelephoneNo(req.getTelephoneNo());
        ql.setLicenseNo(req.getLicenseNo());
        ql.setBusinessLicenseNo(req.getBusinessLicenseNo());
        ql.setCompanyRegistrationNo(req.getCompanyRegistrationNo());
        ql.setCompanyName(req.getCompanyName());
        ql.setCompanyType(req.getCompanyType());
        ql.setApplicationType("Submitted");
        ql.setNameOfQuarry(req.getNameOfQuarry());
        ql.setEcFileId(req.getEcFileId());
        ql.setEcNumber(req.getEcNumber());
        ql.setMlaSignedDocId(req.getMlaSignedDocId());
        ql.setPlaceOfMiningActivity(req.getPlaceOfActivity());
        ql.setDzongkhag(resolveDzongkhag(req.getDzongkhag()));
        ql.setGewog(gewog);
        ql.setNearestVillage(resolveVillage(req.getNearestVillage()));
        ql.setDungkhag(req.getDungkhag());
        ql.setTypeOfMines(req.getTypeOfMines());
        ql.setTypeOfMineralsProducts(req.getTypeOfMinerals());
        ql.setRequiredInvestment(req.getRequiredInvestment());
        ql.setSourceOfFinance(req.getSourceOfFinance());
        ql.setTechnicalCompetenceExperience(req.getTechnicalCompetenceExperience());
        ql.setWorkforceRequirementRecruitment(req.getWorkforceRequirementRecruitment());
        ql.setProposedLeasePeriod(req.getProposedLeasePeriod());
        ql.setSrf(req.getSrf());
        ql.setLandPrivate(req.getLandPrivate());
        ql.setTotalLand(req.getTotalLand());
        ql.setApprovedArea(req.getApprovedArea());
        ql.setApprovedErb(req.getApprovedErb());
        ql.setApprovedLeasePeriod(req.getApprovedLeasePeriod());
        ql.setApprovedMineral(req.getApprovedMineral());
        ql.setLeaseStartDate(req.getLeaseStartDate());
        ql.setLeaseEndDate(req.getLeaseEndDate());
        ql.setLeasePeriodYears(req.getLeasePeriodYears());
        ql.setUpfrontPaymentAmount(req.getUpfrontPaymentAmount());
        ql.setFmfsStatus(req.getFmfsStatus());
        ql.setFmfsId(req.getFmfsId());
        ql.setECStatus(req.getEcStatus());
        ql.setECExpiryDate(toDate(req.getEcExpiryDate()));
        ql.setMlaStatus(req.getMlaStatus());
        ql.setGeologicalReportStatus(req.getGeologicalReportStatus());
        ql.setPfsDocId(req.getPfsDocId());
        ql.setLocationMapDocId(req.getLocationMapDocId());
        ql.setFinancialCapabilityDocId(req.getFinancialCapabilityDocId());
        ql.setExplorationReportDocId(req.getExplorationReportDocId());
        ql.setConsentLetterDocId(req.getConsentLetterDocId());
        ql.setGeologicalReportDocId(req.getGeologicalReportDocId());
        ql.setFmfsDocId(req.getFmfsDocId());
        ql.setLlcDocId(req.getLlcDocId());
        ql.setNotesheetDocId(req.getNotesheetDocId());
        ql.setMlaDocId(req.getMlaDocId());
        ql.setFileUploadIdGr(req.getFileUploadIdGr());
        ql.setFileUploadIdPA(req.getFileUploadIdPA());
        ql.setFileUploadIdFC(req.getFileUploadIdFC());
        ql.setFileUploadIdPublicClearance(req.getFileUploadIdPublicClearance());
        ql.setMpcdFileUploadIdPA(req.getMpcdFileUploadIdPA());
        ql.setMpcdFileUploadIdMa(req.getMpcdFileUploadIdMa());
        ql.setBankGuarantorDocId(req.getBankGuarantorDocId());
        ql.setWorkOrderDocId(req.getWorkOrderDocId());
        Long qlApplicantUserId = resolveApplicantUserId(req.getApplicantType(), req.getApplicantCid(),
                req.getLicenseNo(), req.getBusinessLicenseNo(), req.getCompanyRegistrationNo());
        ql.setApplicationNumber(generateQlAppNumber(prefix));
        ql.setCurrentStatus(status);
        ql.setApplicantUserId(qlApplicantUserId);
        ql.setCreatedBy(userId);
        ql.setIsManualEntry(IS_MANUAL);
        ql.setManualEntryBy(userId);
        ql.setManualEntryOn(now);
        ql.setSubmittedAt(now);
        ql.setApprovedAt(now);
        ql.setIsActive(true);

        ql.setRegionId(regionId);

        QuarryLeaseApplication saved = qlRepo.save(ql);
        saveAttachments(req.getFileIds(), saved.getApplicationNumber());
        ApplicationMaster master = createApplicationMaster(saved.getApplicationNumber(), qlApplicantUserId, "QUARRY_LEASE", status, now);
        saved.setApplicationMaster(master);
        qlRepo.save(saved);

        SiteMaster provisionedSite = siteProvisioningService.provisionSiteForApprovedLease(saved);
        master.setSiteId(provisionedSite.getId());
        applicationMasterRepository.save(master);
        recordHouseholdThresholdEntry("QUARRYING", saved.getApplicationNumber(), saved.getApplicantCid());
        recordHouseholdThresholdEntity("QUARRY_LEASE", saved.getApplicationNumber(), saved.getApplicantCid(), null);

        notifyPromoter(req, saved.getApplicationNumber());

        return toResponseFromQl(saved, req.getFileIds());
    }

    private ManualMiningEntryResponseDTO createScEntry(ManualMiningEntryRequestDTO req, Long userId,
                                                        String prefix, String status, LocalDateTime now) {
        SurfaceCollectionPermitEntity sc = new SurfaceCollectionPermitEntity();

        GewogLookup gewog = resolveGewog(req.getGewog());
        Long regionId = resolveRegionId(gewog);

        sc.setApplicantCid(req.getApplicantCid());
        sc.setApplicantName(req.getApplicantName());
        sc.setNameOfSurfaceCollection(req.getNameOfSurfaceCollection());
        sc.setMobileNo(req.getApplicantContact());
        sc.setEmail(req.getApplicantEmail());
        sc.setSecurityClearanceValidity(req.getSecurityClearanceValidity());
        sc.setTaxClearanceValidity(req.getTaxClearanceValidity());
        if (req.getPermitValidityFrom() != null && req.getPermitValidityTo() != null
                && req.getPermitValidityTo().isBefore(req.getPermitValidityFrom())) {
            throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                    "Permit validity (valid to) cannot be before permit validity (valid from).");
        }
        sc.setPermitValidityFrom(toDate(req.getPermitValidityFrom()));
        sc.setPermitValidityTo(toDate(req.getPermitValidityTo()));
        sc.setIsStateOwned(req.getIsStateOwned());
        sc.setIsRpBased(req.getIsRpBased());
        sc.setDzongkhag(req.getDzongkhag());
        sc.setGewog(gewogNameOrRaw(gewog, req.getGewog()));
        sc.setPlaceVillage(req.getNearestVillage());
        sc.setTypeOfActivity(req.getTypeOfActivity());
        sc.setTypeOfMaterials(req.getTypeOfMaterials());
        sc.setCollectionSite(req.getCollectionSite());
        sc.setProposedAreaSrf(req.getProposedAreaSrf());
        sc.setProposedAreaStateLand(req.getProposedAreaStateLand());
        sc.setProposedAreaPrivate(req.getProposedAreaPrivate());
        sc.setProposedAreaRow(req.getProposedAreaRow());
        // Keep the permit number the officer entered (it must not already exist);
        // generate one like the regular permit issue if none was sent
        String scPermitNo;
        if (req.getPermitNo() != null && !req.getPermitNo().isBlank()) {
            scPermitNo = req.getPermitNo().trim();
            if (scRepo.existsByPermitNoIgnoreCase(scPermitNo)) {
                throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                        "Permit number " + scPermitNo + " already exists for another surface collection permit.");
            }
        } else {
            scPermitNo = generateScPermitNumber();
        }
        sc.setPermitNo(scPermitNo);
        sc.setPermitFileId(req.getPermitFileId());
        sc.setEcNo(req.getEcNo());
        sc.setEcValidUpto(req.getEcValidUpto());
        sc.setAttachmentMapFileId(req.getAttachmentMapFileId());
        sc.setRecommendationLetterFileId(req.getRecommendationLetterFileId());
        sc.setConsentLetterFileId(req.getScConsentLetterFileId());
        sc.setFcFileId(req.getFcFileId());
        sc.setIeeFileId(req.getIeeFileId());
        sc.setEmpFileId(req.getEmpFileId());
        sc.setAdmApprovalFileId(req.getAdmApprovalFileId());
        sc.setUndertakingFileId(req.getUndertakingFileId());
        sc.setBgFileId(req.getBgFileId());
        sc.setMpcdReportFileId(req.getMpcdReportFileId());
        sc.setIomFileId(req.getIomFileId());
        sc.setRcReportFileId(req.getRcReportFileId());
        sc.setMiReportFileId(req.getMiReportFileId());
        sc.setEcFileId(req.getScEcFileId());
        Long scApplicantUserId = resolveApplicantUserId(req.getApplicantType(), req.getApplicantCid(),
                req.getLicenseNo(), req.getBusinessLicenseNo(), req.getCompanyRegistrationNo());
        sc.setApplicationNo(generateScAppNumber(prefix));
        sc.setStatus(status);
        sc.setCreatedBy(scApplicantUserId);
        sc.setIsManualEntry(IS_MANUAL);
        sc.setManualEntryBy(userId);
        sc.setManualEntryOn(now);
        sc.setIsActive(true);

        sc.setRegionId(regionId);

        SurfaceCollectionPermitEntity saved = scRepo.save(sc);
        saveAttachments(req.getFileIds(), saved.getApplicationNo());
        ApplicationMaster master = createApplicationMaster(saved.getApplicationNo(), scApplicantUserId, "SURFACE_COLLECTION_PERMIT", status, now);

        SiteMaster provisionedSite = siteProvisioningService.provisionSiteForSurfaceCollection(saved);
        if (siteScopingEnabled) {
            master.setSiteId(provisionedSite.getId());
            applicationMasterRepository.save(master);
        }
        recordHouseholdThresholdEntry("SURFACE_COLLECTION_PERMIT", saved.getApplicationNo(), saved.getApplicantCid());
        recordHouseholdThresholdEntity("SURFACE_COLLECTION_PERMIT", saved.getApplicationNo(), saved.getApplicantCid(), saved.getPermitNo());

        notifyPromoter(req, saved.getApplicationNo());

        return toResponseFromSc(saved, req.getFileIds());
    }


    private ManualMiningEntryResponseDTO createSLEntry(ManualMiningEntryRequestDTO req, Long userId,
                                                       String prefix, String status, LocalDateTime now) {
        StockLiftingApplication sl = new StockLiftingApplication();
        GewogLookup gewog = resolveGewog(req.getGewog());

        sl.setApplicantCid(req.getApplicantCid());
        sl.setApplicantName(req.getApplicantName());
        sl.setNameOfStockLifting(req.getNameOfStockLifting());
        sl.setApplicantType(req.getApplicantType());
        sl.setApplicantEmail(req.getApplicantEmail());
        sl.setApplicantCid(req.getApplicantCid());
        sl.setApplicantContact(req.getApplicantContact());
        sl.setPostalAddress(req.getPostalAddress());
        sl.setTelephoneNo(req.getTelephoneNo());
        sl.setLicenseNo(req.getLicenseNo());
        sl.setBusinessLicenseNo(req.getBusinessLicenseNo());
        sl.setCompanyRegistrationNo(req.getCompanyRegistrationNo());
        sl.setCompanyName(req.getCompanyName());
        sl.setCompanyType(req.getCompanyType());

        // New Columns added
        sl.setValidityDate(req.getValidityDate());
        List<StockLiftingMaterial> materials = buildStockLiftingMaterials(req.getMaterials());
        if (!materials.isEmpty()) {
            // Same as the permit's approval: total = sum of the approved material quantities
            sl.setQuantity(materials.stream().map(StockLiftingMaterial::getQuantity)
                    .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add));
            sl.setTypeOfMaterials(materials.stream().map(StockLiftingMaterial::getTypeOfMaterial)
                    .collect(Collectors.joining(", ")));
        } else {
            sl.setQuantity(parseQuantity(req.getQuantity()));
            sl.setTypeOfMaterials(req.getTypeOfMaterials());
        }

        // Keep the permit number the officer entered (it must not already exist);
        // generate one like the regular permit approval if none was sent
        String slPermitNo;
        if (req.getPermitNo() != null && !req.getPermitNo().isBlank()) {
            slPermitNo = req.getPermitNo().trim();
            if (stockLiftingRepository.existsByStockLiftingPermitNoIgnoreCase(slPermitNo)) {
                throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                        "Permit number " + slPermitNo + " already exists for another stock lifting permit.");
            }
        } else {
            slPermitNo = generatePermitNumber();
        }
        sl.setStockLiftingPermitNo(slPermitNo);
        sl.setApplicationFileId(req.getApplicationFileId());
        sl.setPermitFileId(req.getPermitFileId());
        sl.setIomFileId(req.getIomFileId());
        sl.setRcReportFileId(req.getRcReportFileId());
        sl.setApplicationNo(generateSLApplicationNumber());
        sl.setStatus(status);

        sl.setDzongkhag(req.getDzongkhag());
        sl.setDzongkhagId(gewog != null && gewog.getDzongkhagSerialNo() != null
                ? String.valueOf(gewog.getDzongkhagSerialNo()) : req.getDzongkhag());
        sl.setGewog(gewogNameOrRaw(gewog, req.getGewog()));
        sl.setPlaceVillage(req.getNearestVillage());
        sl.setIsRpBased(req.getReservedPriceBased() != null ? req.getReservedPriceBased() : req.getIsRpBased());

        sl.setManualEntryOn(now);
        sl.setManualEntryBy(userId);
        sl.setIsManualEntry(IS_MANUAL);

        Long slApplicantUserId = resolveApplicantUserId(req.getApplicantType(), req.getApplicantCid(),
                req.getLicenseNo(), req.getBusinessLicenseNo(), req.getCompanyRegistrationNo());
        sl.setCreatedBy(slApplicantUserId);

        sl.setIsActive(true);

        StockLiftingApplication saved = stockLiftingRepository.save(sl);
        materials.forEach(m -> m.setStockLifting(saved));
        List<StockLiftingMaterial> savedMaterials = stockLiftingMaterialRepository.saveAll(materials);
        saveAttachments(req.getFileIds(), saved.getApplicationNo());
        ApplicationMaster master = createApplicationMaster(saved.getApplicationNo(), slApplicantUserId, "STOCK_LIFTING", status, now);

        SiteMaster provisionedSite = siteProvisioningService.provisionSiteForStockLifting(saved);
        if (siteScopingEnabled) {
            master.setSiteId(provisionedSite.getId());
            applicationMasterRepository.save(master);
        }
        recordHouseholdThresholdEntity("STOCK_LIFTING", saved.getApplicationNo(), saved.getApplicantCid(), saved.getStockLiftingPermitNo());

        notifyPromoter(req, saved.getApplicationNo());

        return toResponseFromSL(saved, req.getFileIds(), savedMaterials);
    }

    // -------------------------------------------------------
    // GET LIST
    // -------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public SuccessResponse<List<ManualMiningEntryResponseDTO>> getApplications(Long userId, Pageable pageable, String search) {
        List<MiningLeaseApplication> mlList = mlRepo.findByIsManualEntryAndManualEntryBy(IS_MANUAL, userId);
        List<QuarryLeaseApplication> qlList = qlRepo.findByIsManualEntryAndManualEntryBy(IS_MANUAL, userId);
        List<SurfaceCollectionPermitEntity> scList = scRepo.findByIsManualEntryAndManualEntryBy(IS_MANUAL, userId);
        List<StockLiftingApplication> slList = stockLiftingRepository.findByIsManualEntryAndManualEntryBy(IS_MANUAL, userId);
        return buildPagedResponse(combine(mlList, qlList, scList, slList, search), pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public SuccessResponse<List<ManualMiningEntryResponseDTO>> getAllApplications(Pageable pageable, String search) {
        List<MiningLeaseApplication> mlList = mlRepo.findByIsManualEntry(IS_MANUAL);
        List<QuarryLeaseApplication> qlList = qlRepo.findByIsManualEntry(IS_MANUAL);
        List<SurfaceCollectionPermitEntity> scList = scRepo.findByIsManualEntry(IS_MANUAL);
        List<StockLiftingApplication> slList = stockLiftingRepository.findByIsManualEntry(IS_MANUAL);
        return buildPagedResponse(combine(mlList, qlList, scList,slList, search), pageable);
    }

    // -------------------------------------------------------
    // GET SINGLE
    // -------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public ManualMiningEntryResponseDTO getApplicationByNo(String applicationNo) {
        List<String> fileIds = attachmentRepository.findByApplicationNo(applicationNo)
                .stream().map(ManualMiningAttachmentEntity::getFileId).toList();

        if (applicationNo.startsWith("MAN-QL-")) {
            QuarryLeaseApplication ql = qlRepo.findByApplicationNumber(applicationNo)
                    .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));
            return toResponseFromQl(ql, fileIds);
        }
        if (applicationNo.startsWith("MAN-SC-")) {
            SurfaceCollectionPermitEntity sc = scRepo.findByApplicationNo(applicationNo)
                    .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));
            ManualMiningEntryResponseDTO dto = toResponseFromSc(sc, fileIds);
            dto.setGewogName(gewogNameOf(sc.getGewog()));
            return dto;
        }
        if (applicationNo.startsWith("APPSL-") || applicationNo.startsWith("MAN-SL-")) {
            StockLiftingApplication sl = stockLiftingRepository.findByApplicationNo(applicationNo)
                    .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));
            ManualMiningEntryResponseDTO dto = toResponseFromSL(sl, fileIds,
                    stockLiftingMaterialRepository.findByStockLifting_IdOrderByIdAsc(sl.getId()));
            dto.setGewogName(gewogNameOf(sl.getGewog()));
            return dto;
        }
        MiningLeaseApplication ml = mlRepo.findByApplicationNumber(applicationNo)
                .orElseThrow(() -> new BusinessException(ErrorCodes.RECORD_NOT_FOUND));
        return toResponseFromMl(ml, fileIds);
    }

    // -------------------------------------------------------
    // RESPONSE BUILDERS
    // -------------------------------------------------------

    private ManualMiningEntryResponseDTO toResponseFromMl(MiningLeaseApplication ml, List<String> fileIds) {
        return ManualMiningEntryResponseDTO.builder()
                .id(ml.getId())
                .applicationNo(ml.getApplicationNumber())
                .activityType("MINING_LEASE")
                .status(ml.getCurrentStatus())
                .isManualEntry(true)
                .applicantType(ml.getApplicantType())
                .applicantCid(ml.getApplicantCid())
                .applicantName(ml.getApplicantName())
                .applicantContact(ml.getApplicantContact())
                .applicantEmail(ml.getApplicantEmail())
                .postalAddress(ml.getPostalAddress())
                .telephoneNo(ml.getTelephoneNo())
                .licenseNo(ml.getLicenseNo())
                .businessLicenseNo(ml.getBusinessLicenseNo())
                .companyRegistrationNo(ml.getCompanyRegistrationNo())
                .companyName(ml.getCompanyName())
                .companyType(ml.getCompanyType())
                .nameOfMine(ml.getNameOfMine())
                .ecFileId(ml.getEcFileId())
                .ecNumber(ml.getEcNumber())
                .placeOfActivity(ml.getPlaceOfMiningActivity())
                .dungkhag(ml.getDungkhag())
                .typeOfMines(ml.getTypeOfMines())
                .typeOfMinerals(ml.getTypeOfMineralsProducts())
                .requiredInvestment(ml.getRequiredInvestment())
                .sourceOfFinance(ml.getSourceOfFinance())
                .technicalCompetenceExperience(ml.getTechnicalCompetenceExperience())
                .workforceRequirementRecruitment(ml.getWorkforceRequirementRecruitment())
                .proposedLeasePeriod(ml.getProposedLeasePeriod())
                .srf(ml.getSrf())
                .landPrivate(ml.getLandPrivate())
                .totalLand(ml.getTotalLand())
                .approvedArea(ml.getApprovedArea())
                .approvedErb(ml.getApprovedErb())
                .approvedLeasePeriod(ml.getApprovedLeasePeriod())
                .approvedMineral(ml.getApprovedMineral())
                .leaseStartDate(ml.getLeaseStartDate())
                .leaseEndDate(ml.getLeaseEndDate())
                .leasePeriodYears(ml.getLeasePeriodYears())
                .upfrontPaymentAmount(ml.getUpfrontPaymentAmount())
                .fmfsStatus(ml.getFmfsStatus())
                .fmfsId(ml.getFmfsId())
                .ecStatus(ml.getECStatus())
                .ecExpiryDate(toLocalDate(ml.getEcExpiryDate()))
                .mlaStatus(ml.getMlaStatus())
                .geologicalReportStatus(ml.getGeologicalReportStatus())
                .pfsDocId(ml.getPfsDocId())
                .locationMapDocId(ml.getLocationMapDocId())
                .financialCapabilityDocId(ml.getFinancialCapabilityDocId())
                .explorationReportDocId(ml.getExplorationReportDocId())
                .consentLetterDocId(ml.getConsentLetterDocId())
                .geologicalReportDocId(ml.getGeologicalReportDocId())
                .fmfsDocId(ml.getFmfsDocId())
                .llcDocId(ml.getLlcDocId())
                .notesheetDocId(ml.getNotesheetDocId())
                .mlaDocId(ml.getMlaDocId())
                .fileUploadIdGr(ml.getFileUploadIdGr())
                .fileUploadIdKmz(ml.getFileUploadIdKmz())
                .fileUploadIdPA(ml.getFileUploadIdPA())
                .fileUploadIdFC(ml.getFileUploadIdFC())
                .fileUploadIdPublicClearance(ml.getFileUploadIdPublicClearance())
                .mpcdFileUploadIdPA(ml.getMpcdFileUploadIdPA())
                .mpcdFileUploadIdMa(ml.getMpcdFileUploadIdMa())
                .signedPFSId(ml.getSignedPFSId())
                .bankGuarantorDocId(ml.getBankGuarantorDocId())
                .workOrderDocId(ml.getWorkOrderDocId())
                .fileIds(fileIds != null ? fileIds : Collections.emptyList())
                .createdBy(ml.getManualEntryBy())
                .createdOn(ml.getManualEntryOn())
                .regionId(ml.getRegionId())
                .build();
    }

    private ManualMiningEntryResponseDTO toResponseFromQl(QuarryLeaseApplication ql, List<String> fileIds) {
        return ManualMiningEntryResponseDTO.builder()
                .id(ql.getId())
                .applicationNo(ql.getApplicationNumber())
                .activityType("QUARRY_LEASE")
                .status(ql.getCurrentStatus())
                .isManualEntry(true)
                .applicantType(ql.getApplicantType())
                .applicantCid(ql.getApplicantCid())
                .applicantName(ql.getApplicantName())
                .applicantContact(ql.getApplicantContact())
                .applicantEmail(ql.getApplicantEmail())
                .postalAddress(ql.getPostalAddress())
                .telephoneNo(ql.getTelephoneNo())
                .licenseNo(ql.getLicenseNo())
                .businessLicenseNo(ql.getBusinessLicenseNo())
                .companyRegistrationNo(ql.getCompanyRegistrationNo())
                .companyName(ql.getCompanyName())
                .companyType(ql.getCompanyType())
                .nameOfQuarry(ql.getNameOfQuarry())
                .ecFileId(ql.getEcFileId())
                .ecNumber(ql.getEcNumber())
                .mlaSignedDocId(ql.getMlaSignedDocId())
                .placeOfActivity(ql.getPlaceOfMiningActivity())
                .dungkhag(ql.getDungkhag())
                .typeOfMines(ql.getTypeOfMines())
                .typeOfMinerals(ql.getTypeOfMineralsProducts())
                .requiredInvestment(ql.getRequiredInvestment())
                .sourceOfFinance(ql.getSourceOfFinance())
                .technicalCompetenceExperience(ql.getTechnicalCompetenceExperience())
                .workforceRequirementRecruitment(ql.getWorkforceRequirementRecruitment())
                .proposedLeasePeriod(ql.getProposedLeasePeriod())
                .srf(ql.getSrf())
                .landPrivate(ql.getLandPrivate())
                .totalLand(ql.getTotalLand())
                .approvedArea(ql.getApprovedArea())
                .approvedErb(ql.getApprovedErb())
                .approvedLeasePeriod(ql.getApprovedLeasePeriod())
                .approvedMineral(ql.getApprovedMineral())
                .leaseStartDate(ql.getLeaseStartDate())
                .leaseEndDate(ql.getLeaseEndDate())
                .leasePeriodYears(ql.getLeasePeriodYears())
                .upfrontPaymentAmount(ql.getUpfrontPaymentAmount())
                .fmfsStatus(ql.getFmfsStatus())
                .fmfsId(ql.getFmfsId())
                .ecStatus(ql.getECStatus())
                .ecExpiryDate(toLocalDate(ql.getECExpiryDate()))
                .mlaStatus(ql.getMlaStatus())
                .geologicalReportStatus(ql.getGeologicalReportStatus())
                .pfsDocId(ql.getPfsDocId())
                .locationMapDocId(ql.getLocationMapDocId())
                .financialCapabilityDocId(ql.getFinancialCapabilityDocId())
                .explorationReportDocId(ql.getExplorationReportDocId())
                .consentLetterDocId(ql.getConsentLetterDocId())
                .geologicalReportDocId(ql.getGeologicalReportDocId())
                .fmfsDocId(ql.getFmfsDocId())
                .llcDocId(ql.getLlcDocId())
                .notesheetDocId(ql.getNotesheetDocId())
                .mlaDocId(ql.getMlaDocId())
                .fileUploadIdGr(ql.getFileUploadIdGr())
                .fileUploadIdPA(ql.getFileUploadIdPA())
                .fileUploadIdFC(ql.getFileUploadIdFC())
                .fileUploadIdPublicClearance(ql.getFileUploadIdPublicClearance())
                .mpcdFileUploadIdPA(ql.getMpcdFileUploadIdPA())
                .mpcdFileUploadIdMa(ql.getMpcdFileUploadIdMa())
                .bankGuarantorDocId(ql.getBankGuarantorDocId())
                .workOrderDocId(ql.getWorkOrderDocId())
                .fileIds(fileIds != null ? fileIds : Collections.emptyList())
                .createdBy(ql.getManualEntryBy())
                .createdOn(ql.getManualEntryOn())
                .regionId(ql.getRegionId())
                .build();
    }

    private ManualMiningEntryResponseDTO toResponseFromSc(SurfaceCollectionPermitEntity sc, List<String> fileIds) {
        String activityType = (sc.getTypeOfActivity() != null
                && sc.getTypeOfActivity().toLowerCase().contains("stock"))
                ? "STOCK_LIFTING" : "SURFACE_COLLECTION";

        return ManualMiningEntryResponseDTO.builder()
                .id(sc.getId())
                .applicationNo(sc.getApplicationNo())
                .activityType(activityType)
                .status(sc.getStatus())
                .isManualEntry(true)
                .applicantCid(sc.getApplicantCid())
                .applicantName(sc.getApplicantName())
                .nameOfSurfaceCollection(sc.getNameOfSurfaceCollection())
                .applicantContact(sc.getMobileNo())
                .applicantEmail(sc.getEmail())
                .securityClearanceValidity(sc.getSecurityClearanceValidity())
                .taxClearanceValidity(sc.getTaxClearanceValidity())
                .permitValidityFrom(toLocalDate(sc.getPermitValidityFrom()))
                .permitValidityTo(toLocalDate(sc.getPermitValidityTo()))
                .isStateOwned(sc.getIsStateOwned())
                .isRpBased(sc.getIsRpBased())
                .dzongkhag(sc.getDzongkhag())
                .gewog(sc.getGewog())
                .nearestVillage(sc.getPlaceVillage())
                .typeOfActivity(sc.getTypeOfActivity())
                .typeOfMaterials(sc.getTypeOfMaterials())
                .collectionSite(sc.getCollectionSite())
                .proposedAreaSrf(sc.getProposedAreaSrf())
                .proposedAreaStateLand(sc.getProposedAreaStateLand())
                .proposedAreaPrivate(sc.getProposedAreaPrivate())
                .proposedAreaRow(sc.getProposedAreaRow())
                .permitNo(sc.getPermitNo())
                .permitFileId(sc.getPermitFileId())
                .ecNo(sc.getEcNo())
                .ecValidUpto(sc.getEcValidUpto())
                .attachmentMapFileId(sc.getAttachmentMapFileId())
                .recommendationLetterFileId(sc.getRecommendationLetterFileId())
                .scConsentLetterFileId(sc.getConsentLetterFileId())
                .fcFileId(sc.getFcFileId())
                .ieeFileId(sc.getIeeFileId())
                .empFileId(sc.getEmpFileId())
                .admApprovalFileId(sc.getAdmApprovalFileId())
                .undertakingFileId(sc.getUndertakingFileId())
                .bgFileId(sc.getBgFileId())
                .mpcdReportFileId(sc.getMpcdReportFileId())
                .iomFileId(sc.getIomFileId())
                .rcReportFileId(sc.getRcReportFileId())
                .miReportFileId(sc.getMiReportFileId())
                .scEcFileId(sc.getEcFileId())
                .fileIds(fileIds != null ? fileIds : Collections.emptyList())
                .createdBy(sc.getManualEntryBy())
                .createdOn(sc.getManualEntryOn())
                .regionId(sc.getRegionId())
                .build();
    }

    /** materials == null leaves them out (list view); pass the permit's rows to include them. */
    private ManualMiningEntryResponseDTO toResponseFromSL(StockLiftingApplication ql, List<String> fileIds,
                                                          List<StockLiftingMaterial> materials) {
        return ManualMiningEntryResponseDTO.builder()
                .id(ql.getId())
                .applicationNo(ql.getApplicationNo())
                .activityType("STOCK_LIFTING")
                .status(ql.getStatus())
                .isManualEntry(true)
                .applicantType(ql.getApplicantType())
                .applicantCid(ql.getApplicantCid())
                .applicantName(ql.getApplicantName())
                .nameOfStockLifting(ql.getNameOfStockLifting())
                .applicantContact(ql.getApplicantContact())
                .applicantEmail(ql.getApplicantEmail())
                .postalAddress(ql.getPostalAddress())
                .telephoneNo(ql.getTelephoneNo())
                .licenseNo(ql.getLicenseNo())
                .businessLicenseNo(ql.getBusinessLicenseNo())
                .companyRegistrationNo(ql.getCompanyRegistrationNo())
                .companyName(ql.getCompanyName())
                .companyType(ql.getCompanyType())
                .dzongkhag(ql.getDzongkhag())
                .gewog(ql.getGewog())
                .nearestVillage(ql.getPlaceVillage())
                .permitNo(ql.getStockLiftingPermitNo())
                .isRpBased(ql.getIsRpBased())
                .reservedPriceBased(ql.getIsRpBased())
                .typeOfMaterials(ql.getTypeOfMaterials())
                .quantity(ql.getQuantity())
                .validityDate(ql.getValidityDate())
                .materials(materials == null ? null : materials.stream().map(this::toMaterialDto).toList())
                .fileIds(fileIds != null ? fileIds : Collections.emptyList())
                .createdBy(ql.getManualEntryBy())
                .createdOn(ql.getManualEntryOn())
                .applicationFileId(ql.getApplicationFileId())
                .rcReportFileId(ql.getRcReportFileId())
                .iomFileId(ql.getIomFileId())
                .permitFileId(ql.getPermitFileId())
                .build();
    }


    // -------------------------------------------------------
    // Helpers
    // -------------------------------------------------------

    private List<ManualMiningEntryResponseDTO> combine(
            List<MiningLeaseApplication> mlList,
            List<QuarryLeaseApplication> qlList,
            List<SurfaceCollectionPermitEntity> scList,
            List<StockLiftingApplication> slList,
            String search) {

        List<ManualMiningEntryResponseDTO> combined = Stream.of(
                        mlList.stream().map(ml -> toResponseFromMl(ml, null)),
                        qlList.stream().map(ql -> toResponseFromQl(ql, null)),
                        slList.stream().map(sl -> toResponseFromSL(sl, null, null)),
                        scList.stream().map(sc -> toResponseFromSc(sc, null))
                )
                .flatMap(Function.identity())
                .sorted(Comparator.comparing(
                        ManualMiningEntryResponseDTO::getCreatedOn,
                        Comparator.nullsLast(Comparator.reverseOrder())
                ))
                .collect(Collectors.toList());

        if (search != null && !search.isBlank()) {
            String s = search.toLowerCase();
            combined = combined.stream()
                    .filter(dto -> matches(dto, s))
                    .collect(Collectors.toList());
        }

        List<String> appNos = combined.stream()
                .map(ManualMiningEntryResponseDTO::getApplicationNo)
                .filter(Objects::nonNull)
                .toList();
        Map<String, List<String>> fileMap = buildFileMapByAppNo(appNos);
        combined.forEach(dto -> dto.setFileIds(
                fileMap.getOrDefault(dto.getApplicationNo(), Collections.emptyList())));

        return combined;
    }

    private boolean matches(ManualMiningEntryResponseDTO dto, String search) {
        return (dto.getApplicantName() != null && dto.getApplicantName().toLowerCase().contains(search))
                || (dto.getApplicationNo() != null && dto.getApplicationNo().toLowerCase().contains(search))
                || (dto.getApplicantCid() != null && dto.getApplicantCid().toLowerCase().contains(search));
    }

    private SuccessResponse<List<ManualMiningEntryResponseDTO>> buildPagedResponse(
            List<ManualMiningEntryResponseDTO> all, Pageable pageable) {
        int total = all.size();
        int start = (int) pageable.getOffset();
        int end = Math.min(start + pageable.getPageSize(), total);
        List<ManualMiningEntryResponseDTO> content = start >= total
                ? Collections.emptyList() : all.subList(start, end);
        Page<ManualMiningEntryResponseDTO> page = new PageImpl<>(content, pageable, total);
        return SuccessResponse.fromPage("Applications fetched successfully", page);
    }

    private void saveAttachments(List<String> fileIds, String applicationNo) {
        if (fileIds == null || fileIds.isEmpty()) return;
        List<ManualMiningAttachmentEntity> attachments = fileIds.stream()
                .map(fileId -> ManualMiningAttachmentEntity.builder()
                        .fileId(fileId)
                        .applicationNo(applicationNo)
                        .build())
                .toList();
        attachmentRepository.saveAll(attachments);
    }

    /**
     * applicantUserId must be the resolved citizen/promoter account (same value passed to
     * the lease/permit entity's own applicantUserId/createdBy) — NOT the focal officer's
     * userId performing the manual entry. citizen tracking (findByApplicantId) filters on
     * this column, so a wrong value here makes the application invisible to the citizen's
     * own "my applications" list and, downstream, to the sidebar's per-service approved-
     * application gating (see CitizenStatusService.computeApprovedServiceCodes on the
     * frontend), even though the lease/permit/site records themselves are correct.
     * serviceCode must match the real service's own code (MINING_LEASE / QUARRY_LEASE /
     * SURFACE_COLLECTION_PERMIT / STOCK_LIFTING) for the same reason — the frontend's
     * APPROVED_STATUS_BY_SERVICE map keys off it.
     * Manual entries have no review step and land directly on a terminal status, so this
     * also marks them completed immediately (real flows only do this at final approval).
     */
    private ApplicationMaster createApplicationMaster(String appNo, Long applicantUserId, String serviceCode,
                                                       String status, LocalDateTime now) {
        ApplicationMaster master = new ApplicationMaster();
        master.setApplicationNumber(appNo);
        master.setServiceCode(serviceCode);
        master.setApplicantUserId(applicantUserId);
        master.setCurrentStatus(status);
        master.setSubmittedAt(now);
        master.setApprovedAt(now);
        master.setCompletedAt(now);
        return applicationMasterRepository.save(master);
    }

    /**
     * Emails the promoter that the manual entry was recorded. The promoter is a citizen,
     * so the address comes from the entry itself (applicantEmail) or, failing that, the
     * promoter's citizen account — not from the staff users table, which never has them.
     */
    private void notifyPromoter(ManualMiningEntryRequestDTO req, String applicationNo) {
        String email = req.getApplicantEmail();
        String name = req.getApplicantName();
        if ((email == null || email.isBlank()) && req.getPromoterId() != null) {
            ApplicantAccount account = applicantAccountRepository.findById(req.getPromoterId()).orElse(null);
            if (account != null) {
                email = account.getEmail();
            }
        }
        if (email == null || email.isBlank()) {
            log.warn("No promoter email for manual entry {}; approval email not sent", applicationNo);
            return;
        }
        notificationClient.sendApprovalManualEntryNotification(email, name, applicationNo,
                serviceDisplayName(req.getActivityType()), siteNameOf(req), validityOf(req));
    }

    private static String serviceDisplayName(String activityType) {
        return switch (activityType == null ? "" : activityType.toUpperCase()) {
            case "MINING_LEASE" -> "Mining Lease";
            case "QUARRY_LEASE" -> "Quarry Lease";
            case "SURFACE_COLLECTION" -> "Surface Collection Permit";
            case "STOCK_LIFTING" -> "Stock Lifting Permit";
            default -> "Lease/Permit";
        };
    }

    private static String siteNameOf(ManualMiningEntryRequestDTO req) {
        return switch (req.getActivityType() == null ? "" : req.getActivityType().toUpperCase()) {
            case "MINING_LEASE" -> req.getNameOfMine();
            case "QUARRY_LEASE" -> req.getNameOfQuarry();
            case "SURFACE_COLLECTION" -> req.getNameOfSurfaceCollection();
            case "STOCK_LIFTING" -> req.getNameOfStockLifting();
            default -> null;
        };
    }

    /** "dd/MM/yyyy to dd/MM/yyyy" for leases and SC permits, "until dd/MM/yyyy" otherwise; null if unknown. */
    private static String validityOf(ManualMiningEntryRequestDTO req) {
        DateTimeFormatter f = DateTimeFormatter.ofPattern("dd/MM/yyyy");
        if (req.getLeaseStartDate() != null && req.getLeaseEndDate() != null) {
            return req.getLeaseStartDate().format(f) + " to " + req.getLeaseEndDate().format(f);
        }
        if (req.getPermitValidityFrom() != null && req.getPermitValidityTo() != null) {
            return req.getPermitValidityFrom().format(f) + " to " + req.getPermitValidityTo().format(f);
        }
        if (req.getPermitValidityTo() != null) {
            return "until " + req.getPermitValidityTo().format(f);
        }
        if (req.getValidityDate() != null) {
            return "until " + req.getValidityDate().toLocalDate().format(f);
        }
        return null;
    }

    /**
     * The real (non-manual) flows always identify applicantUserId as the citizen who
     * submitted the application. Manual entry has no submitting citizen — this looks up
     * the applicant's auto-provisioned/pre-existing citizen account (same CID/license/
     * company-reg-no resolution ApplicantAccountProvisioningService uses) so applicantUserId
     * points at the actual promoter instead of the focal officer who typed the entry in.
     * Returns null when no such account exists yet (first-ever manual entry for this
     * promoter, before provisionForApplicant has run) — matches prior behavior for that case.
     */
    private Long resolveApplicantUserIdByType(String applicantType, String applicantCid, String licenseNo,
                                         String businessLicenseNo, String companyRegistrationNo) {
        String normalizedType = applicantType == null ? "" : applicantType.trim().toLowerCase();
        // Same identifier rules as ApplicantAccountProvisioningService, so both find the same account
        String businessLicence = ApplicantAccountProvisioningService.identifierOrBlank(businessLicenseNo);
        String effectiveLicenseNo = !businessLicence.isEmpty() ? businessLicence
                : ApplicantAccountProvisioningService.identifierOrBlank(licenseNo);
        String companyRegNo = ApplicantAccountProvisioningService.identifierOrBlank(companyRegistrationNo);
        applicantCid = ApplicantAccountProvisioningService.identifierOrBlank(applicantCid);

        if ("company".equals(normalizedType) || !companyRegNo.isEmpty()) {
            return applicantAccountRepository.findByCompanyRegistrationNumber(companyRegNo).map(ApplicantAccount::getId).orElse(null);
        }
        if ("licensed".equals(normalizedType) || (effectiveLicenseNo != null && !effectiveLicenseNo.isBlank())) {
            return applicantAccountRepository.findByLicenseNo(effectiveLicenseNo).map(ApplicantAccount::getId).orElse(null);
        }
        if (applicantCid == null || applicantCid.isBlank()) return null;
        return applicantAccountRepository.findByCid(applicantCid).map(ApplicantAccount::getId).orElse(null);
    }

    private Long resolveApplicantUserId(String applicantType, String applicantCid, String licenseNo,
                                         String businessLicenseNo, String companyRegistrationNo) {
        Long id = resolveApplicantUserIdByType(applicantType, applicantCid, licenseNo, businessLicenseNo, companyRegistrationNo);
        if (id != null) return id;
        // Fall back to the login name: the number may be registered under another applicant type.
        // Placeholders such as "-" are blank here too, so they can't match a "-" login.
        String identifier = firstNonBlank(
                ApplicantAccountProvisioningService.identifierOrBlank(companyRegistrationNo),
                ApplicantAccountProvisioningService.identifierOrBlank(businessLicenseNo),
                ApplicantAccountProvisioningService.identifierOrBlank(licenseNo),
                ApplicantAccountProvisioningService.identifierOrBlank(applicantCid));
        if (identifier == null) return null;
        return applicantAccountRepository.findFirstByUsername(identifier.trim()).map(ApplicantAccount::getId).orElse(null);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return null;
    }

    /** Mirrors ML/QL's own recordApprovedForThreshold — writes the shared household_permit_threshold table. */
    private void recordHouseholdThresholdEntry(String serviceType, String applicationNo, String applicantCid) {
        if (applicantCid == null || applicantCid.isBlank()) return;
        if (thresholdEntryRepository.existsByServiceTypeAndApplicationNo(serviceType, applicationNo)) return;
        HouseholdPermitThresholdEntry entry = new HouseholdPermitThresholdEntry();
        entry.setApplicantCid(applicantCid);
        entry.setServiceType(serviceType);
        entry.setApplicationNo(applicationNo);
        entry.setStatus("ACTIVE");
        thresholdEntryRepository.save(entry);
    }

    /** Mirrors ML/QL/SC/SL's own approval-time write to the legacy t_household_permit_threshold table. */
    private void recordHouseholdThresholdEntity(String serviceType, String applicationNo, String applicantCid, String permitNo) {
        if (applicantCid == null || applicantCid.isBlank()) return;
        HouseholdPermitThresholdEntity entity = new HouseholdPermitThresholdEntity();
        entity.setServiceType(serviceType);
        entity.setApplicationNo(applicationNo);
        entity.setPermitNo(permitNo);
        entity.setApplicantCid(applicantCid);
        entity.setStatus("ACTIVE");
        householdPermitThresholdRepository.save(entity);
    }

    private Map<String, List<String>> buildFileMapByAppNo(List<String> appNos) {
        if (appNos.isEmpty()) return Collections.emptyMap();
        return attachmentRepository.findByApplicationNoIn(appNos).stream()
                .filter(a -> a.getApplicationNo() != null)
                .collect(Collectors.groupingBy(
                        ManualMiningAttachmentEntity::getApplicationNo,
                        Collectors.mapping(ManualMiningAttachmentEntity::getFileId, Collectors.toList())));
    }

    private DzongkhagLookup resolveDzongkhag(String dzongkhagId) {
        if (dzongkhagId == null || dzongkhagId.isBlank()) return null;
        return dzongkhagLookupRepository.findById(dzongkhagId)
                .orElseThrow(() -> new BusinessException(ErrorCodes.INVALID_REQUEST, "Invalid Dzongkhag ID: " + dzongkhagId));
    }

    private GewogLookup resolveGewog(String gewogId) {
        if (gewogId == null || gewogId.isBlank()) return null;
        return (GewogLookup) gewogLookupRepository.findByGewogId(gewogId)
                .orElseThrow(() -> new BusinessException(ErrorCodes.INVALID_REQUEST, "Invalid Gewog ID: " + gewogId));
    }

    /**
     * Manual entry records an already-issued permit, so each material's quantity is the
     * approved quantity (falling back to the requested one). Mirrors the permit service's
     * approval: units default to MT, balance = approved - used.
     */
    private List<StockLiftingMaterial> buildStockLiftingMaterials(List<StockLiftingMaterialDTO> dtos) {
        if (dtos == null || dtos.isEmpty()) return new ArrayList<>();
        List<StockLiftingMaterial> materials = new ArrayList<>();
        for (StockLiftingMaterialDTO dto : dtos) {
            if (dto == null || dto.getTypeOfMaterial() == null || dto.getTypeOfMaterial().isBlank()) {
                throw new BusinessException(ErrorCodes.INVALID_REQUEST, "Material type is required for every material.");
            }
            String type = dto.getTypeOfMaterial().trim();
            java.math.BigDecimal approved = dto.getQuantity() != null ? dto.getQuantity() : dto.getRequestedQuantity();
            if (approved == null || approved.signum() <= 0) {
                throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                        "Approved quantity must be greater than zero for material: " + type);
            }
            java.math.BigDecimal used = dto.getQuantityUsed() != null ? dto.getQuantityUsed() : java.math.BigDecimal.ZERO;
            if (used.signum() < 0 || used.compareTo(approved) > 0) {
                throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                        "Quantity used must be between zero and the approved quantity for material: " + type);
            }
            StockLiftingMaterial m = new StockLiftingMaterial();
            m.setTypeOfMaterial(type);
            m.setRequestedQuantity(dto.getRequestedQuantity() != null ? dto.getRequestedQuantity() : approved);
            m.setQuantity(approved);
            m.setUnits(dto.getUnits() != null && !dto.getUnits().isBlank() ? dto.getUnits().trim() : "MT");
            m.setQuantityUsed(used);
            m.setAvailableQuantityBalance(approved.subtract(used));
            materials.add(m);
        }
        return materials;
    }

    private StockLiftingMaterialDTO toMaterialDto(StockLiftingMaterial m) {
        return StockLiftingMaterialDTO.builder()
                .id(m.getId())
                .typeOfMaterial(m.getTypeOfMaterial())
                .requestedQuantity(m.getRequestedQuantity())
                .quantity(m.getQuantity())
                .units(m.getUnits())
                .quantityUsed(m.getQuantityUsed())
                .availableQuantityBalance(m.getAvailableQuantityBalance())
                .stockLiftingPermitId(m.getStockLifting() != null ? m.getStockLifting().getId() : null)
                .build();
    }

    private java.math.BigDecimal parseQuantity(String quantity) {
        if (quantity == null || quantity.isBlank()) return null;
        try {
            return new java.math.BigDecimal(quantity.trim());
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCodes.INVALID_REQUEST, "Quantity must be a number: " + quantity);
        }
    }

    /** Region comes from the gewog (t_gewog_lookup.regional_id), not the dzongkhag. */
    private Long resolveRegionId(GewogLookup gewog) {
        if (gewog == null) return null;
        if (gewog.getRegionalMaster() == null) {
            throw new BusinessException(ErrorCodes.INVALID_REQUEST,
                    "No region is mapped to Gewog ID: " + gewog.getGewogId());
        }
        return gewog.getRegionalMaster().getId();
    }

    /**
     * SC/SL manual entries store the gewog code (t_gewog_lookup.gewog_id, e.g. "0905") in their
     * gewog column; regular applications store the name. Returns the name either way, or the
     * stored value when the code isn't in the lookup.
     */
    private String gewogNameOf(String gewog) {
        if (gewog == null || gewog.isBlank()) return null;
        return gewogLookupRepository.findByGewogId(gewog.trim())
                .filter(GewogLookup.class::isInstance)
                .map(g -> ((GewogLookup) g).getGewogName())
                .orElse(gewog);
    }

    /** SC/SL store the gewog as its name, like the regular application forms; the form sends the code. */
    private static String gewogNameOrRaw(GewogLookup gewog, String raw) {
        return gewog != null && gewog.getGewogName() != null && !gewog.getGewogName().isBlank()
                ? gewog.getGewogName().trim() : raw;
    }

    private VillageLookup resolveVillage(String villageSerialNo) {
        if (villageSerialNo == null || villageSerialNo.isBlank()) return null;
        return villageLookupRepository.findByVillageSerialNo(Integer.parseInt(villageSerialNo))
                .orElseThrow(() -> new BusinessException(ErrorCodes.INVALID_REQUEST, "Invalid Village ID: " + villageSerialNo));
    }

    private Date toDate(LocalDate localDate) {
        if (localDate == null) return null;
        return Date.from(localDate.atStartOfDay(ZoneId.systemDefault()).toInstant());
    }

    private LocalDate toLocalDate(Date date) {
        if (date == null) return null;
        // java.sql.Date (what JDBC may hand back for a date column) throws on toInstant()
        if (date instanceof java.sql.Date sqlDate) return sqlDate.toLocalDate();
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    // Query t_application_master — it is the table the unique constraint actually
    // lives on, so it can never drift out of sync with itself the way the
    // per-type table can (e.g. rows removed from the type table without removing
    // the corresponding application_master row, which is what caused
    // MAN-SC-2026-000001 to be regenerated and collide with an already-issued number).
    private synchronized String generateMlAppNumber(String prefix) {
        Integer max = applicationMasterRepository.findMaxSequenceByApplicationNumberPrefix(prefix);
        return prefix + String.format("%06d", (max == null ? 0L : max) + 1L);
    }

    private synchronized String generateQlAppNumber(String prefix) {
        Integer max = applicationMasterRepository.findMaxSequenceByApplicationNumberPrefix(prefix);
        return prefix + String.format("%06d", (max == null ? 0L : max) + 1L);
    }

    private synchronized String generateScAppNumber(String prefix) {
        Integer max = applicationMasterRepository.findMaxSequenceByApplicationNumberPrefix(prefix);
        return prefix + String.format("%06d", (max == null ? 0L : max) + 1L);
    }

    private String generateSLApplicationNumber() {
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        return "APPSL-" + date + String.format("%05d", monthlySequence());
    }

    private long monthlySequence() {
        YearMonth currentMonth = YearMonth.now();
        LocalDateTime monthStart = currentMonth.atDay(1).atStartOfDay();
        LocalDateTime monthEnd = currentMonth.atEndOfMonth().atTime(23, 59, 59);
        return stockLiftingRepository.countByMonth(monthStart, monthEnd) + 1;
    }

    private String resolveFinalStatus(String activityType) {
        return switch (activityType) {
            case "MINING_LEASE" -> "MINING LEASE APPROVED";
            case "QUARRY_LEASE" -> "QUARRY LEASE APPROVED";
            case "SURFACE_COLLECTION" -> "PERMIT_ISSUED";   // same as the regular SC permit issue
            case "STOCK_LIFTING" -> "APPROVED";              // same as the regular stock lifting approval
            default -> "APPROVED";
        };
    }

    private String resolvePrefix(String activityType) {
        int year = Year.now().getValue();
        return switch (activityType) {
            case "MINING_LEASE" -> String.format("MAN-ML-%d-", year);
            case "QUARRY_LEASE" -> String.format("MAN-QL-%d-", year);
            case "SURFACE_COLLECTION" -> String.format("MAN-SC-%d-", year);
            case "STOCK_LIFTING" -> String.format("MAN-SL-%d-", year);
            default -> String.format("MAN-ENTRY-%d-", year);
        };
    }

    // STOCK LIFTING PERMIT NUMBER GENERATOR — SLP-yyyyMMddNNNNN. The monthly count can
    // repeat a number (concurrent entries, deleted rows), so step past any number already taken.
    private synchronized String generatePermitNumber() {
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        long seq = monthlySequence();
        String permitNo = "SLP-" + date + String.format("%05d", seq);
        while (stockLiftingRepository.existsByStockLiftingPermitNoIgnoreCase(permitNo)) {
            permitNo = "SLP-" + date + String.format("%05d", ++seq);
        }
        return permitNo;
    }

    // SURFACE COLLECTION PERMIT NUMBER GENERATOR — same SCP-yyyyMMddNNNNN format as
    // SurfaceCollectionReviewServiceImpl. The count can repeat a number (concurrent issue,
    // deleted rows), so step past any number already taken.
    private synchronized String generateScPermitNumber() {
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        YearMonth currentMonth = YearMonth.now();
        long seq = scRepo.countByMonth(currentMonth.atDay(1).atStartOfDay(),
                currentMonth.plusMonths(1).atDay(1).atStartOfDay()) + 1;
        String permitNo = "SCP-" + date + String.format("%05d", seq);
        while (scRepo.existsByPermitNoIgnoreCase(permitNo)) {
            permitNo = "SCP-" + date + String.format("%05d", ++seq);
        }
        return permitNo;
    }
}
