package com.kashi.grc.common.controller;

import com.kashi.grc.common.config.AwsSesConfig;
import com.kashi.grc.common.domain.EmailLog;
import com.kashi.grc.common.dto.ApiResponse;
import com.kashi.grc.common.repository.EmailLogRepository;
import com.kashi.grc.common.service.EmailSenderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.mail.internet.InternetAddress;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.GetAccountRequest;
import software.amazon.awssdk.services.sesv2.model.GetAccountResponse;
import software.amazon.awssdk.services.sesv2.model.GetEmailIdentityRequest;
import software.amazon.awssdk.services.sesv2.model.GetEmailIdentityResponse;
import software.amazon.awssdk.services.sesv2.model.SesV2Exception;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Why did nobody get the email? — for the platform team.
 *
 * Sends are asynchronous: an API that sends mail answers 200 as soon as the
 * email is QUEUED (Kafka, or a background thread). Whether SES then accepted
 * it is only in the logs and in email_log. These two routes make it visible:
 *
 *   GET  /v1/admin/email/diagnose  the SES account as AWS sees it from this
 *        server (region, sandbox, sending enabled, quota), whether the sender
 *        domain/address is verified (and DKIM), recent email_log rows with
 *        SES's own error messages, and a plain-language list of problems.
 *   POST /v1/admin/email/test {to}  send one email NOW, on this thread,
 *        bypassing Kafka — the answer is SES's real response or error.
 *
 * Under /v1/admin/**, so SecurityConfig limits it to SIDE_SYSTEM.
 */
@Slf4j
@RestController
@RequestMapping("/v1/admin/email")
@Tag(name = "Email diagnostics — platform")
@RequiredArgsConstructor
public class EmailDiagnosticsController {

    private final SesV2Client        ses;
    private final AwsSesConfig       sesConfig;
    private final EmailSenderService sender;
    private final EmailLogRepository emailLogRepository;

    @Value("${app.mail.from}")
    private String emailFrom;

    @Value("${kashi.kafka.enabled:false}")
    private boolean kafkaEnabled;

    @GetMapping("/diagnose")
    @Operation(summary = "SES account, sender identity and recent sends — with what is wrong")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnose() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        out.put("region", sesConfig.sesRegion());
        out.put("deliveryPath", kafkaEnabled ? "KAFKA (topic kashigrc.email.requested, consumer group kashigrc-email)" : "DIRECT (background thread)");

        String address = null;
        try {
            InternetAddress from = sender.fromAddress();
            address = from.getAddress();
            out.put("from", from.toString());
        } catch (Exception e) {
            out.put("from", emailFrom);
            problems.add("app.mail.from is not a valid address (\"" + emailFrom + "\"): " + e.getMessage());
        }

        // The account, as SES sees it from this server, in this region.
        Map<String, Object> account = new LinkedHashMap<>();
        try {
            GetAccountResponse a = ses.getAccount(GetAccountRequest.builder().build());
            account.put("productionAccess", a.productionAccessEnabled());
            account.put("sendingEnabled", a.sendingEnabled());
            account.put("enforcementStatus", a.enforcementStatus());
            if (a.sendQuota() != null) {
                account.put("max24HourSend", a.sendQuota().max24HourSend());
                account.put("sentLast24Hours", a.sendQuota().sentLast24Hours());
                account.put("maxSendRatePerSecond", a.sendQuota().maxSendRate());
                if (a.sendQuota().max24HourSend() != null && a.sendQuota().sentLast24Hours() != null
                        && a.sendQuota().sentLast24Hours() >= a.sendQuota().max24HourSend()) {
                    problems.add("The 24-hour sending quota is used up (" + a.sendQuota().sentLast24Hours().intValue()
                            + " of " + a.sendQuota().max24HourSend().intValue() + "). SES refuses further sends until it resets.");
                }
            }
            if (!Boolean.TRUE.equals(a.productionAccessEnabled())) {
                problems.add("SES is in the SANDBOX in " + sesConfig.sesRegion() + ": it only delivers to addresses (or domains) "
                        + "verified in SES — every other recipient is refused. Request production access in the SES console "
                        + "(Account dashboard → Request production access), or verify the test recipients.");
            }
            if (Boolean.FALSE.equals(a.sendingEnabled())) {
                problems.add("Sending is PAUSED for this SES account (" + a.enforcementStatus() + "). Check the SES account dashboard.");
            }
        } catch (SesV2Exception e) {
            account.put("error", sesError(e));
            problems.add(hintFor(e, "reading the SES account"));
        } catch (Exception e) {
            account.put("error", e.getMessage());
            problems.add("Could not reach SES from this server: " + e.getMessage());
        }
        out.put("account", account);

