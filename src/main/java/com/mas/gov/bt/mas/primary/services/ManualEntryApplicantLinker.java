package com.mas.gov.bt.mas.primary.services;

import com.mas.gov.bt.mas.primary.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Links a manual entry to the promoter's applicant account once that account exists.
 *
 * A manual entry resolves the promoter's account while it saves the lease/permit, but for a
 * new promoter the account is only created after that transaction commits. Without this,
 * the lease/permit, its t_application_master row and its site_master row kept a null
 * applicant user id, so the promoter never saw the entry or the site. Only empty values
 * are filled; an id that was already resolved is never overwritten.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ManualEntryApplicantLinker {

    private final MiningLeaseApplicationRepository mlRepo;
    private final QuarryLeaseApplicationRepository qlRepo;
    private final SurfaceCollectionPermitRepository scRepo;
    private final StockLiftingRepository stockLiftingRepository;
    private final ApplicationMasterRepository applicationMasterRepository;
    private final SiteMasterRepository siteMasterRepository;

    /** activityType: MINING_LEASE | QUARRY_LEASE | SURFACE_COLLECTION | STOCK_LIFTING */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void linkApplicant(String activityType, String applicationNo, Long applicantUserId) {
        if (applicantUserId == null || applicationNo == null) {
            return;
        }
        String siteLeaseType;
        switch (activityType) {
            case "MINING_LEASE" -> {
                siteLeaseType = "MINING_LEASE";
                mlRepo.findByApplicationNumber(applicationNo)
                        .filter(a -> a.getApplicantUserId() == null)
                        .ifPresent(a -> a.setApplicantUserId(applicantUserId));
            }
            case "QUARRY_LEASE" -> {
                siteLeaseType = "QUARRY_LEASE";
                qlRepo.findByApplicationNumber(applicationNo)
                        .filter(a -> a.getApplicantUserId() == null)
                        .ifPresent(a -> a.setApplicantUserId(applicantUserId));
            }
            // SC/SL keep the promoter in created_by (the regular flows do the same)
            case "SURFACE_COLLECTION" -> {
                siteLeaseType = "SURFACE_COLLECTION";
                scRepo.linkCreatedByIfMissing(applicationNo, applicantUserId);
            }
            case "STOCK_LIFTING" -> {
                siteLeaseType = "STOCK_LIFTING";
                stockLiftingRepository.linkCreatedByIfMissing(applicationNo, applicantUserId);
            }
            default -> {
                log.warn("Unknown activity type {} for manual entry {}; applicant not linked", activityType, applicationNo);
                return;
            }
        }
        applicationMasterRepository.findByApplicationNumber(applicationNo)
                .filter(m -> m.getApplicantUserId() == null)
                .ifPresent(m -> m.setApplicantUserId(applicantUserId));
        siteMasterRepository.findByLeaseTypeAndLeaseApplicationNumber(siteLeaseType, applicationNo)
                .filter(s -> s.getApplicantUserId() == null)
                .ifPresent(s -> s.setApplicantUserId(applicantUserId));
        log.info("Linked manual entry {} ({}) to applicant account {}", applicationNo, activityType, applicantUserId);
    }
}
