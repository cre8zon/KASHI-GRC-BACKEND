package com.kashi.grc.common.service;

import jakarta.activation.DataSource;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.*;

import com.kashi.grc.common.domain.EmailLog;
import com.kashi.grc.common.repository.EmailLogRepository;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.UUID;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * Low-level Email sender using AWS SES v2 SDK.
 * Do NOT call directly from business logic — use {@link MailService} instead
 * so subject/body come from DB templates (and sends flow through Kafka).
 *
 * TWO SEND VARIANTS — the difference matters:
 *
 *  sendMail (@Async, swallows exceptions)
 *      Legacy fire-and-forget path, used only when Kafka is disabled.
 *      A failure is logged and LOST — no retry, no record.
 *
 *  sendMailSync (same thread, THROWS on failure)
 *      Used by EmailEventConsumer. Must run on the Kafka listener thread
 *      and must propagate exceptions — that is what triggers the
 *      retry-with-backoff → dead-letter-topic machinery.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class EmailSenderService {

    private final SesV2Client sesV2Client;
    private final EmailLogRepository emailLogRepository;

    @Value("${app.mail.from}")
    private String emailFrom;

    @Value("${app.mail.from.name:}")
    private String emailFromName;

    /**
     * Synchronous send using AWS SES API that PROPAGATES failures.
     * Called by EmailEventConsumer so Kafka's error handler can retry / DLT.
     *
     * @throws MailDeliveryException on any SES API failure
     */
    public void sendMailSync(String subject, String body, String mimeType, String email) {
        sendMailSync(subject, body, mimeType, email, null);
    }

    /**
     * Same send, with a Reply-To address: the email still comes from
     * app.mail.from (noreply@…), but the recipient's "Reply" goes to replyTo.
     * Null or blank replyTo = no Reply-To header, exactly as before.
     */
    public void sendMailSync(String subject, String body, String mimeType, String email, String replyTo) {
        try {
            List<String> recipients = parseRecipients(email);
            if (recipients.isEmpty()) {
                throw new MailDeliveryException("No valid recipient email address found", null);
            }

            String formattedFrom = fromAddress().toString();

            Body bodyPayload;
            if ("text/html".equalsIgnoreCase(mimeType)) {
                bodyPayload = Body.builder().html(Content.builder().data(body).build()).build();
            } else {
                bodyPayload = Body.builder().text(Content.builder().data(body).build()).build();
            }

            SendEmailRequest.Builder builder = SendEmailRequest.builder()
                    .fromEmailAddress(formattedFrom)
                    .destination(Destination.builder().toAddresses(recipients).build());
            if (replyTo != null && !replyTo.isBlank()) {
                builder.replyToAddresses(parseRecipients(replyTo));
            }
            SendEmailRequest request = builder
                    .content(EmailContent.builder()
                            .simple(software.amazon.awssdk.services.sesv2.model.Message.builder() // <-- Yahan fully qualified name use karein
                                    .subject(Content.builder().data(subject).build())
                                    .body(bodyPayload)
                                    .build())
                            .build())
                    .build();

            sesV2Client.sendEmail(request);
            log.debug("Email sent successfully via AWS SES to {} — subject: {}", email, subject);

        } catch (SesV2Exception e) {
            log.error("AWS SES API Error while sending email to {}: {}", email, e.awsErrorDetails().errorMessage());
            throw new MailDeliveryException("AWS SES Send Failed: " + e.awsErrorDetails().errorMessage(), e);
        } catch (Exception e) {
            log.error("Failed sending email via AWS SES to {}", email, e);
            throw new MailDeliveryException("SES Send Failed", e);
        }
    }

    /**
     * Synchronous send for emails WITH ATTACHMENTS using Raw MIME message via AWS SES.
     */
    public void sendMailWithAttachmentSync(String email, String subject, String body,
                                           String mimeType, DataSource attachment, String fileName) {
        try {
            List<String> recipients = parseRecipients(email);
            if (recipients.isEmpty()) {
                throw new MailDeliveryException("No valid recipient email address found", null);
            }

            // Create MIME message
            Session session = Session.getDefaultInstance(new Properties());
            MimeMessage mimeMessage = new MimeMessage(session);

            mimeMessage.setFrom(fromAddress());

            for (String recipient : recipients) {
                mimeMessage.addRecipient(Message.RecipientType.TO, new InternetAddress(recipient));
            }
            mimeMessage.setSubject(subject, "UTF-8");

            // Multipart body setup
            MimeMultipart multipart = new MimeMultipart("mixed");

            // Text/HTML Part
            MimeBodyPart bodyPart = new MimeBodyPart();
            if ("text/html".equalsIgnoreCase(mimeType)) {
                bodyPart.setContent(body, "text/html; charset=UTF-8");
            } else {
                bodyPart.setText(body, "UTF-8");
            }
            multipart.addBodyPart(bodyPart);

            // Attachment Part
            if (attachment != null) {
                MimeBodyPart attachmentPart = new MimeBodyPart();
                attachmentPart.setDataHandler(new jakarta.activation.DataHandler(attachment));
                attachmentPart.setFileName(StringUtils.hasText(fileName) ? fileName : "attachment");
                multipart.addBodyPart(attachmentPart);
            }

            mimeMessage.setContent(multipart);

            // Convert MIME message to Raw SES Payload
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            mimeMessage.writeTo(outputStream);

            SendEmailRequest request = SendEmailRequest.builder()
                    .content(EmailContent.builder()
                            .raw(RawMessage.builder()
                                    .data(SdkBytes.fromByteArray(outputStream.toByteArray()))
                                    .build())
                            .build())
                    .build();

            sesV2Client.sendEmail(request);
            log.debug("Email with attachment sent successfully via AWS SES to {}", email);

        } catch (SesV2Exception e) {
            log.error("AWS SES API Error while sending attachment email to {}: {}", email, e.awsErrorDetails().errorMessage());
            throw new MailDeliveryException("AWS SES Attachment Send Failed: " + e.awsErrorDetails().errorMessage(), e);
        } catch (Exception e) {
            log.error("Failed to send email with attachment via AWS SES to {}", email, e);
            throw new MailDeliveryException("SES Raw Email Send Failed", e);
        }
    }

    /**
     * The sender. app.mail.from may be a bare address ("noreply@kashiguard.com")
     * or already carry a name ("KashiGuard <noreply@kashiguard.com>" — as it
     * does now). The old code wrapped it again when app.mail.from.name was set
     * ("KashiGuard <KashiGuard <noreply@…>>"), which SES rejects for EVERY
     * email; and passed "Name <addr>" as a bare address to MIME. Parsed once
     * here, MIME-encoded, so both send paths get a valid From.
     */
    public InternetAddress fromAddress() throws java.io.UnsupportedEncodingException, jakarta.mail.internet.AddressException {
        InternetAddress parsed = new InternetAddress(emailFrom.trim(), true);
        String name = StringUtils.hasText(emailFromName) ? emailFromName.trim() : parsed.getPersonal();
        return StringUtils.hasText(name) ? new InternetAddress(parsed.getAddress(), name, "UTF-8")
                : new InternetAddress(parsed.getAddress());
    }

    private List<String> parseRecipients(String email) {
        return Arrays.stream(email.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .collect(Collectors.toList());
    }

    /** Unchecked wrapper so callers up the Kafka stack see a single exception type. */
    public static class MailDeliveryException extends RuntimeException {
        public MailDeliveryException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ── Legacy fire-and-forget (Kafka-disabled fallback) ─────────

    //
    // These used to log a failure and nothing else: the API had answered 200
    // long before, so an email that never left looked exactly like one that
    // did. Every outcome now lands in email_log (SENT, or FAILED with SES's
    // own reason) like the Kafka path's sends, so "why didn't they get it?"
    // has an answer in one query or on /v1/admin/email/diagnose.

    /**
     * Send now, on this thread, record the outcome in email_log, and THROW on
     * failure, for a person pressing Send who must be told if it didn't go
     * (an enquiry reply). Not for bulk or background mail.
     */
    public void sendNowAndRecord(String subject, String body, String mimeType, String email, String replyTo) {
        try {
            sendMailSync(subject, body, mimeType, email, replyTo);
            record(email, subject, EmailLog.Status.SENT, null);
        } catch (MailDeliveryException e) {
            record(email, subject, EmailLog.Status.FAILED, e.getMessage());
            throw e;
        }
    }

    @Async
    public void sendMail(String subject, String body, String mimeType, String email) {
        try {
            sendMailSync(subject, body, mimeType, email);
            record(email, subject, EmailLog.Status.SENT, null);
        } catch (MailDeliveryException e) {
            log.error("Failed to send email to {}: {}", email, e.getMessage(), e);
            record(email, subject, EmailLog.Status.FAILED, e.getMessage());
        }
    }

    @Async
    public void sendMailWithAttachment(String email, String subject, String body,
                                       String mimeType, DataSource attachment, String name) {
        try {
            sendMailWithAttachmentSync(email, subject, body, mimeType, attachment, name);
            record(email, subject, EmailLog.Status.SENT, null);
        } catch (MailDeliveryException e) {
            log.error("Failed to send email with attachment to {}: {}", email, e.getMessage(), e);
            record(email, subject, EmailLog.Status.FAILED, e.getMessage());
        }
    }

    /** One email_log row for a direct (non-Kafka) send. Never throws. */
    private void record(String to, String subject, EmailLog.Status status, String error) {
        try {
            emailLogRepository.save(EmailLog.builder()
                    .eventId(UUID.randomUUID().toString())
                    .recipient(to == null ? "unknown" : (to.length() > 320 ? to.substring(0, 320) : to))
                    .templateName("direct")
                    .subject(subject == null ? null : (subject.length() > 500 ? subject.substring(0, 500) : subject))
                    .status(status)
                    .errorMessage(error == null ? null : (error.length() > 1000 ? error.substring(0, 1000) : error))
                    .attempts(1)
                    .sentAt(status == EmailLog.Status.SENT ? LocalDateTime.now() : null)
                    .build());
        } catch (Exception e) {
            log.warn("Could not write email_log for a direct send to {}: {}", to, e.getMessage());
        }
    }
}