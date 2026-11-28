package com.nslindia.procurezone.notification.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.service.MailFault.Type;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Mail alerts and the daily canary (mail-health feature).
 *
 * <p><b>What it does.</b> Sends one mail to {@code MAIL_ALERT_TO} (setting {@code app.mail.alert.to}) for each mail
 * fault {@link EmailService} (and the schedulers) report, once a day sends the canary (template MAIL_CANARY), and on
 * every start sends a startup notice. Empty {@code MAIL_ALERT_TO}: alerting is OFF, one WARN at startup, nothing sent.
 *
 * <p><b>Rules.</b>
 * <ul>
 *   <li>Subject starts with "[ProcureZone ALERT]". The body names the fault type, time, template, reference and a short
 *       reason: no employee names, no recipient lists, never an address (an invalid recipient is identified by employee
 *       number only).</li>
 *   <li>The first occurrence of a distinct fault (type + template + reason) is sent at once. Repeats within the hour are
 *       counted and sent as ONE summary when the hour is over.</li>
 *   <li>At most {@value #MAX_ALERTS_PER_HOUR} alert mails per clock hour; then one "alert cap reached" mail and silence until
 *       the next hour. Every suppressed alert is logged at INFO.</li>
 *   <li>Alert mails go to an internal address, so they bypass the recipient redirect ({@link EmailRequest#isInternal()}).</li>
 *   <li><b>Loop guard:</b> an alert or canary mail never raises an alert itself. If an alert cannot be sent (relay down) ONE
 *       ERROR line is written and nothing is retried; further alerts are not attempted for a cool-down so one outage is one
 *       ERROR line, not one per fault.</li>
 *   <li>Alerts are sent from a single background thread: a slow or dead relay can never delay a business action or a job.
 *       Any failure in here is swallowed after being logged.</li>
 * </ul>
 */
@Service
public class MailHealthAlertService {

    private static final Logger log = LoggerFactory.getLogger(MailHealthAlertService.class);

    /** Template code recorded on alert mails in tbl_email_log (built in code, no template row needed). */
    public static final String TEMPLATE_ALERT = "MAIL_ALERT";
    /** Template code of the daily canary (V64 inserts the template row). */
    public static final String TEMPLATE_CANARY = "MAIL_CANARY";
    public static final String SUBJECT_PREFIX = "[ProcureZone ALERT]";

    static final int MAX_ALERTS_PER_HOUR = 20;
    static final Duration DEDUPE_WINDOW = Duration.ofHours(1);
    /** After an alert could not be sent, alerts are not attempted for this long (one outage = one ERROR line). */
    static final Duration RELAY_DOWN_COOLDOWN = Duration.ofMinutes(15);
    private static final int MAX_SUBJECT = 190;                 // tbl_email_log.log_subject is varchar(200)
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final EmailService emailService;
    private final EmailLogRepository emailLogRepository;
    private final EmployeeRepository employeeRepository;
    private final Clock clock;
    private final Executor executor;
    private final String alertToRaw;

    private volatile boolean enabled;
    private String alertTo;

    // ---- dedupe / cap state (guarded by `lock`) ----
    private final Object lock = new Object();
    private final Map<String, Occurrence> occurrences = new LinkedHashMap<>();
    private long currentHour = Long.MIN_VALUE;
    private int sentThisHour;
    private boolean capNoticeSent;
    private Instant relayDownSince;

    private static final class Occurrence {
        final Instant firstAt;
        final MailFault fault;
        final String reason;
        int suppressed;

        Occurrence(Instant firstAt, MailFault fault, String reason) {
            this.firstAt = firstAt;
            this.fault = fault;
            this.reason = reason;
        }
    }

    @Autowired
    public MailHealthAlertService(EmailService emailService, EmailLogRepository emailLogRepository,
            EmployeeRepository employeeRepository,
            @Value("${app.mail.alert.to:${MAIL_ALERT_TO:}}") String alertTo) {
        this(emailService, emailLogRepository, employeeRepository, alertTo, Clock.systemDefaultZone(), backgroundExecutor());
    }

    /** For tests: injectable clock and executor (a direct executor makes everything synchronous). */
    MailHealthAlertService(EmailService emailService, EmailLogRepository emailLogRepository,
            EmployeeRepository employeeRepository, String alertTo, Clock clock, Executor executor) {
        this.emailService = emailService;
        this.emailLogRepository = emailLogRepository;
        this.employeeRepository = employeeRepository;
        this.alertToRaw = alertTo;
        this.clock = clock;
        this.executor = executor;
        configure();
    }

    private static Executor backgroundExecutor() {
        ThreadPoolExecutor ex = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(200),
                r -> {
                    Thread t = new Thread(r, "mail-alerts");
                    t.setDaemon(true);
                    return t;
                }, (r, e) -> log.info("[MAIL-ALERT] alert queue full, alert dropped"));
        return ex;
    }

    // ------------------------------------------------------------------------------------------ startup

    private void configure() {
        String raw = alertToRaw == null ? "" : alertToRaw.trim();
        if (raw.isEmpty()) {
            enabled = false;
        } else if (!WorkflowMailRules.isValidEmail(raw)) {
            enabled = false;
            log.warn("[MAIL-ALERT] MAIL_ALERT_TO is not a valid email address - mail alerts and the daily canary are OFF.");
            return;
        } else {
            enabled = true;
            alertTo = raw;
        }
    }

    @PostConstruct
    void init() {
        if (!enabled) {
            if (alertToRaw == null || alertToRaw.isBlank()) {
                log.warn("[MAIL-ALERT] MAIL_ALERT_TO is empty - mail alerts and the daily canary are OFF. Set "
                        + "MAIL_ALERT_TO (app.mail.alert.to) to an internal address to turn them on.");
            }
            return;
        }
        emailService.setFaultListener(this::raise);
        attachJobErrorAppender();
        log.info("[MAIL-ALERT] mail alerts ON (alert address configured, not shown); the daily canary runs at "
                + "app.mail.canary.cron (default 0 0 7 * * *, 07:00 server time)");
    }

    @PreDestroy
    void shutdown() {
        emailService.setFaultListener(null);
        if (executor instanceof ThreadPoolExecutor tpe) {
            tpe.shutdownNow();
        }
    }

    /** Startup notice (h) and the APP_BASE_URL check (f): once per start. */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) {
            return;
        }
        if (!emailService.baseUrlConfigured()) {
            raise(MailFault.of(Type.BASE_URL_MISSING, null, null, null,
                    "APP_BASE_URL is not set or not a valid http(s) URL: indent and issue-note mails go out without a link"));
        }
        raise(MailFault.of(Type.STARTUP, null, null, null,
                "ProcureZone started; mail sender " + emailService.senderHost() + "; redirect "
                        + emailService.redirectStateText()));
    }

    public boolean isEnabled() {
        return enabled;
    }

    // ------------------------------------------------------------------------------------------ raising

    /** Entry point for every fault. Never throws and never blocks the caller: the work runs on the alert thread. */
    public void raise(MailFault fault) {
        if (!enabled || fault == null) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    process(fault);
                } catch (Throwable t) {
                    log.warn("[MAIL-ALERT] alert handling failed (ignored): {}", t.toString());
                }
            });
        } catch (Throwable t) {
            log.warn("[MAIL-ALERT] alert could not be queued (ignored): {}", t.toString());
        }
    }

    private void process(MailFault fault) {
        String reason = reasonFor(fault);
        String key = fault.type() + "|" + nullToDash(fault.template()) + "|" + reason;
        Instant now = clock.instant();
        synchronized (lock) {
            flushExpiredLocked(now);
            Occurrence existing = occurrences.get(key);
            if (existing != null) {
                existing.suppressed++;
                log.info("[MAIL-ALERT] repeat counted, not sent now (summary at the end of the hour): {} {} - {}",
                        fault.type(), nullToDash(fault.template()), reason);
                return;
            }
            occurrences.put(key, new Occurrence(now, fault, reason));
            sendLocked(now, subjectFor(fault, null), bodyFor(fault, reason, 0, now), fault.type() + " " + nullToDash(fault.template()));
        }
    }

    /** The reason text for an alert: short, scrubbed of anything address-like; the employee number for b. */
    private String reasonFor(MailFault fault) {
        String reason = scrub(fault.reason());
        if (fault.type() == Type.INVALID_RECIPIENT) {
            return reason + "; " + employeeNumberOf(fault.address());
        }
        return reason;
    }

    private String employeeNumberOf(String address) {
        if (address == null || address.isBlank()) {
            return "employee number unknown (empty address)";
        }
        try {
            Optional<Employee> e = employeeRepository.findByEmail(address.trim());
            return e.map(emp -> "employee number " + emp.getEmployeeNumber()).orElse("employee number not found");
        } catch (Exception ex) {
            return "employee number not found";
        }
    }

    // ------------------------------------------------------------------------------------------ hourly summary

    /** Sends one summary per distinct fault that repeated during its hour. Runs every minute and before each alert. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void flushSummaries() {
        if (!enabled) {
            return;
        }
        try {
            synchronized (lock) {
                flushExpiredLocked(clock.instant());
            }
        } catch (Throwable t) {
            log.warn("[MAIL-ALERT] summary flush failed (ignored): {}", t.toString());
        }
    }

    private void flushExpiredLocked(Instant now) {
        var it = occurrences.entrySet().iterator();
        while (it.hasNext()) {
            Occurrence o = it.next().getValue();
            if (now.isBefore(o.firstAt.plus(DEDUPE_WINDOW))) {
                continue;
            }
            it.remove();
            if (o.suppressed > 0) {
                sendLocked(now, subjectFor(o.fault, o.suppressed), bodyFor(o.fault, o.reason, o.suppressed, now),
                        "summary " + o.fault.type() + " " + nullToDash(o.fault.template()));
            }
        }
    }

    // ------------------------------------------------------------------------------------------ cap + send

    private void sendLocked(Instant now, String subject, String html, String what) {
        long hour = now.getEpochSecond() / 3600;
        if (hour != currentHour) {
            currentHour = hour;
            sentThisHour = 0;
            capNoticeSent = false;
        }
        if (relayDownSince != null && now.isBefore(relayDownSince.plus(RELAY_DOWN_COOLDOWN))) {
            log.info("[MAIL-ALERT] not sent (an alert could not be sent a moment ago, the mail relay looks down): {}", what);
            return;
        }
        if (sentThisHour >= MAX_ALERTS_PER_HOUR) {
            if (!capNoticeSent) {
                capNoticeSent = true;
                log.info("[MAIL-ALERT] hourly cap of {} alerts reached: {} suppressed; sending the cap notice", MAX_ALERTS_PER_HOUR, what);
                deliver(now, SUBJECT_PREFIX + " alert cap reached",
                        simpleBody("Alert cap reached",
                                "More than " + MAX_ALERTS_PER_HOUR + " alert mails were due this hour. Further alerts are "
                                        + "suppressed until the next hour and are written to app.log at INFO.", now));
            } else {
                log.info("[MAIL-ALERT] suppressed (hourly cap): {}", what);
            }
            return;
        }
        sentThisHour++;
        deliver(now, subject, html);
    }

    /** One attempt, no retry. A failure writes ONE error line and starts the cool-down. */
    private void deliver(Instant now, String subject, String html) {
        EmailRequest request = EmailRequest.builder()
                .subject(trim(subject))
                .body(html)
                .templateCode(TEMPLATE_ALERT)
                .isHtml(true)
                .internal(true)
                .build();
        request.addToRecipient(alertTo);
        boolean ok;
        try {
            ok = emailService.sendEmail(request);
        } catch (Throwable t) {
            ok = false;
        }
        if (!ok) {
            relayDownSince = now;
            log.error("[MAIL-ALERT] an alert mail could not be sent (mail relay problem); it is NOT retried and further "
                    + "alerts are paused for {} minutes. Subject: {}", RELAY_DOWN_COOLDOWN.toMinutes(), scrub(subject));
        } else {
            relayDownSince = null;
        }
    }

    // ------------------------------------------------------------------------------------------ canary

    /** The daily canary (g covers its failure). Cron: app.mail.canary.cron, default 07:00 server time. */
    @Scheduled(cron = "${app.mail.canary.cron:0 0 7 * * *}")
    public void dailyCanary() {
        sendCanary();
    }

    /** Sends the canary now; also used by the test. Never throws; a failure is raised as a scheduled-job alert. */
    public boolean sendCanary() {
        if (!enabled) {
            log.debug("[MAIL-ALERT] canary skipped: alerting is off");
            return false;
        }
        try {
            LocalDate today = LocalDate.now(clock);
            LocalDate yesterday = today.minusDays(1);
            Map<String, Object> vars = new HashMap<>();
            vars.put("date", today.toString());
            vars.put("yesterday", yesterday.toString());
            vars.put("redirectState", emailService.redirectStateText());
            vars.put("countsTable", countsTable(yesterday));
            vars.put("generatedAt", LocalDateTime.now(clock).format(TIME));
            boolean ok = emailService.sendInternalFromTemplate(TEMPLATE_CANARY, vars, alertTo);
            if (!ok) {
                raise(MailFault.of(Type.JOB_ERROR, TEMPLATE_CANARY, null, null,
                        "the daily canary mail could not be sent (template missing or mail relay problem)"));
            }
            return ok;
        } catch (Throwable t) {
            raise(MailFault.of(Type.JOB_ERROR, TEMPLATE_CANARY, null, null, "the daily canary failed: " + t));
            return false;
        }
    }

    private String countsTable(LocalDate day) {
        List<Object[]> rows = emailLogRepository.countByTemplateAndStatus(day.atStartOfDay(), day.plusDays(1).atStartOfDay());
        Map<String, long[]> byTemplate = new LinkedHashMap<>();
        long sent = 0, failed = 0;
        for (Object[] r : rows) {
            String template = r[0] == null ? "(none)" : String.valueOf(r[0]);
            String status = String.valueOf(r[1]);
            long n = ((Number) r[2]).longValue();
            long[] c = byTemplate.computeIfAbsent(template, k -> new long[2]);
            if ("SENT".equals(status)) {
                c[0] += n;
                sent += n;
            } else if ("FAILED".equals(status)) {
                c[1] += n;
                failed += n;
            }
        }
        StringBuilder sb = new StringBuilder("<table style=\"border-collapse:collapse\">")
                .append("<tr><th style=\"border:1px solid #ddd;padding:6px;text-align:left\">Template</th>")
                .append("<th style=\"border:1px solid #ddd;padding:6px\">SENT</th>")
                .append("<th style=\"border:1px solid #ddd;padding:6px\">FAILED</th></tr>");
        for (var e : byTemplate.entrySet()) {
            sb.append("<tr><td style=\"border:1px solid #ddd;padding:6px\">").append(html(e.getKey())).append("</td>")
                    .append("<td style=\"border:1px solid #ddd;padding:6px;text-align:right\">").append(e.getValue()[0]).append("</td>")
                    .append("<td style=\"border:1px solid #ddd;padding:6px;text-align:right\">").append(e.getValue()[1]).append("</td></tr>");
        }
        if (byTemplate.isEmpty()) {
            sb.append("<tr><td colspan=\"3\" style=\"border:1px solid #ddd;padding:6px\">no mail rows yesterday</td></tr>");
        }
        sb.append("<tr><td style=\"border:1px solid #ddd;padding:6px\"><strong>Total</strong></td>")
                .append("<td style=\"border:1px solid #ddd;padding:6px;text-align:right\"><strong>").append(sent).append("</strong></td>")
                .append("<td style=\"border:1px solid #ddd;padding:6px;text-align:right\"><strong>").append(failed).append("</strong></td></tr></table>");
        return sb.toString();
    }

    // ------------------------------------------------------------------------------------------ job errors (g)

    /**
     * Scheduled jobs mostly catch their own exceptions and only log them (PendingIndentReminderJob does), so a thrown
     * exception is not the only signal. This appender turns any ERROR logged by a scheduler / job class, and Quartz's own
     * "job threw an exception" line, into a scheduled-job alert without editing every job. Alert code never logs into
     * these loggers, so it cannot feed itself.
     */
    private void attachJobErrorAppender() {
        try {
            var factory = LoggerFactory.getILoggerFactory();
            if (!(factory instanceof ch.qos.logback.classic.LoggerContext ctx)) {
                log.warn("[MAIL-ALERT] logback is not in use: scheduled-job errors will not raise alerts");
                return;
            }
            JobErrorAppender appender = new JobErrorAppender(this);
            appender.setContext(ctx);
            appender.setName("mail-health-job-errors");
            appender.start();
            for (String name : List.of("com.nslindia.procurezone.scheduler", "com.nslindia.procurezone.sap.scheduler",
                    "org.quartz.core.ErrorLogger")) {
                ctx.getLogger(name).addAppender(appender);
            }
        } catch (Throwable t) {
            log.warn("[MAIL-ALERT] could not attach the scheduled-job error hook: {}", t.toString());
        }
    }

    static final class JobErrorAppender extends AppenderBase<ILoggingEvent> {
        private final MailHealthAlertService service;

        JobErrorAppender(MailHealthAlertService service) {
            this.service = service;
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (!event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.ERROR)) {
                return;
            }
            String logger = event.getLoggerName();
            String job = logger.substring(logger.lastIndexOf('.') + 1);
            String reason = event.getThrowableProxy() != null
                    ? event.getThrowableProxy().getClassName() + ": " + event.getThrowableProxy().getMessage()
                    : event.getFormattedMessage();
            service.raise(new MailFault(Type.JOB_ERROR, null, "JOB", job, event.getFormattedMessage() + " | " + reason, null));
        }
    }

    // ------------------------------------------------------------------------------------------ rendering

    private String subjectFor(MailFault f, Integer repeats) {
        String base = SUBJECT_PREFIX + " " + f.type().title();
        if (f.template() != null && f.type() != Type.STARTUP) {
            base += ": " + f.template();
        } else if (f.type() == Type.JOB_ERROR && f.referenceId() != null) {
            base += ": " + f.referenceId();
        }
        return repeats == null ? base : base + " (" + repeats + " more in the last hour)";
    }

    private String bodyFor(MailFault f, String reason, int repeats, Instant now) {
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Fault type", f.type().title());
        rows.put("Time", LocalDateTime.ofInstant(now, clock.getZone()).format(TIME));
        rows.put("Template", nullToDash(f.template()));
        rows.put("Reference", f.referenceType() == null ? "-" : f.referenceType() + (f.referenceId() == null ? "" : " " + f.referenceId()));
        rows.put("Reason", reason);
        if (repeats > 0) {
            rows.put("Repeats", repeats + " more time(s) in the last hour (this is the hourly summary)");
        }
        return table("ProcureZone mail alert", rows);
    }

    private String simpleBody(String title, String text, Instant now) {
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Fault type", title);
        rows.put("Time", LocalDateTime.ofInstant(now, clock.getZone()).format(TIME));
        rows.put("Reason", text);
        return table("ProcureZone mail alert", rows);
    }

    private static String table(String heading, Map<String, String> rows) {
        StringBuilder sb = new StringBuilder("<html><body style=\"font-family:Arial,sans-serif;color:#333\"><h3>")
                .append(html(heading)).append("</h3><table style=\"border-collapse:collapse\">");
        rows.forEach((k, v) -> sb.append("<tr><td style=\"border:1px solid #ddd;padding:6px\"><strong>").append(html(k))
                .append("</strong></td><td style=\"border:1px solid #ddd;padding:6px\">").append(html(v)).append("</td></tr>"));
        return sb.append("</table></body></html>").toString();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static final java.util.regex.Pattern ADDRESS_LIKE = java.util.regex.Pattern.compile("[^\\s<>\",;]+@[^\\s<>\",;]+");

    /** Removes anything address-like and shortens: an alert never carries a recipient address. */
    static String scrub(String text) {
        if (text == null) {
            return "";
        }
        String s = ADDRESS_LIKE.matcher(text).replaceAll("<address>").replaceAll("[\\r\\n]+", " ").trim();
        return s.length() > 220 ? s.substring(0, 220) + "..." : s;
    }

    private static String trim(String subject) {
        String s = subject == null ? "" : subject.replaceAll("[\\r\\n]+", " ");
        return s.length() > MAX_SUBJECT ? s.substring(0, MAX_SUBJECT) : s;
    }

    private static String nullToDash(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }

    private static String html(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
