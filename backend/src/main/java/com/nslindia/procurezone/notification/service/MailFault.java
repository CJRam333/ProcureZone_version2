package com.nslindia.procurezone.notification.service;

/**
 * A mail fault, reported by {@link EmailService} (and the schedulers) to the mail-health alerting
 * ({@link MailHealthAlertService}). Plain data: the sender never decides whether, when or to whom an alert goes.
 *
 * @param type          what kind of fault
 * @param template      the mail template code, or null (jobs, startup)
 * @param referenceType the document type the mail was about ("INDENT" / "ISSUE_NOTE"), or null
 * @param referenceId   the document id, or null
 * @param reason        a SHORT reason; never a recipient list. The alerting scrubs anything address-like before use.
 * @param address       ONLY for {@link Type#INVALID_RECIPIENT}: the rejected address, used to look up the employee
 *                      number and then dropped. It is never put into an alert.
 */
public record MailFault(Type type, String template, String referenceType, String referenceId, String reason,
        String address) {

    /** The fault kinds that raise an alert (items 2a-2h of the mail-health spec). */
    public enum Type {
        /** a. a tbl_email_log row became FAILED (any template) */
        SEND_FAILED("Mail send FAILED"),
        /** b. a recipient address was skipped as invalid */
        INVALID_RECIPIENT("Invalid recipient skipped"),
        /** c. the fail-closed redirect blocked a mail (no valid redirect target) */
        REDIRECT_BLOCKED("Mail blocked: no valid redirect target"),
        /** d. an SMTP exception (connect, timeout, authentication, relay rejection) */
        SMTP_ERROR("SMTP error"),
        /** e. the template for a send does not exist */
        TEMPLATE_MISSING("Email template missing"),
        /** f. APP_BASE_URL is not set (mails go out without a link) */
        BASE_URL_MISSING("APP_BASE_URL missing"),
        /** g. a scheduled job (or the canary) failed */
        JOB_ERROR("Scheduled job error"),
        /** h. the application started */
        STARTUP("ProcureZone started");

        private final String title;

        Type(String title) {
            this.title = title;
        }

        public String title() {
            return title;
        }
    }

    public static MailFault of(Type type, String template, String referenceType, String referenceId, String reason) {
        return new MailFault(type, template, referenceType, referenceId, reason, null);
    }

    /** Template codes of mails the alerting itself sends: they must never raise an alert (loop guard). */
    public static boolean isInternalTemplate(String templateCode) {
        return MailHealthAlertService.TEMPLATE_ALERT.equals(templateCode)
                || MailHealthAlertService.TEMPLATE_CANARY.equals(templateCode);
    }
}
