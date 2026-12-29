package com.kashi.grc.enquiry.service;

import com.kashi.grc.common.domain.EmailTemplate;
import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.common.repository.EmailTemplateRepository;
import com.kashi.grc.common.service.EmailSenderService;
import com.kashi.grc.common.service.MailService;
import com.kashi.grc.enquiry.domain.Enquiry;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * "Reply by email" from the enquiry inbox.
 *
 * The email is sent FIRST, on the request thread, and the reply is recorded
 * on the enquiry only once SES has accepted it, so the timeline never claims
 * a reply that did not leave. A refusal (SES sandbox, unverified domain…) comes
 * back to the person who pressed Send with SES's own reason, and is in
 * email_log like every other send.
 *
 * The email comes from app.mail.from (noreply@…) with Reply-To set to
 * kashi.enquiries.reply-to, so the enquirer's answer lands in the team's
 * mailbox, not in a no-reply void.
 *
 * Templates (table emailtemplate, editable in the email templates admin):
 *   enquiry-reply            the email itself; {{replyHtml}} is the typed text
 *   enquiry-preset-<key>     ready-made replies (text/plain), offered in the
 *                            reply box; description = the label shown
 * Both support {{firstName}} {{fullName}} {{reference}} {{typeLabel}}
 * {{company}} {{bookingLink}} {{senderName}}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EnquiryReplyService {

    /** Ready-made replies, in the order offered; the type each suits first. */
    private static final List<String[]> PRESETS = List.of(
            new String[]{"demo",    "DEMO"},
            new String[]{"trial",   "TRIAL"},
            new String[]{"sales",   "CONTACT_SALES"},
            new String[]{"support", "SUPPORT"},
            new String[]{"general", "GENERAL"});

    private final EnquiryService          enquiryService;
    private final EmailTemplateRepository templateRepository;
    private final EmailSenderService      emailSenderService;
    private final UserRepository          userRepository;

    @Value("${kashi.enquiries.reply-to:support@kashiguard.com}")
    private String replyTo;

    @Value("${kashi.enquiries.booking-url:}")
    private String bookingUrl;

    /** The ready-made replies, already filled in for this enquiry, plus the default subject. */
    public Map<String, Object> presets(Long enquiryId, Long actorId) {
        Enquiry e = enquiryService.require(enquiryId);
        Map<String, String> v = vars(e, actorId);
        List<Map<String, Object>> list = new ArrayList<>();
        for (String[] p : PRESETS) {
            templateRepository.findByNameAndIsActiveTrue("enquiry-preset-" + p[0]).ifPresent(t -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", p[0]);
                m.put("label", t.getDescription());
                m.put("subject", MailService.merge(t.getSubject(), v));
                m.put("body", MailService.merge(t.getContent(), v));
                m.put("suggested", p[1].equals(e.getEnquiryType()));
                list.add(m);
            });
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("to", e.getEmail());
        out.put("toName", e.getFullName());
        out.put("replyTo", replyTo);
        out.put("defaultSubject", defaultSubject(e));
        out.put("bookingLinkSet", bookingUrl != null && !bookingUrl.isBlank());
        out.put("presets", list);
        return out;
    }

    /** Send the reply, then record it on the enquiry. Returns the enquiry, refreshed. */
    public Map<String, Object> reply(Long enquiryId, String subject, String body, Long actorId) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) throw bad("body", "Write a reply first.");
        if (text.length() > 10_000) throw bad("body", "Please keep the reply under 10,000 characters.");
        if (text.contains("{{bookingLink}}") || text.contains("[booking link]"))
            throw bad("body", "The reply still has a placeholder for the booking link. Replace it with a link, or remove it.");

        Enquiry e = enquiryService.require(enquiryId);
        if (e.getEmail() == null || e.getEmail().isBlank())
            throw new BusinessException("ENQUIRY_NO_EMAIL", "This enquiry has no email address to reply to.", HttpStatus.UNPROCESSABLE_ENTITY);

        String subj = subject == null || subject.isBlank() ? defaultSubject(e) : subject.trim();
        if (subj.length() > 300) throw bad("subject", "Please keep the subject under 300 characters.");
        // Keep the reference in the subject: it is how the team (and later the
        // mailbox reader) ties the enquirer's answer back to this enquiry.
        if (!subj.contains(e.getReference())) subj = subj + " [" + e.getReference() + "]";

        EmailTemplate t = templateRepository.findByNameAndIsActiveTrue("enquiry-reply").orElseThrow(() ->
                new BusinessException("EMAIL_TEMPLATE_MISSING",
                        "The 'enquiry-reply' email template is missing or switched off. Add it under Email templates, then send again.",
                        HttpStatus.UNPROCESSABLE_ENTITY));

        Map<String, String> v = vars(e, actorId);
        v.put("subject", subj);
        v.put("replyHtml", toHtml(text));
        v.put("replyText", text);
        String content = MailService.merge(t.getContent(), v);

        try {
            emailSenderService.sendNowAndRecord(subj, content, t.getMimeType(), e.getEmail(), replyTo);
        } catch (EmailSenderService.MailDeliveryException ex) {
            log.warn("[ENQUIRY-REPLY] not sent | enquiry={} to={} reason={}", e.getReference(), e.getEmail(), ex.getMessage());
            throw new BusinessException("EMAIL_NOT_SENT",
                    "The email was not sent, so nothing was recorded. Reason from the mail service: " + ex.getMessage(),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        enquiryService.recordEmailReply(enquiryId, subj, text, actorId);
        log.info("[ENQUIRY-REPLY] sent | enquiry={} to={} by={}", e.getReference(), e.getEmail(), actorId);
        return enquiryService.get(enquiryId);
    }

    // ── internals ────────────────────────────────────────────────────────────

    private Map<String, String> vars(Enquiry e, Long actorId) {
        String full = e.getFullName() == null ? "" : e.getFullName().trim();
        Map<String, String> v = new LinkedHashMap<>();
        v.put("firstName", full.isBlank() ? "there" : full.split("\\s+")[0]);
        v.put("fullName", full);
        v.put("reference", nz(e.getReference()));
        v.put("typeLabel", EnquiryService.label(e.getEnquiryType()));
        v.put("company", nz(e.getCompany()));
        // Left as a visible placeholder when no booking link is configured, so
        // the person sending sees it and the send is refused until it is replaced.
        v.put("bookingLink", bookingUrl == null || bookingUrl.isBlank() ? "[booking link]" : bookingUrl.trim());
        v.put("senderName", senderName(actorId));
        return v;
    }

    private String defaultSubject(Enquiry e) {
        return "Re: Your " + EnquiryService.label(e.getEnquiryType()) + " [" + e.getReference() + "]";
    }

    private String senderName(Long actorId) {
        if (actorId == null) return "The KashiGuard team";
        return userRepository.findById(actorId).map(User::getFirstName)
                .filter(n -> n != null && !n.isBlank())
                .map(n -> n + ", KashiGuard").orElse("The KashiGuard team");
    }

    /** The typed reply as safe HTML: escaped, paragraphs and line breaks kept. */
    private static String toHtml(String text) {
        String esc = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        // Make bare links clickable (after escaping, so no markup can be injected).
        esc = esc.replaceAll("(https?://[^\\s<]+)", "<a href=\"$1\" style=\"color:#7444AE\">$1</a>");
        StringBuilder out = new StringBuilder();
        for (String para : esc.split("\\r?\\n\\s*\\r?\\n")) {
            out.append("<p style=\"margin:0 0 14px\">").append(para.replaceAll("\\r?\\n", "<br>")).append("</p>");
        }
        return out.toString();
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static BusinessException bad(String field, String msg) {
        return new BusinessException("VALIDATION_ERROR", msg, HttpStatus.BAD_REQUEST);
    }
}