        // Is the sender verified? The domain covers every address on it.
        List<Map<String, Object>> identities = new ArrayList<>();
        boolean verified = false;
        if (address != null) {
            String domain = address.substring(address.indexOf('@') + 1);
            for (String id : List.of(domain, address)) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("identity", id);
                try {
                    GetEmailIdentityResponse r = ses.getEmailIdentity(GetEmailIdentityRequest.builder().emailIdentity(id).build());
                    x.put("type", r.identityTypeAsString());
                    x.put("verifiedForSending", r.verifiedForSendingStatus());
                    x.put("dkim", r.dkimAttributes() == null ? null : r.dkimAttributes().statusAsString());
                    if (Boolean.TRUE.equals(r.verifiedForSendingStatus())) verified = true;
                    if (r.dkimAttributes() != null && !"SUCCESS".equals(r.dkimAttributes().statusAsString()) && id.equals(domain)) {
                        problems.add("DKIM for " + domain + " is " + r.dkimAttributes().statusAsString()
                                + ": add the three CNAME records SES shows for the domain. Without DKIM, Gmail and Outlook "
                                + "often bin or reject the mail even when SES says it was sent.");
                    }
                } catch (SesV2Exception e) {
                    x.put("error", sesError(e));
                    if (e.statusCode() != 404) problems.add(hintFor(e, "reading identity " + id));
                } catch (Exception e) {
                    x.put("error", e.getMessage());
                }
                identities.add(x);
            }
            if (!verified) {
                problems.add("Neither " + address + " nor its domain is a VERIFIED identity in SES " + sesConfig.sesRegion()
                        + ". SES refuses to send from an unverified sender. Verify the domain in that region "
                        + "(or point aws.ses.region at the region where it is verified).");
            }
        }
        out.put("senderIdentities", identities);

        // What actually happened to recent sends.
        LocalDateTime dayAgo = LocalDateTime.now().minusHours(24);
        long sent = emailLogRepository.countByStatusAndCreatedAtAfter(EmailLog.Status.SENT, dayAgo);
        long failed = emailLogRepository.countByStatusAndCreatedAtAfter(EmailLog.Status.FAILED, dayAgo);
        out.put("last24h", Map.of("sent", sent, "failed", failed));
        List<Map<String, Object>> recent = new ArrayList<>();
        for (EmailLog l : emailLogRepository.findTop30ByOrderByIdDesc()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("at", l.getCreatedAt());
            r.put("to", l.getRecipient());
            r.put("template", l.getTemplateName());
            r.put("subject", l.getSubject());
            r.put("status", l.getStatus());
            r.put("error", l.getErrorMessage());
            r.put("attempts", l.getAttempts());
            recent.add(r);
        }
        out.put("recent", recent);
        if (failed > 0) problems.add(failed + " email(s) FAILED in the last 24 hours — see \"recent\" for SES's reason on each.");
        if (kafkaEnabled && sent == 0 && failed == 0) {
            problems.add("No email was processed in the last 24 hours. With Kafka on, emails are only sent by a running consumer "
                    + "of kashigrc.email.requested (group kashigrc-email). If another instance — a developer's laptop on the same "
                    + "Confluent cluster — is in that group, it takes some or all emails, and they are sent (or fail) THERE and "
                    + "logged in ITS database, never here. Run local backends with kashi.kafka.enabled=false or a separate cluster.");
        }
        out.put("problems", problems);
        out.put("ok", problems.isEmpty());
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @PostMapping("/test")
    @Operation(summary = "Send one email now, bypassing Kafka — returns SES's real answer")
    public ResponseEntity<ApiResponse<Map<String, Object>>> test(@RequestBody Map<String, Object> body) {
        String to = body == null || body.get("to") == null ? "" : body.get("to").toString().trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("to", to);
        out.put("region", sesConfig.sesRegion());
        if (!to.matches("^[^\\s@]{1,100}@[^\\s@]{1,100}\\.[^\\s@]{2,40}$")) {
            out.put("sent", false);
            out.put("error", "Give one email address in \"to\"");
            return ResponseEntity.ok(ApiResponse.success(out));
        }
        try {
            sender.sendMailSync("KashiGuard email test",
                    "<div style=\"font-family:Arial,sans-serif;font-size:14px\"><p>This is a test email from KashiGuard.</p>"
                            + "<p>If you can read it, sending works from this server (SES region " + sesConfig.sesRegion() + ").</p>"
                            + "<p style=\"color:#6b7280;font-size:12px\">Sent " + LocalDateTime.now() + " UTC</p></div>",
                    "text/html", to);
            out.put("sent", true);
            out.put("note", "SES accepted it. If it does not arrive within a few minutes, look in spam, and check DKIM on /diagnose.");
        } catch (EmailSenderService.MailDeliveryException e) {
            out.put("sent", false);
            Throwable c = e.getCause();
            out.put("error", c instanceof SesV2Exception se ? sesError(se) : e.getMessage());
            if (c instanceof SesV2Exception se) out.put("hint", hintFor(se, "sending"));
        }
        log.info("[EMAIL] Test send | to={} | result={}", to, out.get("sent"));
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    private static String sesError(SesV2Exception e) {
        String code = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null;
        String msg = e.awsErrorDetails() != null ? e.awsErrorDetails().errorMessage() : e.getMessage();
        return (code != null ? code + ": " : "") + msg;
    }

    /** SES's error, translated into what to do about it. */
    private String hintFor(SesV2Exception e, String doing) {
        String code = e.awsErrorDetails() != null && e.awsErrorDetails().errorCode() != null ? e.awsErrorDetails().errorCode() : "";
        String msg = e.awsErrorDetails() != null && e.awsErrorDetails().errorMessage() != null ? e.awsErrorDetails().errorMessage() : "";
        if (e.statusCode() == 403 || code.contains("AccessDenied") || code.contains("NotAuthorized")) {
            return "The AWS keys this server uses for SES are not allowed to " + doing + " (" + code + "). The SES client uses "
                    + "aws.ses.access-key, or the S3 keys when that is unset — give that IAM user ses:SendEmail, "
                    + "ses:SendRawEmail and ses:GetAccount, or set aws.ses.access-key/secret-key to a user that has them.";
        }
        if (code.contains("InvalidClientTokenId") || code.contains("SignatureDoesNotMatch") || code.contains("UnrecognizedClient")) {
            return "The AWS keys for SES are wrong or deleted (" + code + "). Check aws.ses.access-key/secret-key (or the S3 keys).";
        }
        if (msg.contains("not verified")) {
            return "SES says an address is not verified: " + msg + " — in the sandbox every RECIPIENT must be verified too. "
                    + "Request production access, or verify the sender domain in region " + sesConfig.sesRegion() + ".";
        }
        return "SES error while " + doing + ": " + code + " " + msg;
    }
}