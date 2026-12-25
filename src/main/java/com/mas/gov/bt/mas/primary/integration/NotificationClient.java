package com.mas.gov.bt.mas.primary.integration;

import com.mas.gov.bt.mas.primary.dto.request.EmailRequest;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

/**
 * Client for sending notifications (Email/SMS).
 */
@Service
@Slf4j
public class NotificationClient {

    private final JavaMailSender mailSender;

    @Value("${app.email.from-address:mas@systems.gov.bt}")
    private String fromAddress;

    @Value("${app.email.from-name:Mines Administrative System}")
    private String fromName;

    @Value("${app.email.enabled:true}")
    private boolean emailEnabled;

    @Value("${app.frontend.base-url}")
    private String frontendBaseUrl;

    @Value("${app.notification.api-url}")
    private String notificationApiUrl;

    @Value("${app.notification.email-builder-url}")
    private String notificationEmailBuilderUrl;

    // SMS config mirrors mas-backend-masters' SmsProperties/SmsService (same G2C
    // gateway) — duplicated here rather than shared cross-module, same reasoning
    // as PasswordGenerator: MiningLease is a separate deployable with no shared
    // dependency on masters.
    @Value("${app.sms.enabled:true}")
    private boolean smsEnabled;

    @Value("${app.sms.base-url}")
    private String smsBaseUrl;

    @Value("${app.sms.country-code:975}")
    private String smsCountryCode;

    private static final Logger logger = LoggerFactory.getLogger(NotificationClient.class);

    // Emails posted to the email builder (mas-backend-masters /send) get this link added
    // there. Only the emails sent directly from here (sendEmail / sendHtmlEmail) add it,
    // with the same wording, so no email carries it twice.
    static final String SYSTEM_URL = "https://dgm.systems.gov.bt/";
    private static final String SYSTEM_LINK_TEXT = "Access the DGM system here: " + SYSTEM_URL;
    private static final String SYSTEM_LINK_HTML =
            "<p style=\"font-size:14px;\">Access the DGM system here: <a href=\"" + SYSTEM_URL
            + "\" style=\"color:#0066cc;\">" + SYSTEM_URL + "</a></p>\n";

    static String addSystemLinkText(String body) {
        String text = body == null ? "" : body.stripTrailing();
        return text.isEmpty() ? SYSTEM_LINK_TEXT : text + "\n\n" + SYSTEM_LINK_TEXT;
    }

    /** Puts the link at the end of the main content box (last closing div), else at the end. */
    static String addSystemLinkHtml(String html) {
        if (html == null) return SYSTEM_LINK_HTML;
        int at = html.lastIndexOf("</div>");
        int innerAt = at > 0 ? html.lastIndexOf("</div>", at - 1) : -1;
        // the templates here are an outer wrapper div around a content div: go inside the content box
        int insertAt = innerAt >= 0 ? innerAt : at;
        return insertAt >= 0
                ? html.substring(0, insertAt) + SYSTEM_LINK_HTML + html.substring(insertAt)
                : html + SYSTEM_LINK_HTML;
    }

    private final RestTemplate restTemplate;

    public NotificationClient(JavaMailSender mailSender, RestTemplate restTemplate) {
        this.mailSender = mailSender;
        this.restTemplate = restTemplate;
    }

