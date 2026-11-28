package com.nslindia.procurezone.notification.service;

import com.nslindia.procurezone.notification.dto.DailySummaryEmailData;
import com.nslindia.procurezone.notification.dto.DataCleanupEmailData;
import com.nslindia.procurezone.notification.dto.EmailAttachment;
import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.dto.IndentReminderEmailData;
import com.nslindia.procurezone.notification.dto.InventoryAlertEmailData;
import com.nslindia.procurezone.notification.dto.InventoryReconciliationEmailData;
import com.nslindia.procurezone.notification.dto.MonthlyAnalyticsEmailData;
import com.nslindia.procurezone.notification.dto.PODeliveryReminderEmailData;
import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.model.EmailTemplate;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;
import jakarta.annotation.PostConstruct;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Service for sending emails with template support
 * Provides HTML email, attachments, and logging functionality
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EmailService {

    private final JavaMailSender mailSender;
    private final EmailTemplateRepository emailTemplateRepository;
    private final EmailLogRepository emailLogRepository;

    // Default recipient list for system notifications (can be configured)
    private static final String PROCUREMENT_TEAM_EMAIL = "procurement@nslindia.com";
    private static final String INVENTORY_TEAM_EMAIL = "inventory@nslindia.com";
    private static final String ADMIN_EMAIL = "admin@nslindia.com";

    // Sender ("From") address. Fully parameterized (env SMTP_FROM / app.mail.from) so real relay
    // details drop in with zero code change. Previously NO From was set at all, which real relays
    // reject — the legacy system sent from ezone@nslgroup.co.in, kept as the default here.
    @Value("${app.mail.from:ezone@nslgroup.co.in}")
    private String fromAddress;

    // ---- Recipient redirect (test / UAT safety) --------------------------------------------------
    // DEFAULT ON, fail-closed. While enabled, EVERY outgoing mail goes only to the redirect list; the
    // real To/CC/BCC are dropped from the wire and kept only in tbl_email_log. Enabled + empty list =
    // nothing is sent. The ONLY way to reach real recipients is an explicit MAIL_REDIRECT_ENABLED=false.
    // The env var is read directly as the fallback (not via a yml mapping) so it works on a server whose
    // out-of-repo config files know nothing about this feature. Raw strings, parsed below, so a typo such
    // as "flase" leaves the redirect ON instead of failing startup or silently turning it off.
    @Value("${app.mail.redirect.enabled:${MAIL_REDIRECT_ENABLED:true}}")
    private String redirectEnabledRaw;

    @Value("${app.mail.redirect.to:${MAIL_REDIRECT_TO:}}")
    private String redirectToRaw;

    // ---- Direct document links ----------------------------------------------------------------------
    // Base URL of the web app (env APP_BASE_URL, e.g. http://172.16.9.158 for UAT). Used ONLY to build the
    // link in indent / issue-note mails. Missing or not an http(s) URL -> no link is built and the mail goes
    // out without one: a link is never guessed from a host name. Field injection (like fromAddress) so the
    // constructor stays as it was.
    @Value("${app.base-url:${APP_BASE_URL:}}")
    private String baseUrlRaw;

    /** Tag written to tbl_email_log.log_triggered_by so redirected rows are distinguishable in SQL. */
    private static final String TRIGGERED_BY_REDIRECTED = "SYSTEM [REDIRECTED]";
    private static final String TRIGGERED_BY_REDIRECT_BLOCKED = "SYSTEM [REDIRECT-BLOCKED]";

    /**
     * EmailLogRepository.findFailedEmailsForRetry only picks up FAILED rows with retryCount &lt; 3.
     * A row blocked by the redirect policy is set to this value so that, if redirect is later switched
     * off, a retry can never deliver an old test mail to its real recipients.
     */
    private static final int RETRY_LIMIT_REACHED = 3;

    /** Why a mail that had recipients was not sent at all (recorded in the FAILED audit row). */
    static final String NO_VALID_RECIPIENT = "no valid recipient";

    /**
     * The recipients that survive the format check (UAT round 2, M4). One bad address - for example the account whose
     * login is the plain username "bharath.n", which is not an email address - used to make the SMTP server reject the
     * WHOLE message, so none of the other recipients got it. Now each address in To / CC / BCC is checked with the same
     * rule as the employee save check (name@dotted-domain) and only the valid ones are sent to.
     */
    private record Screened(List<String> to, List<String> cc, List<String> bcc, int skipped) {
        boolean hasAnyValid() {
            return !(to.isEmpty() && cc.isEmpty() && bcc.isEmpty());
        }
    }

    /** What actually goes on the wire for one request (after the redirect policy has been applied). */
    private record Delivery(List<String> to, List<String> cc, List<String> bcc, String subject,
            boolean redirected, boolean blocked) {
    }

    // ------------------------------------------------------------------------------------------------
    // Mail-health: this class only REPORTS faults to an optional listener (MailHealthAlertService registers
    // itself when alerting is on). It never decides whether, when or to whom an alert goes, and a listener that
    // throws can never break a send. No listener (tests, alerting off) = exactly the previous behaviour.
    // ------------------------------------------------------------------------------------------------
    private volatile java.util.function.Consumer<MailFault> faultListener;

    public void setFaultListener(java.util.function.Consumer<MailFault> listener) {
        this.faultListener = listener;
    }

    private void fault(MailFault fault) {
        java.util.function.Consumer<MailFault> l = faultListener;
        if (l == null) {
            return;
        }
        try {
            l.accept(fault);
        } catch (Throwable t) {
            log.warn("[MAIL-ALERT] fault listener failed (ignored, the send is not affected): {}", t.toString());
        }
    }

    /** Faults of the alert / canary mails themselves are never reported (loop guard). */
    private boolean reportable(EmailRequest request) {
        return !request.isInternal() && !MailFault.isInternalTemplate(request.getTemplateCode());
    }

    /** True when {@code APP_BASE_URL} is a usable http(s) URL (mails then carry a direct link). */
    public boolean baseUrlConfigured() {
        return DocumentLinks.normalizeBaseUrl(baseUrlRaw).isPresent();
    }

    /** The SMTP host in use, for the startup notice ("n/a" when the sender is not a JavaMailSenderImpl). */
    public String senderHost() {
        return mailSender instanceof JavaMailSenderImpl impl ? impl.getHost() + ":" + impl.getPort() : "n/a";
    }

    /** The redirect policy in words: OFF / ON (fail-closed, no target) / ON (n targets). No addresses. */
    public String redirectStateText() {
        if (!isRedirectEnabled(redirectEnabledRaw)) {
            return "OFF (mail goes to the real recipients)";
        }
        int n = parseAddressList(redirectToRaw).size();
        return n == 0 ? "ON, fail-closed (no redirect target: all workflow mail is blocked)"
                : "ON (all workflow mail is redirected to " + n + " test address(es))";
    }

    /** Short, address-free text for a fault reason. */
    private static String shortReason(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("[\\r\\n]+", " ").trim();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "..." : oneLine;
    }

    /**
     * An SMTP exception (connect, timeout, authentication, relay rejection) is reported with the short ROOT error text
     * only: no template, no reference (the FAILED-row fault carries those), so the same relay problem is one alert
     * whichever mail ran into it.
     */
    /**
     * The innermost error: Spring's MailSendException keeps the real SMTP error in its list of message exceptions and
     * JavaMail chains with getNextException(), neither of which is getCause().
     */
    static Throwable rootOf(Throwable e) {
        Throwable t = e;
        for (int depth = 0; depth < 10; depth++) {
            Throwable next = null;
            if (t instanceof org.springframework.mail.MailSendException m && m.getMessageExceptions() != null
                    && m.getMessageExceptions().length > 0) {
                next = m.getMessageExceptions()[0];
            } else if (t instanceof MessagingException me && me.getNextException() != null) {
                next = me.getNextException();
            } else if (t.getCause() != null && t.getCause() != t) {
                next = t.getCause();
            }
            if (next == null) {
                break;
            }
            t = next;
        }
        return t;
    }

    private void smtpFault(EmailRequest request, Exception e) {
        if (reportable(request) && (e instanceof MessagingException || e instanceof org.springframework.mail.MailException)) {
            Throwable root = rootOf(e);
            fault(MailFault.of(MailFault.Type.SMTP_ERROR, null, null, null,
                    shortReason(root.getClass().getSimpleName() + ": " + root.getMessage())));
        }
    }

    /**
     * Checks every To / CC / BCC address and keeps the valid ones, trimmed. One INFO line per skipped address says
     * which field it was in and why. A To list with no valid address but with valid CC addresses sends to those (they
     * become the To), so one bad address never stops the others. The audit row is NOT touched: it keeps the real
     * recipients, the skipped ones included.
     */
    private Screened screenRecipients(EmailRequest request) {
        int[] skipped = { 0 };
        List<String> to = validOnly("To", request.getTo(), request, skipped);
        List<String> cc = validOnly("CC", request.getCc(), request, skipped);
        List<String> bcc = validOnly("BCC", request.getBcc(), request, skipped);
        if (to.isEmpty() && request.getTo() != null && !request.getTo().isEmpty() && !cc.isEmpty()) {
            log.info("[EMAIL-RECIPIENT] template={} ref={}/{}: no valid To address remains, so the valid CC address(es) "
                    + "receive it as To", request.getTemplateCode(), request.getReferenceType(), request.getReferenceId());
            to = cc;
            cc = List.of();
        }
        return new Screened(to, cc, bcc, skipped[0]);
    }

    private List<String> validOnly(String field, List<String> addresses, EmailRequest request, int[] skipped) {
        List<String> valid = new ArrayList<>();
        if (addresses == null) {
            return valid;
        }
        for (String address : addresses) {
            String why = invalidReason(address);
            if (why == null) {
                valid.add(address.trim());
            } else {
                skipped[0]++;
                log.info("[EMAIL-RECIPIENT] skipped invalid {} address '{}' (template={} ref={}/{}): {}", field,
                        address, request.getTemplateCode(), request.getReferenceType(), request.getReferenceId(), why);
                if (reportable(request)) {
                    fault(new MailFault(MailFault.Type.INVALID_RECIPIENT, request.getTemplateCode(),
                            request.getReferenceType(), request.getReferenceId(), field + ": " + why, address));
                }
            }
        }
        return valid;
    }

    /** Null when {@code address} is a valid mail address, else the reason in words. */
    private static String invalidReason(String address) {
        if (address == null || address.isBlank()) {
            return "empty address";
        }
        if (WorkflowMailRules.isValidEmail(address)) {
            return null;
        }
        return address.indexOf('@') < 0
                ? "no '@' - it looks like a username, not an email address"
                : "not in the form name@domain.tld";
    }

    /** Nothing valid to send to: record FAILED "no valid recipient", never call SMTP, never retry (it cannot succeed). */
    private boolean failNoValidRecipient(EmailRequest request, EmailLog emailLog) {
        log.warn("[EMAIL-RECIPIENT] {} - NOT sent: template={} ref={}/{} to={} cc={} subject='{}'", NO_VALID_RECIPIENT,
                request.getTemplateCode(), request.getReferenceType(), request.getReferenceId(), request.getTo(),
                request.getCc(), request.getSubject());
        if (emailLog != null) {
            emailLog.setRetryCount(RETRY_LIMIT_REACHED);
        }
        updateEmailLogAsFailed(emailLog, NO_VALID_RECIPIENT);
        return false;
    }

    /**
     * SMTP socket timeouts. JavaMail's defaults are INFINITE, so an unreachable/blackholed relay would
     * hang the calling request thread (inside its business transaction) indefinitely. putIfAbsent:
     * an explicit spring.mail.properties.mail.smtp.* value in the deployed config still wins.
     * Also logs the effective relay once at startup, because the deployed mail config lives outside
     * the repo (/opt/procurezone/application-prod.yml) and was otherwise invisible, and the state of
     * the recipient redirect (WARN, so it is always visible in app.log).
     */
    @PostConstruct
    void applySmtpTimeoutDefaults() {
        logRedirectPolicyAtStartup();
        logBaseUrlAtStartup();
        if (mailSender instanceof JavaMailSenderImpl impl) {
            Properties props = impl.getJavaMailProperties();
            props.putIfAbsent("mail.smtp.connectiontimeout", "5000");
            props.putIfAbsent("mail.smtp.timeout", "10000");
            props.putIfAbsent("mail.smtp.writetimeout", "10000");
            log.info("Email sender: host={} port={} from={} connectTimeout={}ms readTimeout={}ms writeTimeout={}ms",
                    impl.getHost(), impl.getPort(), fromAddress,
                    props.get("mail.smtp.connectiontimeout"), props.get("mail.smtp.timeout"),
                    props.get("mail.smtp.writetimeout"));
        }
    }

    /** Redirect is ON unless the value is literally "false" (case/space-insensitive). Anything else = ON. */
    static boolean isRedirectEnabled(String raw) {
        return raw == null || !"false".equalsIgnoreCase(raw.trim());
    }

    /** Splits a comma/semicolon separated address list; blanks dropped. Never returns null. */
    static List<String> parseAddressList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split("[,;]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private void logBaseUrlAtStartup() {
        if (DocumentLinks.normalizeBaseUrl(baseUrlRaw).isPresent()) {
            log.info("[EMAIL-LINKS] Document links in mails use base URL {}", DocumentLinks.normalizeBaseUrl(baseUrlRaw).get());
        } else if (baseUrlRaw == null || baseUrlRaw.isBlank()) {
            log.warn("[EMAIL-LINKS] app.base-url / APP_BASE_URL is NOT set - indent and issue-note mails are sent "
                    + "WITHOUT a direct link. Set APP_BASE_URL (for example http://172.16.9.158) to add links.");
        } else {
            log.warn("[EMAIL-LINKS] app.base-url / APP_BASE_URL '{}' is not a valid http(s) URL - indent and "
                    + "issue-note mails are sent WITHOUT a direct link. Use a value like http://172.16.9.158.",
                    baseUrlRaw);
        }
    }

    /**
     * Adds the document link to a mail's variables: {@code ${documentLink}} (bare URL, empty if none) and
     * {@code ${linkBlock}} (button + the URL as visible text, empty if none). Done HERE, from the reference
     * every indent / issue-note mail already carries, so no workflow mail can forget its link. A variable the
     * caller already set is left alone. A mail whose template has no such placeholder is unaffected.
     */
    private Map<String, Object> withDocumentLink(Map<String, Object> variables, String referenceType,
            String referenceId) {
        Map<String, Object> merged = variables == null ? new java.util.HashMap<>() : new java.util.HashMap<>(variables);
        java.util.Optional<String> url = DocumentLinks.url(baseUrlRaw, referenceType, referenceId);
        if (url.isEmpty() && DocumentLinks.route(referenceType, referenceId).isPresent()) {
            log.debug("[EMAIL-LINKS] no base URL configured - mail {} {} carries no link", referenceType, referenceId);
        }
        merged.putIfAbsent("documentLink", url.orElse(""));
        merged.putIfAbsent("linkBlock", DocumentLinks.linkBlock(url));
        return merged;
    }

    private void logRedirectPolicyAtStartup() {
        List<String> redirectTo = parseAddressList(redirectToRaw);
        if (!isRedirectEnabled(redirectEnabledRaw)) {
            log.warn("[EMAIL-REDIRECT] DISABLED (MAIL_REDIRECT_ENABLED=false) - mail is sent to the REAL "
                    + "recipients.");
        } else if (redirectTo.isEmpty()) {
            log.warn("[EMAIL-REDIRECT] ENABLED but MAIL_REDIRECT_TO is empty - ALL outgoing mail is BLOCKED "
                    + "(fail-closed) and recorded as FAILED 'blocked by redirect policy'. Set MAIL_REDIRECT_TO "
                    + "to a test inbox to receive redirected mail.");
        } else {
            log.warn("[EMAIL-REDIRECT] ENABLED - ALL outgoing mail is redirected to {}; real To/CC/BCC are "
                    + "NOT sent (they are kept in tbl_email_log). Set MAIL_REDIRECT_ENABLED=false to send to "
                    + "real recipients.", redirectTo);
        }
    }

    /**
     * Applies the redirect policy to one request. Pure decision + one log line; never throws.
     * <ul>
     *   <li>disabled: the request's own To/CC/BCC/subject, unchanged;</li>
     *   <li>enabled + empty list: blocked (caller must not send);</li>
     *   <li>enabled + list: To = list, CC/BCC dropped, subject prefixed "[TEST -> to: x; cc: y] ".
     *       A request that had NO To stays without one, so the normal "At least one TO recipient is
     *       required" failure still fires instead of being masked by the redirect.</li>
     * </ul>
     */
    private Delivery resolveDelivery(EmailRequest request, Screened screened) {
        // Alert / canary mail goes to the internal alert address and is never redirected.
        if (request.isInternal() || !isRedirectEnabled(redirectEnabledRaw)) {
            return new Delivery(screened.to(), screened.cc(), screened.bcc(), request.getSubject(),
                    false, false);
        }
        List<String> redirectTo = parseAddressList(redirectToRaw);
        if (redirectTo.isEmpty()) {
            return new Delivery(null, null, null, request.getSubject(), false, true);
        }
        boolean hasTo = !screened.to().isEmpty();
        String realTo = hasTo ? String.join(", ", screened.to()) : "-";
        String realCc = !screened.cc().isEmpty() ? String.join(", ", screened.cc()) : "-";
        String subject = ("[TEST -> to: " + realTo + "; cc: " + realCc + "] "
                + (request.getSubject() != null ? request.getSubject() : "")).replaceAll("[\\r\\n]+", " ");
        log.info("[EMAIL-REDIRECT] template={} real to={} cc={} bcc={} -> redirected to {}",
                request.getTemplateCode(), screened.to(), screened.cc(), screened.bcc(), redirectTo);
        return new Delivery(hasTo ? redirectTo : request.getTo(), null, null, subject, true, false);
    }

    /** Fail-closed outcome: nothing is sent; the audit row (real recipients) is marked FAILED, no retries. */
    private boolean blockByRedirectPolicy(EmailRequest request, EmailLog emailLog) {
        log.warn("[EMAIL-REDIRECT] BLOCKED (redirect enabled, MAIL_REDIRECT_TO empty) - NOT sent: template={} "
                + "to={} cc={} subject='{}'", request.getTemplateCode(), request.getTo(), request.getCc(),
                request.getSubject());
        if (reportable(request)) {
            fault(MailFault.of(MailFault.Type.REDIRECT_BLOCKED, request.getTemplateCode(), request.getReferenceType(),
                    request.getReferenceId(), "redirect is ON but MAIL_REDIRECT_TO has no valid target"));
        }
        if (emailLog != null) {
            emailLog.setRetryCount(RETRY_LIMIT_REACHED);
            emailLog.setTriggeredBy(TRIGGERED_BY_REDIRECT_BLOCKED);
        }
        updateEmailLogAsFailed(emailLog,
                "blocked by redirect policy (MAIL_REDIRECT_ENABLED is on and MAIL_REDIRECT_TO is empty)");
        return false;
    }

    /**
     * Send email using template code
     */
    // NOT_SUPPORTED (was REQUIRES_NEW): the caller's business transaction is still SUSPENDED, so a
    // logging/mail failure can NEVER mark it rollback-only — same guarantee as before. But each
    // tbl_email_log write now commits on its own, so a failed audit INSERT can no longer poison the
    // email's own transaction (rollback-only → UnexpectedRollbackException after a successful send),
    // and no extra DB connection is held open during the SMTP conversation.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmailFromTemplate(String templateCode, Map<String, Object> variables,
            String toAddress) {
        return sendEmailFromTemplate(templateCode, variables,
                toAddress != null ? List.of(toAddress) : List.of(), null, null);
    }

    /**
     * Overload: a single primary recipient plus an optional CC list (workflow "route to next
     * actor, CC previous actor" model). Caller-transaction isolation is preserved (NOT_SUPPORTED).
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmailFromTemplate(String templateCode, Map<String, Object> variables,
            String toAddress, List<String> ccAddresses) {
        return sendEmailFromTemplate(templateCode, variables,
                toAddress != null ? List.of(toAddress) : List.of(), ccAddresses, null);
    }

    /**
     * Canonical template send: multiple primary recipients + optional CC list + optional
     * attachments (e.g. an indent PDF on the final-approval → Procurement mail).
     *
     * Caller-transaction isolation is preserved here too (NOT_SUPPORTED): this method resolves+renders
     * the template and delegates to {@link #sendEmail(EmailRequest)}, which owns the log row and the
     * actual send. A mail or log failure returns false and can NEVER roll back the caller's business
     * transaction. A missing template is now logged at ERROR and recorded as a FAILED tbl_email_log
     * row (it previously threw before any log row existed, so it left no trace in the DB).
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmailFromTemplate(String templateCode, Map<String, Object> variables,
            List<String> toAddresses, List<String> ccAddresses, List<EmailAttachment> attachments) {
        return sendEmailFromTemplate(templateCode, variables, toAddresses, ccAddresses, attachments, null, null);
    }

    /**
     * Package C: single primary recipient + optional CC + the DOCUMENT this mail is about
     * (referenceType e.g. "INDENT" / "ISSUE_NOTE", referenceId = the document id), so the mail traces to it.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmailFromTemplate(String templateCode, Map<String, Object> variables,
            String toAddress, List<String> ccAddresses, String referenceType, String referenceId) {
        return sendEmailFromTemplate(templateCode, variables,
                toAddress != null ? List.of(toAddress) : List.of(), ccAddresses, null, referenceType, referenceId);
    }

    /**
     * Canonical template send WITH document reference (Package C). Every workflow mail goes through here so
     * tbl_email_log.log_reference_type / log_reference_id are always set for indent and issue-note mails.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmailFromTemplate(String templateCode, Map<String, Object> variables,
            List<String> toAddresses, List<String> ccAddresses, List<EmailAttachment> attachments,
            String referenceType, String referenceId) {
        EmailTemplate template = emailTemplateRepository.findByCode(templateCode).orElse(null);
        if (template == null) {
            String error = "Email template not found: " + templateCode;
            log.error("[EMAIL] {} — email to {} (cc {}) NOT sent", error, toAddresses, ccAddresses);
            fault(MailFault.of(MailFault.Type.TEMPLATE_MISSING, templateCode, referenceType, referenceId,
                    "no email template with this code"));
            fault(MailFault.of(MailFault.Type.SEND_FAILED, templateCode, referenceType, referenceId,
                    "Email template not found"));
            persistLogSafely(EmailLog.builder()
                    .toAddress(toAddresses != null ? String.join(", ", toAddresses) : "")
                    .ccAddress(ccAddresses != null ? String.join(", ", ccAddresses) : null)
                    .subject("(not sent - template " + templateCode + " missing)")
                    .templateCode(templateCode)
                    .referenceType(referenceType)
                    .referenceId(referenceId)
                    .status("FAILED")
                    .errorMessage(error)
                    .sentDate(LocalDateTime.now())
                    .triggeredBy("SYSTEM")
                    .build());
            return false;
        }

        Map<String, Object> mailVariables = withDocumentLink(variables, referenceType, referenceId);
        String subject = replacePlaceholders(template.getSubject(), mailVariables);
        String body = replacePlaceholders(template.getBody(), mailVariables);

        EmailRequest request = EmailRequest.builder()
                .subject(subject)
                .body(body)
                .templateCode(templateCode)
                .referenceType(referenceType)
                .referenceId(referenceId)
                .isHtml(isHtmlTemplate(template))
                .build();

        if (toAddresses != null) {
            for (String to : toAddresses) {
                if (to != null && !to.isBlank()) {
                    request.addToRecipient(to.trim());
                }
            }
        }
        if (ccAddresses != null) {
            for (String cc : ccAddresses) {
                // Skip blanks and anyone already a primary recipient (avoid duplicate delivery).
                if (cc != null && !cc.isBlank()
                        && (request.getTo() == null || !request.getTo().contains(cc.trim()))) {
                    request.addCcRecipient(cc.trim());
                }
            }
        }
        if (attachments != null) {
            for (EmailAttachment att : attachments) {
                if (att != null) {
                    request.addAttachment(att);
                }
            }
        }

        return sendEmail(request);
    }

    /**
     * Send email with multiple recipients and attachments
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendEmail(EmailRequest request) {
        // Audit row first (PENDING) — but a failure to WRITE the audit row must never stop the email
        // itself. That is exactly how every workflow mail silently died: the tbl_email_log INSERT
        // threw ("Unknown column ..."), the send below was never reached, and the catch then re-ran
        // the same failing save. persistLogSafely never throws; null means "not recorded in DB".
        EmailLog emailLog = request.isLogEmail() ? persistLogSafely(createEmailLog(request)) : null;

        // Recipient redirect (default ON, fail-closed). The audit row above was built from the REAL
        // recipients and keeps them; only what goes on the wire is replaced.
        Screened screened = screenRecipients(request);
        if (request.getTo() != null && !request.getTo().isEmpty() && !screened.hasAnyValid()) {
            return failNoValidRecipient(request, emailLog);
        }
        Delivery delivery = resolveDelivery(request, screened);
        if (delivery.blocked()) {
            return blockByRedirectPolicy(request, emailLog);
        }
        if (delivery.redirected() && emailLog != null) {
            emailLog.setTriggeredBy(TRIGGERED_BY_REDIRECTED);
        }

        try {
            // Create MIME message
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

            // Set the sender. Real relays reject a from-less message; this was missing before.
            if (fromAddress != null && !fromAddress.isBlank()) {
                helper.setFrom(fromAddress);
            }

            // Set recipients
            if (delivery.to() != null && !delivery.to().isEmpty()) {
                helper.setTo(delivery.to().toArray(new String[0]));
            } else {
                throw new IllegalArgumentException("At least one TO recipient is required");
            }

            if (delivery.cc() != null && !delivery.cc().isEmpty()) {
                helper.setCc(delivery.cc().toArray(new String[0]));
            }

            if (delivery.bcc() != null && !delivery.bcc().isEmpty()) {
                helper.setBcc(delivery.bcc().toArray(new String[0]));
            }

            // Set subject and body
            helper.setSubject(delivery.subject());
            helper.setText(request.getBody(), request.isHtml());

            // Add attachments
            if (request.getAttachments() != null) {
                for (EmailAttachment attachment : request.getAttachments()) {
                    helper.addAttachment(
                            attachment.getFilename(),
                            new ByteArrayResource(attachment.getContent()),
                            attachment.getContentType());
                }
            }

            // Send email
            mailSender.send(message);

            // Update log as sent
            markSent(emailLog, request);

            log.info("Email sent successfully to: {}", delivery.to());
            return true;

        } catch (MessagingException e) {
            logSendFailure(request, "Failed to send email", e);
            smtpFault(request, e);
            updateEmailLogAsFailed(emailLog, e.getMessage());
            return false;
        } catch (Exception e) {
            logSendFailure(request, "Unexpected error sending email", e);
            smtpFault(request, e);
            updateEmailLogAsFailed(emailLog, e.getMessage());
            return false;
        }
    }

    /**
     * Replace placeholders in template with actual values
     * Supports ${variable} syntax
     */
    private String replacePlaceholders(String template, Map<String, Object> variables) {
        if (variables == null || variables.isEmpty()) {
            return template;
        }

        String result = template;
        Pattern pattern = Pattern.compile("\\$\\{([^}]+)\\}");
        Matcher matcher = pattern.matcher(template);

        while (matcher.find()) {
            String placeholder = matcher.group(0); // ${variable}
            String variableName = matcher.group(1); // variable

            Object value = variables.get(variableName);
            if (value != null) {
                result = result.replace(placeholder, value.toString());
            }
        }

        return result;
    }

    /**
     * Create email log entry from request
     */
    private EmailLog createEmailLog(EmailRequest request) {
        return EmailLog.builder()
                // "" not null: log_to is NOT NULL, so a recipient-less request must still be recordable
                // as FAILED instead of failing its own audit insert.
                .toAddress(request.getTo() != null ? String.join(", ", request.getTo()) : "")
                .ccAddress(request.getCc() != null ? String.join(", ", request.getCc()) : null)
                .bccAddress(request.getBcc() != null ? String.join(", ", request.getBcc()) : null)
                .subject(request.getSubject())
                .body(request.getBody())
                .templateCode(request.getTemplateCode())
                .referenceType(request.getReferenceType())
                .referenceId(request.getReferenceId())
                .status("PENDING")
                // log_sent_date is NOT NULL with no default (V20/V21: "Timestamp when email was
                // sent/attempted"), so the PENDING row records the attempt time; markSent overwrites it.
                .sentDate(LocalDateTime.now())
                .triggeredBy(request.isInternal() ? "SYSTEM [ALERT]" : "SYSTEM")
                .build();
    }

    /**
     * Saves a tbl_email_log row WITHOUT ever throwing. Returns the saved entity, or null if the audit
     * write failed — in which case the full email record is written to the application log file
     * (app.log) at ERROR with the stack trace, so a broken audit table can never hide an email outcome.
     */
    private EmailLog persistLogSafely(EmailLog emailLog) {
        try {
            return emailLogRepository.save(emailLog);
        } catch (Exception e) {
            log.error("[EMAIL-AUDIT] tbl_email_log write FAILED — recording here instead: status={} template={} "
                            + "to={} cc={} subject='{}' error='{}'. Cause: {}",
                    emailLog.getStatus(), emailLog.getTemplateCode(), emailLog.getToAddress(),
                    emailLog.getCcAddress(), emailLog.getSubject(), emailLog.getErrorMessage(), e.getMessage(), e);
            return null;
        }
    }

    /** Marks the audit row SENT; if DB logging is broken (row is null) records the success in app.log. */
    private void markSent(EmailLog emailLog, EmailRequest request) {
        if (emailLog != null) {
            emailLog.setStatus("SENT");
            emailLog.setSentDate(LocalDateTime.now());
            persistLogSafely(emailLog);
        } else if (request.isLogEmail()) {
            log.warn("[EMAIL-AUDIT] SENT but not recorded in tbl_email_log: template={} to={} cc={} subject='{}'",
                    request.getTemplateCode(), request.getTo(), request.getCc(), request.getSubject());
        }
    }

    /**
     * HTML if the template's is_html flag is set (how V47/V60 seed every workflow template:
     * template_type='NOTIFICATION', is_html=1) or its type is literally "HTML" (previous rule, kept).
     * Previously only the type was checked, so every workflow mail would have gone out as raw markup.
     */
    private boolean isHtmlTemplate(EmailTemplate template) {
        return Boolean.TRUE.equals(template.getIsHtml()) || "HTML".equalsIgnoreCase(template.getType());
    }

    /**
     * Retry failed emails
     */
    @Transactional
    public void retryFailedEmails() {
        var failedEmails = emailLogRepository.findFailedEmailsForRetry();

        log.info("Retrying {} failed emails", failedEmails.size());

        for (EmailLog emailLog : failedEmails) {
            try {
                EmailRequest request = EmailRequest.builder()
                        .subject(emailLog.getSubject())
                        .body(emailLog.getBody())
                        .isHtml(true)
                        .logEmail(false) // Don't create new log entry
                        .build();

                String[] toAddresses = emailLog.getToAddress().split(",\\s*");
                for (String address : toAddresses) {
                    request.addToRecipient(address.trim());
                }

                boolean sent = sendEmail(request);

                if (sent) {
                    emailLog.setStatus("SENT");
                    emailLog.setSentDate(LocalDateTime.now());
                    log.info("Successfully retried email to: {}", emailLog.getToAddress());
                } else {
                    emailLog.setRetryCount(emailLog.getRetryCount() + 1);
                }

                emailLogRepository.save(emailLog);

            } catch (Exception e) {
                log.error("Error retrying email {}: {}", emailLog.getId(), e.getMessage());
                emailLog.setRetryCount(emailLog.getRetryCount() + 1);
                emailLog.setErrorMessage(e.getMessage());
                emailLogRepository.save(emailLog);
            }
        }
    }

    // =====================================================
    // Scheduled Job Email Methods (using DTOs)
    // =====================================================

    /**
     * Send inventory reorder alert email
     */
    public boolean sendInventoryReorderAlert(InventoryAlertEmailData data) {
        Map<String, Object> variables = Map.of(
                "criticalCount", String.valueOf(data.getCriticalCount()),
                "lowStockCount", String.valueOf(data.getLowStockCount()),
                "criticalItemsTable", data.getCriticalItemsTable(),
                "lowStockItemsTable", data.getLowStockItemsTable(),
                "totalValueAtRisk", formatCurrency(data.getTotalValueAtRisk()),
                "generatedDate", formatDateTime(LocalDateTime.now()));

        List<String> recipients = data.getRecipients();
        if (recipients == null || recipients.isEmpty()) {
            recipients = List.of(PROCUREMENT_TEAM_EMAIL, INVENTORY_TEAM_EMAIL);
        }
        return sendToMultipleRecipients("INVENTORY_REORDER_ALERT", variables, recipients);
    }

    /**
     * E.1 FIX: Send PO delivery reminder email
     */
    public boolean sendPODeliveryReminder(PODeliveryReminderEmailData data) {
        Map<String, Object> variables = Map.ofEntries(
                Map.entry("upcomingCount", String.valueOf(data.getUpcomingDeliveryCount())),
                Map.entry("upcomingDeliveriesTable", data.getUpcomingDeliveriesTable() != null
                        ? data.getUpcomingDeliveriesTable()
                        : "<p>No upcoming deliveries.</p>"),
                Map.entry("overdueCount", String.valueOf(data.getOverdueCount())),
                Map.entry("overduePOsTable", data.getOverduePOsTable() != null
                        ? data.getOverduePOsTable()
                        : "<p>No overdue POs.</p>"),
                Map.entry("overdueValue", formatCurrency(data.getOverdueValue())),
                Map.entry("maxDaysOverdue", String.valueOf(data.getMaxDaysOverdue())),
                Map.entry("generatedDate", formatDateTime(LocalDateTime.now())),
                Map.entry("vendorName", data.getVendorName() != null ? data.getVendorName() : "Procurement Team"));

        List<String> recipients = data.getRecipients();
        if (recipients == null || recipients.isEmpty()) {
            recipients = List.of(PROCUREMENT_TEAM_EMAIL);
        }
        return sendToMultipleRecipients("PO_DELIVERY_REMINDER", variables, recipients);
    }

    /**
     * Send pending indent reminder to specific approver
     */
    public boolean sendPendingIndentReminder(IndentReminderEmailData data) {
        Map<String, Object> variables = Map.of(
                "approverName", data.getApproverName(),
                "pendingCount", String.valueOf(data.getPendingCount()),
                "pendingIndentsTable", data.getPendingIndentsTable(),
                "overdueCount", String.valueOf(data.getOverdueCount()),
                "overdueIndentsTable", data.getOverdueIndentsTable(),
                "totalPendingValue", formatCurrency(data.getTotalPendingValue()),
                "oldestPendingDays", String.valueOf(data.getOldestPendingDays()),
                "approvalLink", "http://procurezone.nslindia.com/indents/pending");

        return sendToSingleRecipient("PENDING_INDENT_REMINDER", variables, data.getApproverEmail());
    }

    /**
     * Send daily inventory summary email
     */
    public boolean sendDailyInventorySummary(DailySummaryEmailData data) {
        Map<String, Object> variables = Map.ofEntries(
                Map.entry("reportDate", formatDate(LocalDateTime.now())),
                Map.entry("totalMaterials", String.valueOf(data.getTotalMaterials())),
                Map.entry("totalInventoryValue", formatCurrency(data.getTotalInventoryValue())),
                Map.entry("lowStockCount", String.valueOf(data.getLowStockCount())),
                Map.entry("criticalStockCount", String.valueOf(data.getCriticalStockCount())),
                Map.entry("receiptsCount", String.valueOf(data.getReceiptsCount())),
                Map.entry("receiptsValue", formatCurrency(data.getReceiptsValue())),
                Map.entry("issuesCount", String.valueOf(data.getIssuesCount())),
                Map.entry("issuesValue", formatCurrency(data.getIssuesValue())),
                Map.entry("adjustmentsCount", String.valueOf(data.getAdjustmentsCount())),
                Map.entry("netMovement", formatCurrency(data.getNetMovement())),
                Map.entry("netMovementColor", data.getNetMovement() >= 0 ? "#5cb85c" : "#d9534f"),
                Map.entry("topMaterialsTable", data.getTopMaterialsTable()));

        List<String> recipients = data.getRecipients();
        if (recipients == null || recipients.isEmpty()) {
            recipients = List.of(INVENTORY_TEAM_EMAIL);
        }
        return sendToMultipleRecipients("DAILY_INVENTORY_SUMMARY", variables, recipients);
    }

    /**
     * Send monthly procurement analytics email
     */
    public boolean sendMonthlyProcurementAnalytics(MonthlyAnalyticsEmailData data) {
        Map<String, Object> variables = Map.ofEntries(
                Map.entry("monthYear", data.getMonthYear()),
                Map.entry("indentsCreated", String.valueOf(data.getIndentsCreated())),
                Map.entry("indentsApproved", String.valueOf(data.getIndentsApproved())),
                Map.entry("approvalRate", String.format("%.1f", data.getApprovalRate())),
                Map.entry("avgApprovalDays", String.valueOf(data.getAvgApprovalDays())),
                Map.entry("grnCount", String.valueOf(data.getGrnCount())),
                Map.entry("grnTotalValue", formatCurrency(data.getGrnTotalValue())),
                Map.entry("onTimeDeliveryRate", String.format("%.1f", data.getOnTimeDeliveryRate())),
                Map.entry("issueNoteCount", String.valueOf(data.getIssueNoteCount())),
                Map.entry("issuedTotalValue", formatCurrency(data.getIssuedTotalValue())),
                Map.entry("totalReceipts", String.valueOf(data.getTotalReceipts())),
                Map.entry("totalIssues", String.valueOf(data.getTotalIssues())),
                Map.entry("netChange", String.valueOf(data.getNetChange())),
                Map.entry("trendsSection", data.getTrendsSection() != null ? data.getTrendsSection() : ""));

        List<String> recipients = data.getRecipients();
        if (recipients == null || recipients.isEmpty()) {
            recipients = List.of(ADMIN_EMAIL, PROCUREMENT_TEAM_EMAIL);
        }
        return sendToMultipleRecipients("MONTHLY_PROCUREMENT_ANALYTICS", variables, recipients);
    }

    /**
     * Send data cleanup summary email
     */
    public boolean sendDataCleanupSummary(DataCleanupEmailData data) {
        Map<String, Object> variables = Map.of(
                "cleanupDate", formatDateTime(LocalDateTime.now()),
                "archivedTransactionCount", String.valueOf(data.getArchivedTransactionCount()),
                "expiredTokenCount", String.valueOf(data.getExpiredTokenCount()),
                "purgedLogCount", String.valueOf(data.getPurgedLogCount()),
                "spaceReclaimed", String.format("%.2f", data.getSpaceReclaimed()),
                "statusColor", "SUCCESS".equals(data.getCleanupStatus()) ? "#5cb85c" : "#d9534f",
                "cleanupStatus", data.getCleanupStatus(),
                "errorSection", data.getErrorSection() != null ? data.getErrorSection() : "");

        return sendToSingleRecipient("DATA_CLEANUP_SUMMARY", variables, ADMIN_EMAIL);
    }

    /**
     * E.2 FIX: Send inventory reconciliation report email
     */
    public boolean sendInventoryReconciliationReport(InventoryReconciliationEmailData data) {
        Map<String, Object> variables = Map.ofEntries(
                Map.entry("reportPeriod",
                        data.getReportPeriod() != null ? data.getReportPeriod() : formatDate(LocalDateTime.now())),
                Map.entry("totalMaterialsChecked", String.valueOf(data.getTotalMaterialsChecked())),
                Map.entry("discrepancyCount", String.valueOf(data.getDiscrepancyCount())),
                Map.entry("discrepanciesTable", data.getDiscrepanciesTable() != null
                        ? data.getDiscrepanciesTable()
                        : "<p>No discrepancies found.</p>"),
                Map.entry("totalQuantityVariance", String.format("%.3f", data.getTotalQuantityVariance())),
                Map.entry("totalValueVariance", formatCurrency(data.getTotalValueVariance())),
                Map.entry("negativeBalanceCount", String.valueOf(data.getNegativeBalanceCount())),
                Map.entry("negativeBalanceTable", data.getNegativeBalanceTable() != null
                        ? data.getNegativeBalanceTable()
                        : "<p>No negative balances.</p>"),
                Map.entry("orphanedTransactionCount", String.valueOf(data.getOrphanedTransactionCount())),
                Map.entry("statusColor", "PASS".equals(data.getReconciliationStatus()) ? "#5cb85c" : "#d9534f"),
                Map.entry("reconciliationStatus",
                        data.getReconciliationStatus() != null ? data.getReconciliationStatus() : "UNKNOWN"),
                Map.entry("errorSection", data.getErrorSection() != null ? data.getErrorSection() : ""),
                Map.entry("generatedDate", formatDateTime(LocalDateTime.now())));

        List<String> recipients = data.getRecipients();
        if (recipients == null || recipients.isEmpty()) {
            recipients = List.of(INVENTORY_TEAM_EMAIL, ADMIN_EMAIL);
        }
        return sendToMultipleRecipients("INVENTORY_RECONCILIATION_REPORT", variables, recipients);
    }

    // =====================================================
    // Helper Methods
    // =====================================================

    /**
     * Send email to multiple recipients using template
     */
    private boolean sendToMultipleRecipients(String templateCode, Map<String, Object> variables,
            List<String> recipients) {

        EmailTemplate template = emailTemplateRepository.findByCode(templateCode)
                .orElse(null);

        if (template == null) {
            log.warn("Email template not found: {}. Skipping email.", templateCode);
            return false;
        }

        String subject = replacePlaceholders(template.getSubject(), variables);
        String body = replacePlaceholders(template.getBody(), variables);

        EmailRequest request = EmailRequest.builder()
                .subject(subject)
                .body(body)
                .templateCode(templateCode)
                .isHtml(isHtmlTemplate(template))
                .build();

        for (String recipient : recipients) {
            request.addToRecipient(recipient);
        }

        return sendEmailInternal(request);
    }

    /**
     * Send email to single recipient using template
     */
    private boolean sendToSingleRecipient(String templateCode, Map<String, Object> variables,
            String recipient) {
        return sendToMultipleRecipients(templateCode, variables, List.of(recipient));
    }

    /**
     * Internal email sending without transactional annotation to avoid
     * self-invocation issues
     */
    private boolean sendEmailInternal(EmailRequest request) {
        // Same rule as sendEmail: a failed audit write must never block the send.
        EmailLog emailLog = request.isLogEmail() ? persistLogSafely(createEmailLog(request)) : null;

        // Recipient redirect — same policy as sendEmail (default ON, fail-closed; audit row keeps the
        // real recipients).
        Screened screened = screenRecipients(request);
        if (request.getTo() != null && !request.getTo().isEmpty() && !screened.hasAnyValid()) {
            return failNoValidRecipient(request, emailLog);
        }
        Delivery delivery = resolveDelivery(request, screened);
        if (delivery.blocked()) {
            return blockByRedirectPolicy(request, emailLog);
        }
        if (delivery.redirected() && emailLog != null) {
            emailLog.setTriggeredBy(TRIGGERED_BY_REDIRECTED);
        }

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

            if (fromAddress != null && !fromAddress.isBlank()) {
                helper.setFrom(fromAddress);
            }

            if (delivery.to() != null && !delivery.to().isEmpty()) {
                helper.setTo(delivery.to().toArray(new String[0]));
            } else {
                throw new IllegalArgumentException("At least one TO recipient is required");
            }

            if (delivery.cc() != null && !delivery.cc().isEmpty()) {
                helper.setCc(delivery.cc().toArray(new String[0]));
            }

            if (delivery.bcc() != null && !delivery.bcc().isEmpty()) {
                helper.setBcc(delivery.bcc().toArray(new String[0]));
            }

            helper.setSubject(delivery.subject());
            helper.setText(request.getBody(), request.isHtml());

            if (request.getAttachments() != null) {
                for (EmailAttachment attachment : request.getAttachments()) {
                    helper.addAttachment(attachment.getFilename(),
                            new ByteArrayResource(attachment.getContent()),
                            attachment.getContentType());
                }
            }

            mailSender.send(message);

            markSent(emailLog, request);

            log.info("Email sent successfully to: {}", delivery.to());
            return true;

        } catch (MessagingException e) {
            logSendFailure(request, "Failed to send email", e);
            smtpFault(request, e);
            updateEmailLogAsFailed(emailLog, e.getMessage());
            return false;
        } catch (Exception e) {
            logSendFailure(request, "Unexpected error sending email", e);
            smtpFault(request, e);
            updateEmailLogAsFailed(emailLog, e.getMessage());
            return false;
        }
    }

    /**
     * The failure line, at ERROR as before. An alert / canary mail logs only a WARN here: the alerting writes the
     * single ERROR line for an alert it could not send, so one outage never produces two.
     */
    private void logSendFailure(EmailRequest request, String what, Exception e) {
        if (request.isInternal()) {
            log.warn("{} [template={} subject='{}']: {}", what, request.getTemplateCode(), request.getSubject(),
                    shortReason(e.getMessage()));
            return;
        }
        log.error("{} [template={} to={} cc={} subject='{}']: {}", what, request.getTemplateCode(), request.getTo(),
                request.getCc(), request.getSubject(), e.getMessage(), e);
    }

    /**
     * Template send for the INTERNAL canary mail (internal address, redirect bypassed, no fault alerts).
     * A missing template returns false and is NOT reported here (loop guard): the canary job reports it.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean sendInternalFromTemplate(String templateCode, Map<String, Object> variables, String toAddress) {
        EmailTemplate template = emailTemplateRepository.findByCode(templateCode).orElse(null);
        if (template == null) {
            log.warn("[MAIL-ALERT] internal template {} not found", templateCode);
            return false;
        }
        EmailRequest request = EmailRequest.builder()
                .subject(replacePlaceholders(template.getSubject(), variables))
                .body(replacePlaceholders(template.getBody(), variables))
                .templateCode(templateCode)
                .isHtml(isHtmlTemplate(template))
                .internal(true)
                .build();
        request.addToRecipient(toAddress);
        return sendEmail(request);
    }

    /** Marks the audit row FAILED. Never throws (the failure itself is already logged by the caller). */
    private void updateEmailLogAsFailed(EmailLog emailLog, String errorMessage) {
        if (emailLog != null) {
            emailLog.setStatus("FAILED");
            emailLog.setErrorMessage(errorMessage);
            persistLogSafely(emailLog);
            if (!MailFault.isInternalTemplate(emailLog.getTemplateCode())
                    && !"SYSTEM [ALERT]".equals(emailLog.getTriggeredBy())) {
                fault(MailFault.of(MailFault.Type.SEND_FAILED, emailLog.getTemplateCode(), emailLog.getReferenceType(),
                        emailLog.getReferenceId(), shortReason(errorMessage)));
            }
        }
    }

    /**
     * Build HTML table from list of items
     */
    public String buildHtmlTable(List<String> headers, List<List<String>> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("<table border=\"1\" cellpadding=\"8\" style=\"border-collapse: collapse;\">");

        // Header row
        sb.append("<tr style=\"background-color: #f5f5f5;\">");
        for (String header : headers) {
            sb.append("<th>").append(header).append("</th>");
        }
        sb.append("</tr>");

        // Data rows
        for (List<String> row : rows) {
            sb.append("<tr>");
            for (String cell : row) {
                sb.append("<td>").append(cell != null ? cell : "-").append("</td>");
            }
            sb.append("</tr>");
        }

        sb.append("</table>");
        return sb.toString();
    }

    private String formatCurrency(double amount) {
        return String.format("%,.2f", amount);
    }

    private String formatDate(LocalDateTime dateTime) {
        return dateTime.format(DateTimeFormatter.ofPattern("dd-MMM-yyyy"));
    }

    private String formatDateTime(LocalDateTime dateTime) {
        return dateTime.format(DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss"));
    }
}
