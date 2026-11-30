package com.mas.gov.bt.mas.primary.entity;


import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "t_immediate_suspension_application")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ImmediateSuspensionApplication {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "name_of_mine")
    private String nameOfMine;

    @Column(name = "application_number", nullable = false, length = 30)
    private String applicationNumber;

    @Column(name = "application_from")
    private String applicationFrom;

    // Reference to master application
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "application_master_id")
    private ApplicationMaster applicationMaster;

    @Column(name = "promoter_user_id")
    private Long promoterUserId;

    @Column(name = "applicant_cid")
    private String applicantCid;

    @Column(name = "applicant_email")
    private String applicantEmail;

    @Column(name = "applicant_name")
    private String applicantName;

    @Column(name = "dzongkhag_name")
    private String dzongkhagName;

    @Column(name = "gewog_name")
    private String gewogName;

    @Column(name = "village_name")
    private String villageName;

    @Column(name = "place_of_activity")
    private String placeOfActivity;

    @Column(name = "suspension_reason_id")
    private Long suspensionReasonId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "suspension_reason_master_id")
    private ImmediateSuspensionReasonMaster suspensionReasonMaster;

    @Column(name = "remarks_rc_mi", columnDefinition = "TEXT")
    private String remarksRcMi;

    @Column(name = "rc_mi_reviewed_at")
    private LocalDateTime rcMiReviewedAt;

    @Column(name = "promoter_reviewed_at")
    private LocalDateTime promoterReviewedAt;

    @Column(name = "promoter_file_id")
    private Long promoterFileId;

    @Column(name = "promoter_remarks", columnDefinition = "TEXT")
    private String promoterRemarks;

    @Column(name = "mi_reviewed_at")
    private LocalDateTime miReviewedAt;

    @Column(name = "mi_file_id")
    private Long miFileId;

    @Column(name = "mi_remarks", columnDefinition = "TEXT")
    private String miRemarks;

    // ========== Status & Workflow ==========
    @Column(name = "current_status", length = 30)
    private String currentStatus;

    // ========== Audit Fields ==========
    @Column(name = "created_by")
    private Long createdBy;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    // Date the suspension took effect (set on "Suspended")
    @Column(name = "approved_at")
    private LocalDateTime approvedAt;

    // Date the suspension was lifted (set on "Lifting"); NULL while still suspended
    @Column(name = "lifted_at")
    private LocalDateTime liftedAt;

    @Column(name = "rejected_at")
    private LocalDateTime rejectedAt;

    @Column(name = "updated_by")
    private Long updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(name = "region_id")
    private Long regionId;

    @Column(name = "region_name")
    private String regionName;

    @Column(name = "latest_remarks", columnDefinition = "TEXT")
    private String latestRemarks;
}