    /**
     * Send a simple text email.
     */
    @Async
    public void sendEmail(String to, String subject, String body) {
        if (!emailEnabled) {
            log.info("Email disabled. Would have sent to: {} with subject: {}", to, subject);
            return;
        }

        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(to);
            message.setSubject(subject);
            message.setText(addSystemLinkText(body));

            mailSender.send(message);
            log.info("Email sent successfully to: {}", to);
        } catch (Exception e) {
            log.error("Failed to send email to: {}", to, e);
        }
    }

    /**
     * Send an HTML email.
     */
    @Async
    public void sendHtmlEmail(String to, String subject, String htmlContent) {
        if (!emailEnabled) {
            log.info("Email disabled. Would have sent HTML email to: {} with subject: {}", to, subject);
            return;
        }

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

            helper.setFrom(fromAddress, fromName);
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(addSystemLinkHtml(htmlContent), true);

            mailSender.send(message);
            log.info("HTML email sent successfully to: {}", to);
        } catch (MessagingException e) {
            log.error("Failed to send HTML email to: {}", to, e);
        } catch (Exception e) {
            log.error("Unexpected error sending HTML email to: {}", to, e);
        }
    }

    /**
     * Send the auto-generated login credentials to an applicant whose citizen
     * account was just provisioned from a manual-entry submission.
     */
    @Async
    public void sendApplicantAccountCredentialsEmail(String to, String fullName, String registrationType, String tempPassword, String username) {
        if (!emailEnabled) {
            log.info("Email disabled. Would have sent applicant account credentials to: {}", to);
            return;
        }

        String typeDisplay = switch (registrationType) {
            case "REGISTERED_COMPANY" -> "Registered Company";
            case "BUSINESS_LICENSE" -> "Business License Holder";
            default -> "Individual";
        };

        String subject = "Registration Successful - Mines Administration System";
        String htmlContent = String.format("""
                <div style="font-family: Arial, sans-serif; line-height: 1.6; color: #333; max-width: 600px; margin: 0 auto;">
                    <div style="background-color: #28a745; color: white; padding: 20px; text-align: center; border-radius: 5px 5px 0 0;">
                        <h1 style="margin:0;">Welcome to MAS!</h1>
                    </div>
                    <div style="background-color: #f9f9f9; padding: 30px; border: 1px solid #ddd; border-radius: 0 0 5px 5px;">
                        <p>Dear %s,</p>
                        <p>Congratulations, you are successfully registered in the Mines Administration System.</p>
                        <p>Account type: <strong>%s</strong></p>
                        <div style="background-color: #fff; padding: 15px; border-left: 4px solid #28a745; margin: 20px 0;">
                            <h3 style="margin-top:0;">Your Login Credentials</h3>
                            <p><strong>Username:</strong><br><span style="font-family: monospace; color:#28a745;">%s</span></p>
                            <p><strong>Temporary Password:</strong><br><span style="font-family: monospace; color:#28a745;">%s</span></p>
                        </div>
                        <p>Visit <a href="%s">%s</a> to login.</p>
                        <div style="background-color: #fff3cd; border-left: 4px solid #ffc107; padding: 15px; margin: 20px 0;">
                            <strong>Important Security Notice:</strong>
                            <ul>
                                <li>This is a <strong>temporary password</strong> that you must change upon first login</li>
                                <li>Please do not share this password with anyone</li>
                            </ul>
                        </div>
                        <p>You can log in to the system to track the status of your application.</p>
                    </div>
                </div>
                """, fullName, typeDisplay, username, tempPassword,
                frontendBaseUrl + "/auth/citizenslogin", frontendBaseUrl);

        try {
            sendHtmlEmail(to, subject, htmlContent);
        }
        catch (Exception ex) {
            log.error(
                    "Failed to send applicant account credentials notification to {}",
                    to,
                    ex
            );
        }
    }

    /**
     * Send a raw SMS via the G2C gateway.
     */
    @Async
    public void sendSms(String phoneNumber, String message) {
        if (!smsEnabled) {
            log.info("SMS disabled. Would have sent to: {}", phoneNumber);
            return;
        }
        if (phoneNumber == null || phoneNumber.isBlank()) {
            log.info("Skipping SMS - no phone number supplied");
            return;
        }

        try {
            String fullNumber = formatPhoneNumber(phoneNumber);

            URI uri = UriComponentsBuilder.fromUriString(smsBaseUrl)
                    .queryParam("to", fullNumber)
                    .queryParam("msg", message)
                    .build()
                    .toUri();

            String response = restTemplate.getForObject(uri, String.class);
            log.info("SMS sent successfully to: {}. Response: {}", fullNumber, response);
        } catch (Exception e) {
            log.error("Failed to send SMS to: {}", phoneNumber, e);
        }
    }

    private String formatPhoneNumber(String phoneNumber) {
        String cleaned = phoneNumber.replaceAll("[\\s\\-()]+", "");
        if (cleaned.startsWith(smsCountryCode)) {
            return cleaned;
        }
        return smsCountryCode + cleaned;
    }

    /**
     * Send the auto-generated login credentials via SMS to an applicant whose
     * citizen account was just provisioned from a manual-entry submission.
     */
    @Async
    public void sendApplicantAccountCredentialsSms(String phoneNumber, String username, String tempPassword) {
        // Same wording as SmsService.sendCitizenRegisteredSms in mas-backend-masters
        String message = "Congratulations, you are successfully registered in the Mines Administration System.\n\n"
                + "Your login credentials:\n\n"
                + "Username:\n" + username + "\n\n"
                + "Temporary Password:\n" + tempPassword + "\n\n"
                + "Visit: " + frontendBaseUrl + "\nto login. Please change your password after you log in.";
        sendSms(phoneNumber, message);
    }

    /**
     * Send application submitted notification to applicant.
     */
    @Async
    public void sendMiningLeaseGRSubmittedNotification(String email, String applicantName,
                                                     String applicationNumber) {
        String subject = "Mining Lease Application GR Submitted - " + applicationNumber;
        String body = String.format("""
                Your application %1$s for Mining Lease has been submitted. Geological Report submitted successfully.

                Application Number: %s

                You can track your application status using this reference number.
                We will notify you of any updates on your application.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Submitted notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex);
        }
    }

    /**
     * Send application submitted notification to applicant.
     */
    @Async
    public void sendMiningLeasePFSSubmittedNotification(String email, String applicantName,
                                                       String applicationNumber) {
        String subject = "Mining Lease Application PFS Submitted - " + applicationNumber;
        String body = String.format("""
                Your application %1$s for Mining Lease has been submitted. PFS Report submitted successfully.

                Application Number: %s

                You can track your application status using this reference number.
                We will notify you of any updates on your application.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Submitted notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex);
        }
    }

    /**
     * Send application submitted notification to applicant.
     */
    @Async
    public void sendApplicationSubmittedNotification(String email, String applicantName,
                                                      String applicationNumber) {
        String subject = "Mining Lease Application Submitted - " + applicationNumber;
        String body = String.format("""
                Your application %1$s for Mining Lease has been submitted.

                Application Number: %s

                You can track your application status using this reference number.
                We will notify you of any updates on your application.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Submitted notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex);
        }
    }

    /**
     * Send application submitted notification to applicant.
     */
    @Async
    public void sendApplicationSubmittedManualEntryNotification(String email, String applicantName,
                                                     String applicationNumber) {
        String subject = "Manual Entry Application Submitted - " + applicationNumber;
        String body = String.format("""
                Your application %1$s for Manual Entry has been submitted.

                Application Number: %s

                You can track your application status using this reference number.
                We will notify you of any updates on your application.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error("Failed to send Manual Entry Application Submitted notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send status update notification to applicant.
     */
    @Async
    public void sendStatusUpdateNotification(String email, String applicantName,
                                              String applicationNumber, String newStatus, String remarks) {
        String subject = "Application Status Update - " + applicationNumber;
        String body = String.format("""
                Your application status has been updated.

                Application Number: %s
                New Status: %s
                %s

                You can log in to the system to view more details.
                """,  applicationNumber, newStatus,
                remarks != null && !remarks.isBlank() ? "Remarks: " + remarks : "");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Status Update notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    @Async
    public void sendStatusUpdatePAFCPublicClearanceNotification(String email, String applicantName,
                                             String applicationNumber, String newStatus, String remarks) {
        String subject = "Application Status Update - " + applicationNumber;
        String body = String.format("""
                Your Mining lease application status has been updated.

                Application Number: %s
                New Status: %s
                %s

                The submitted PA, FC, and public clearance have been approved. To facilitate further processing, please submit the following:
                1. Terms of Reference (ToR) for the Environmental Impact Assessment (EIA).
                2. Final Mining Feasibility Study (FMFS) Report.

                
                """,  applicationNumber, newStatus,
                remarks != null ? "Remarks: " + remarks : "");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Status Update notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }


    @Async
    public void sendPAFCPublicClearanceNotification(String email, String applicantName,
                                             String applicationNumber, String newStatus, String remarks) {
        String subject = "Application Status Update - " + applicationNumber;
        String body = String.format("""
                The submitted PA, FC, and public clearance have been approved. To facilitate further processing, please submit the following:
                
                1. Terms of Reference (ToR) for the Environmental Impact Assessment (EIA).
                2. Final Mining Feasibility Study (FMFS) Report.

                Application Number: %s
                New Status: %s
                %s

                You can log in to the system to view more details.
                """,  applicationNumber, newStatus,
                remarks != null ? "Remarks: " + remarks : "");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Mining Lease Application Status Update notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send approval notification to applicant.
     */
    @Async
    public void sendApprovalNotification(String email, String applicantName,
                                          String applicationNumber) {
        sendApprovalNotification(email, applicantName, applicationNumber, null);
    }

    /**
     * Generic, service-neutral approval email. {@code details} is an optional line
     * describing what was approved (e.g. "Your temporary closure application has
     * been approved."); omitted when null or blank.
     */
    @Async
    public void sendApprovalNotification(String email, String applicantName,
                                          String applicationNumber, String details) {
        String subject = "Application Approved - " + applicationNumber;
        String body = String.format("""
                Congratulations! Your application has been approved by the department.
                %s
                Application Number: %s

                Please log in to the system to view the details of your application.

                Thank you for using our services.
                """,
                details != null && !details.isBlank() ? details + "\n" : "",
                applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Application Approved notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendApprovalFMFSNotification(String email, String applicantName,
                                         String applicationNumber) {
        String subject = "Congratulations! Mining Lease Application FMFS Approved - " + applicationNumber;
        String body = String.format("""
                Your FMFS is approved by the department, please submit EIA/IEE as per the approved ToR for issuance of EC from DECC.
                After getting the Environmental Clearance, Please upload the EC in the system.

                Application Number: %s

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send  Mining Lease Application Approved notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendApprovalMLANotification(String email, String applicantName,
                                             String applicationNumber, String approvedERB) {
        String subject = "Congratulations! Mining Lease Agreement (MLA) signed - " + applicationNumber;
        String body = String.format("""
                Please deposit an upfront EBB amount of Nu: %s or an equivalent amount of Bank Guarantee in system and submit the original to  the DGM.

                Application Number: %s

                Please log in to the system to:
                1. View your signed MLA lease details
                2. Complete any pending payments
                3. Upload your Bank Guarantee details

                Thank you for using our services.
                """, approvedERB, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send  Mining Lease Application Approved notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }


    /**
     * Tells the promoter that an existing, already-approved lease/permit was recorded in MAS
     * by the department (manual entry). There is no further step for the promoter, so the
     * email only confirms what was recorded. serviceName e.g. "Mining Lease"; siteName and
     * validity may be null.
     */
    @Async
    public void sendApprovalManualEntryNotification(String email, String applicantName,
                                                    String applicationNumber, String serviceName,
                                                    String siteName, String validity) {
        String subject = "Your " + serviceName + " has been recorded in MAS - " + applicationNumber;
        StringBuilder details = new StringBuilder()
                .append("Service: ").append(serviceName).append("\n");
        if (siteName != null && !siteName.isBlank()) {
            details.append("Name: ").append(siteName.trim()).append("\n");
        }
        details.append("Application Number: ").append(applicationNumber).append("\n");
        if (validity != null && !validity.isBlank()) {
            details.append("Validity: ").append(validity).append("\n");
        }
        String body = """
                Your existing %s has been recorded in the Mines Administration System (MAS) \
                by the Department of Geology and Mines, with the status approved.

                %s
                You can log in to MAS to view this record. If you do not have a MAS account yet, \
                your login details are sent to you in a separate email.

                If any of these details are incorrect, please contact the Department of Geology and Mines.

                Thank you.
                """.formatted(serviceName, details);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Manual Entry Application Approved notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    /**
     * Send approval notification to applicant.
     */
    @Async
    public void sendApprovalSampleTransportNotification(String email, String applicantName,
                                         String applicationNumber) {
        String subject = "Congratulations! Sample Transport clearance Application Approved - " + applicationNumber;
        String body = String.format("""
                Your application %1$s for Sample Transport Clearance has been approved.

                Application Number: %s

                Please log in to the system to:
                1. View your approved transport clearance details
                2. Download your trasport clearance.

                Thank you for using our services.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );

        }catch (Exception ex) {
            log.error(
                    "Failed to send Sample Transport clearance Application Approved notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }


    @Async
    public void sendUpliftingSuspensionNotification(String email, String applicantName,
                                         String applicationNumber) {
        String subject = "Congratulations! Mining Lease Application uplifting suspension has be uplifted. - " + applicationNumber;
        String body = String.format("""
                We are pleased to inform you that your lease suspension application has been uplifted.

                Application Number: %s

                Please log in to the system to:
                1. View your immediate suspension application details
                
                Thank you for using our services.
                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );

        }catch (Exception ex) {
            log.error(
                    "Failed to Mining Lease Application uplifting suspension notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send rejection notification to applicant.
     */
    @Async
    public void sendRejectionNotification(String email, String applicantName,
                                           String applicationNumber, String reason) {
        String subject = "Application Update - " + applicationNumber;
        String body = String.format("""
                We regret to inform you that your application has been rejected.

                Application Number: %s
                Reason: %s

                If you have any questions, please contact our support team.
                """, applicationNumber, reason != null && !reason.isBlank() ? reason : "Not specified");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );

        }catch (Exception ex) {
            log.error(
                    "Failed to send Application Rejection notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send rejection notification to applicant.
     */
    @Async
    public void sendRejectionSampleTransportNotification(String email, String applicantName,
                                          String applicationNumber, String reason) {
        String subject = "Sample Transport clearance Application Update - " + applicationNumber;
        String body = String.format("""
                We regret to inform you that your  application transport clearance could not be approved.

                Application Number: %s
                Reason: %s

                If you have any questions, please contact our support team.
                """, applicationNumber, reason);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }

        catch (Exception ex) {
            log.error(
                    "Failed to send reject of sample transport clearance notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send rejection notification to applicant.
     */
    @Async
    public void sendRejectionManualEntryNotification(String email, String applicantName,
                                          String applicationNumber, String reason) {
        String subject = "Manual Entry Application Update - " + applicationNumber;
        String body = String.format("""
                We regret to inform you that your manual entry application could not be approved.

                Application Number: %s
                Reason: %s

                """, applicationNumber, reason);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send rejection manual entry notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }


    @Async
    public void GSDFocalAcceptedReviewedNotification(
            String email,
            String chiefName,
            String applicationNumber) {
        String subject = "Sample Transport clearance Application has been reviewed - " + applicationNumber;

        String body = String.format("""
                GSD Focal has accepted the application.
                Please log in to the system to review and take action.

                Application Number: %s

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(chiefName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send GSD focal accepted notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Service-neutral "action required" email to an officer, e.g. when a promoter has
     * submitted a rectification the officer has to review. Skipped when the email
     * address is missing.
     */
    @Async
    public void sendStaffActionRequiredNotification(String email, String officerName,
                                                    String applicationNumber, String title, String message) {
        if (email == null || email.isBlank()) {
            log.warn("Skipping staff notification '{}' for application {}: no email address", title, applicationNumber);
            return;
        }
        String subject = title + " - " + applicationNumber;
        String body = String.format("""
                %s

                Application Number: %s

                Please log in to the system to review and take action.
                """, message, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(notificationEmailBuilderUrl, request, String.class);
        } catch (Exception ex) {
            log.error("Failed to send staff notification '{}' to {} for application {}", title, email, applicationNumber, ex);
        }
    }

    /**
     * Send assignment notification to officer.
     */
    @Async
    public void sendAssignmentNotification(String email, String officerName,
                                            String applicationNumber, String stepName) {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new mining lease application has been assigned to you for review.

                Application Number: %s
                Current Step: %s

                Please log in to the system to review and take action.
                """, applicationNumber, stepName);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send quarry lease assignment notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send assignment notification to officer.
     */
    @Async
    public void sendEnvironmentalClearanceAssignmentNotification(String email, String officerName,
                                           String applicationNumber, String stepName) {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new environmental clearance application has been assigned to you for review.

                Application Number: %s
                Current Step: %s

                Please log in to the system to review and take action.
                """, applicationNumber, stepName);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send new environmental clearance application assignment notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }

    /**
     * Send assignment notification to officer.
     */
    @Async
    public void sendAssignmentManualEntryNotification(String email, String officerName,
                                           String applicationNumber, String stepName) {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new manual entry application has been assigned to you for review.

                Application Number: %s
                Current Step: %s

                Please log in to the system to review and take action.
                """, applicationNumber, stepName);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send manual entry application assignment notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }


    /**
     * Send application fee required notification to applicant.
     */
    @Async
    public void sendApplicationFeeRequiredNotification(String email,
                                                       String applicantName,
                                                       String applicationNumber) {

        String subject = "Application Fee Required - Mining Lease Application " + applicationNumber;

        String body = String.format("""
            Your mining lease application is pending for payment of the required application fee.

            Application Number: %s

            Please log in to the system and complete the payment to proceed with further processing of your application.

            Your application will only be processed after successful payment of the application fee.

            If you have already made the payment, please ignore this message.
            """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error("Failed to send Application Fee Required - Mining Lease Application notification to {} for application {}",
                    email, applicationNumber, ex);
        }
    }

    @Async
    public void sendRevisionRequestNotification(String email, String applicantName,
                                                 String applicationNumber, String stage, String remarks) {
        String subject = "Additional Information Required - " + applicationNumber;
        String body = String.format("""
                Your application requires additional information.

                Application Number: %s
                Review Stage: %s
                Remarks: %s

                Please log in to the system to provide the requested information and resubmit your application.
                """, applicationNumber, stage, remarks != null ? remarks : "N/A");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );

        }catch (Exception ex) {
            log.error(
                    "Failed to send Additional Information Required Temporary closure notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendTerminationRevisionRequestNotification(String email, String applicantName,
                                                String applicationNumber, String stage, String remarks) {
        String subject = "Additional Information Required for termination process - " + applicationNumber;
        String body = String.format("""
                Your mining lease application are under termination review please provide requires additional information.

                Application Number: %s
                Review Stage: %s
                Remarks: %s

                Please log in to the system to provide the requested information and resubmit your additional information.
                """, applicationNumber, stage, remarks != null ? remarks : "N/A");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );

        }catch (Exception ex) {
            log.error(
                    "Failed to send Additional Information Required for termination process notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }
    }


    @Async
    public void sendImmediateSuspensionRevisionRequestPromoterNotification(String email, String applicantName,
                                                           String applicationNumber, String stage, String remarks) {
        // Sent to the promoter when an officer asks them to rectify the issues behind
        // an immediate suspension.
        String subject = "Immediate Suspension - Rectification Required - " + applicationNumber;
        String body = String.format("""
                The department has requested rectification for your immediate suspension application.

                Application Number: %s
                Review Stage: %s
                Remarks: %s

                Please log in to the system, rectify the issues mentioned above and submit your rectification.

                """, applicationNumber, stage, remarks != null && !remarks.isBlank() ? remarks : "N/A");

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);


        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }
        catch (Exception ex) {
            log.error(
                    "Failed to send Immediate Suspension Revision Request Promoter notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendGRSubmissionDeadlineNotification(String email, String applicantName,
                                                      String applicationNumber, String deadline) {
        String subject = "Geological Report Submission Deadline - " + applicationNumber;
        String body = String.format("""
                This is a reminder that the geological report for your mining lease application is due.

                Application Number: %s
                Deadline: %s

                Please ensure the report is submitted before the deadline.
                """, applicationNumber, deadline);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }

        catch (Exception ex) {
            log.error("Failed to send Geological Report Submission Deadline notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendFMFSSubmissionNotification(String email, String applicantName,
                                                String applicationNumber) {
        String subject = "FMFS Submission Required - " + applicationNumber;
        String body = String.format("""
                Your mining lease application requires submission of the Final Mine Feasibility Study (FMFS).

                Application Number: %s

                Please log in to the system to upload the required document.

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send FMFS Submission Required notification to {} for application {}",
                    email,
                    applicationNumber,
                    ex
            );
        }

    }

    @Async
    public void sendMLASigningNotification(String email, String applicantName,
                                            String applicationNumber) {
        String subject = "MLA Signed - Mining Lease Application " + applicationNumber;
        String body = String.format("""
                The Mining Lease Agreement (MLA) for your mining lease application has been signed.

                Application Number: %s

                Please log in to the system to download your signed MLA document.

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }

        catch (Exception ex) {
            log.error("Failed to send MLA Signed - Mining Lease Application notification to {} for application {}",
                    email, applicationNumber, ex);
        }

    }

    @Async
    public void sendWorkOrderNotification(String email, String applicantName,
                                           String applicationNumber) {
        String subject = "Work Order Issued - Mining Lease Application " + applicationNumber;
        String body = String.format("""
                A work order has been issued for your mining lease application %1$s.

                Application Number: %s

                Please log in to the system to view and download your work order.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error("Failed to send Work Order Issued - Mining Lease Application notification to {} for application {}",
                    email, applicationNumber, ex);
        }

    }

    @Async
    public void sendTaskReassignmentNotification(String email, String officerName,
                                                  String applicationNumber, String role, String remarks) {
        if (email == null) {
            log.info("No email provided for task reassignment notification. Application: {}, Role: {}", applicationNumber, role);
            return;
        }
        String subject = "Task Reassigned - " + applicationNumber;
        String body = String.format("""
                A mining lease application task has been reassigned to you.

                Application Number: %s
                Remarks: %s
                Role: %s

                Please log in to the system to review and take action.
                """, applicationNumber, remarks, role);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }
        catch (Exception ex) {
            log.error("Failed to send task reassignment notification to {} for application {}. Reason: {}",
                    email,
                    applicationNumber,
                    ex.getMessage());
        }

    }

    @Async
    public void sendTaskRenewalEnvironmentalClearanceReassignmentNotification(String email, String officerName,
                                                 String applicationNumber, String role, String remarks) {
        if (email == null) {
            log.info("No email provided for task reassignment notification. Application: {}, Role: {}", applicationNumber, role);
            return;
        }
        String subject = "Task Reassigned - " + applicationNumber;
        String body = String.format("""
                A renewal environmental clearance application task has been reassigned to you.

                Application Number: %s
                Remarks: %s
                Role: %s

                Please log in to the system to review and take action.
                """, applicationNumber, remarks, role);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }

        catch (Exception ex) {
            log.error(
                    "Failed to send renewal environmental clearance application task has been reassignment notification to {} for application {}. Reason: {}",
                    email,
                    applicationNumber,
                    ex.getMessage()
            );
        }

    }

    @Async
    public void sendTaskReassignmentNotificationTermination(String email, String officerName,
                                                 String applicationNumber, String role) {
        if (email == null) {
            log.info("No email provided for task reassignment termination notification. Application: {}, Role: {}", applicationNumber, role);
            return;
        }
        String subject = "Task Reassigned - " + applicationNumber;
        String body = String.format("""
                A termination application task has been reassigned to you.

                Application Number: %s
                Role: %s

                Please log in to the system to review and take action.

                """, applicationNumber, role);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }
        catch (Exception ex) {
            log.error("Failed to send task reassignment termination notification to {} for application {}",
                     applicationNumber, ex.getMessage());
        }

    }

    @Async
    public void sendTerminationNotification(String email, String officerName,
                                                 String applicationNumber) {
        if (email == null) {
            log.info("No email provided for termination notification. Application: {}", applicationNumber );
            return;
        }
        String subject = "Termination Notification - " + applicationNumber;
        String body = String.format("""
                The termination of mining application %1$s has been approved by CMS Head.

                Application Number: %s

                Please log in to the system to review the details of termination.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try{
        restTemplate.postForObject(
                notificationEmailBuilderUrl,
                request,
                String.class
        );
        }
        catch (Exception ex) {
            log.error(
                    "Failed to send termination of mining has been approved notification  to {} . Reason: {}",
                    email,
                    ex.getMessage()
            );
        }
    }

    @Async
    public void sendTerminationCancellationNotification(String email, String officerName,
                                            String applicationNumber) {
        if (email == null) {
            log.info("No email provided for termination notification. Application: {}", applicationNumber );
            return;
        }
        String subject = "Termination Cancelled  - " + applicationNumber;
        String body = String.format("""
                The termination of lease has been cancelled by CMS Head.

                Application Number: %s

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(officerName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }
        catch (Exception ex) {
            log.error(
                    "Failed to send termination of lease has been cancelled notification for application {}. Reason: {}",
                    applicationNumber,
                    ex.getMessage(),
                    ex
            );
        }

    }

    public void sendUserNotification(String title, String message, Long userId, String serviceId, String recipientType, boolean actionRequired) {
        sendUserNotification(title, message, userId, serviceId, recipientType, actionRequired, null);
    }

    /**
     * Same as {@link #sendUserNotification(String, String, Long, String, String, boolean)}, but also
     * carries the specific application this notification is about, so the frontend can deep-link
     * straight to it (via Track Applications) instead of only the generic sidebar list page.
     */
    public void sendUserNotification(String title, String message, Long userId, String serviceId, String recipientType, boolean actionRequired, String applicationNumber) {

        UriComponentsBuilder urlBuilder = UriComponentsBuilder
                .fromUriString(notificationApiUrl + "/user/{userId}")
                .queryParam("title", title)
                .queryParam("message", message)
                .queryParam("serviceId", serviceId)
                .queryParam("recipientType", recipientType)
                .queryParam("actionRequired", actionRequired);
        if (applicationNumber != null && !applicationNumber.isBlank()) {
            urlBuilder.queryParam("applicationNumber", applicationNumber);
        }
        String url = urlBuilder.buildAndExpand(userId).toUriString();

        try {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(url, null, String.class);

            if (response.getStatusCode().is2xxSuccessful()) {
                logger.info("✅ Notification sent successfully to user {} | Response: {}",
                        userId, response.getBody());
            } else {
                logger.warn("⚠️ Notification API returned non-success status: {} | Body: {}",
                        response.getStatusCode(), response.getBody());
            }

        } catch (HttpStatusCodeException e) {
            logger.error("❌ Notification API responded with error: {} | Body: {}",
                    e.getStatusCode(), e.getResponseBodyAsString());
        } catch (Exception e) {
            logger.error("❌ Failed to send notification to user {} | Reason: {}",
                    userId, e.getMessage(), e);
        }
    }

    public void sendMiningLeaseMailToDirectorAssigned(String directorEmail, String directorName, String applicationNumber) {
        try {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new mining lease application has been assigned.
                Assign MPCD and Geologist focal respectively.

                Application Number: %s

                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        restTemplate.postForObject(
                notificationEmailBuilderUrl,
                request,
                String.class
        );

        log.info("Mining lease assignment notification sent to {}", directorEmail);

    } catch (Exception ex) {
        log.error("Failed to send mining lease assignment notification to {} for application {}",
                directorEmail, applicationNumber, ex);
    }
    }

    public void sendSurfaceCollectionAuctionMailToMDAssigned(String directorEmail, String directorName, String applicationNumber) {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new surface collection auction application has been assigned to you.
                Once the offline auction data are completed review the bank guarantor details. 

                Application Number: %s

                Please log in to the system to review and take action.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        try{
        restTemplate.postForObject(
                notificationEmailBuilderUrl,
                request,
                String.class
        );
        } catch (Exception ex) {
            log.error(
                    "Failed to send surface collection auction application assignment notification to {} for application {}",
                    directorEmail,
                    applicationNumber,
                    ex
            );
        }
    }

    public void sendSurfaceCollectionAuctionMailToMDBGSubmitted(String directorEmail, String directorName, String applicationNumber) {
        String subject = "BG Submitted  - " + applicationNumber;
        String body = String.format("""
                Bank guarantor details has been submitted for surface collection auction application %1$s.

                Application Number: %s

                Please log in to the system to review and take action.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        try{
        restTemplate.postForObject(
                notificationEmailBuilderUrl,
                request,
                String.class
        );
        }catch (Exception ex) {
            log.error("Failed to send Bank guarantor details submission notification to {} for application {}",
                    directorEmail,
                    applicationNumber,
                    ex
            );
        }
    }

    public void sendSurfaceCollectionAuctionMailToPromoterBGResubmit(String directorEmail, String directorName, String applicationNumber) {
        String subject = "BG Resubmit requested  - " + applicationNumber;
        String body = String.format("""
                Bank guarantor details has been reviewed for surface collection auction application %1$s. Please resubmit the bank guarantor details.

                Application Number: %s

                Please log in to the system to review and take action.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Bank guarantor details submission notification to {} for application {}",
                    directorEmail,
                    applicationNumber,
                    ex
            );
        }
    }

    public void sendSurfaceCollectionAuctionWinnerEmail(String directorEmail, String directorName, String applicationNumber) {
        String subject = "Congratulation. You are the Winner - " + applicationNumber;
        String body = String.format("""
                Surface collection auction application has been won by you. Congratulations
                Upload the bank guarantor details to proceed further.

                Application Number: %s

                Please log in to the system to review and take action.
                """,  applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        try {
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send Surface collection auction Bid winner notification to {} for application {}",
                    directorEmail,
                    applicationNumber,
                    ex
            );
        }
    }

    public void sendTerminationMailToCMSHeadAssigned(String directorEmail, String directorName, String applicationNumber) {
        String subject = "New Application Assigned - " + applicationNumber;
        String body = String.format("""
                A new termination application has been assigned to you by the system.
                
                Application Number: %s

                Please log in to the system to review and take action.

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(directorEmail);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(directorName);

        try{
            restTemplate.postForObject(
                    notificationEmailBuilderUrl,
                    request,
                    String.class
            );
        }catch (Exception ex) {
            log.error(
                    "Failed to send termination application notification to {} for application {}",
                    directorEmail,
                    applicationNumber,
                    ex
            );
        }

    }

    /**
     * Send application submitted notification to applicant.
     */
    @Async
    public void sendApplicationSuspendedNotification(String email, String applicantName,
                                                     String applicationNumber) {
        String subject = "Mining Lease Application has been suspended - " + applicationNumber;
        String body = String.format("""
                Your Mining lease application has been suspended.

                Application Number: %s

                """, applicationNumber);

        EmailRequest request = new EmailRequest();
        request.setTo(email);
        request.setSubject(subject);
        request.setBody(body);
        request.setRecipientName(applicantName);

        try{
        restTemplate.postForObject(
                notificationEmailBuilderUrl,
                request,
                String.class
        );
        }catch (Exception ex) {
            log.error("Failed to send exploration permit submission notification to {} for application {}",
                     applicationNumber, ex);
        }

    }
}
