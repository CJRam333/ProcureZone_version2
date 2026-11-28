package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.service.MailFault.Type;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Mail-health alert rules: each alert type fires once, repeats are summarised hourly, the cap works, alert and canary
 * mails never trigger alerts, a failed alert writes ONE error and is not retried, alerts go to MAIL_ALERT_TO, and an
 * empty MAIL_ALERT_TO means off. No Spring, no SMTP: EmailService is a mock, time is a fake clock, the executor runs
 * inline.
 */
class MailHealthAlertServiceTest {

    private static final String ALERT_TO = "alerts@mail-health.test";          // placeholder, never a real address
    private static final Instant T0 = Instant.parse("2026-11-28T08:00:00Z");

    private EmailService emailService;
    private EmailLogRepository logRepo;
    private EmployeeRepository employeeRepo;
    private MutableClock clock;
    private MailHealthAlertService service;
    private ListAppender<ILoggingEvent> appender;
    private Logger serviceLogger;

    /** A clock the test can move. */
    static final class MutableClock extends Clock {
        Instant now = T0;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void plusMinutes(long m) {
            now = now.plusSeconds(m * 60);
        }
    }

    @BeforeEach
    void setUp() {
        emailService = mock(EmailService.class);
        logRepo = mock(EmailLogRepository.class);
        employeeRepo = mock(EmployeeRepository.class);
        clock = new MutableClock();
        when(emailService.sendEmail(any(EmailRequest.class))).thenReturn(true);
        when(emailService.baseUrlConfigured()).thenReturn(true);
        when(emailService.senderHost()).thenReturn("smtp.test:25");
        when(emailService.redirectStateText()).thenReturn("ON (all workflow mail is redirected to 1 test address(es))");
        service = new MailHealthAlertService(emailService, logRepo, employeeRepo, ALERT_TO, clock, Runnable::run);

        serviceLogger = (Logger) LoggerFactory.getLogger(MailHealthAlertService.class);
        appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        serviceLogger.detachAppender(appender);
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        for (String n : List.of("com.nslindia.procurezone.scheduler", "com.nslindia.procurezone.sap.scheduler",
                "org.quartz.core.ErrorLogger")) {
            ctx.getLogger(n).detachAppender("mail-health-job-errors");
        }
    }

    private List<EmailRequest> sent() {
        ArgumentCaptor<EmailRequest> c = ArgumentCaptor.forClass(EmailRequest.class);
        verify(emailService, atLeastOnce()).sendEmail(c.capture());
        return c.getAllValues();
    }

    private List<EmailRequest> sentOrNone() {
        try {
            return sent();
        } catch (AssertionError e) {
            return List.of();
        }
    }

    private static MailFault fault(Type t, String template, String reason) {
        return MailFault.of(t, template, "INDENT", "715", reason);
    }

    private long errorLines() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    // ---- each alert type fires once -----------------------------------------------------------------------

    @Test
    void failedRow_firesOnce() {
        service.raise(fault(Type.SEND_FAILED, "ISSUE_NOTE_ACTION_REQUIRED", "Connection refused"));
        List<EmailRequest> s = sent();
        assertEquals(1, s.size());
        assertEquals("[ProcureZone ALERT] Mail send FAILED: ISSUE_NOTE_ACTION_REQUIRED", s.get(0).getSubject());
        assertTrue(s.get(0).getBody().contains("ISSUE_NOTE_ACTION_REQUIRED") && s.get(0).getBody().contains("INDENT 715")
                && s.get(0).getBody().contains("Connection refused"));
    }

    @Test
    void invalidRecipient_firesOnce_withTheEmployeeNumberAndNoAddress() {
        Employee e = mock(Employee.class);
        when(e.getEmployeeNumber()).thenReturn(142);
        when(employeeRepo.findByEmail("secret.name@example.test")).thenReturn(Optional.of(e));

        service.raise(new MailFault(Type.INVALID_RECIPIENT, "ISSUE_NOTE_RM_APPROVED", "ISSUE_NOTE", "13",
                "To: no '@' - it looks like a username, not an email address", "secret.name@example.test"));

        EmailRequest r = sent().get(0);
        assertEquals("[ProcureZone ALERT] Invalid recipient skipped: ISSUE_NOTE_RM_APPROVED", r.getSubject());
        assertTrue(r.getBody().contains("employee number 142"), r.getBody());
        assertFalse(r.getBody().contains("secret.name"), "never the address");
        assertFalse(r.getBody().contains("@example.test"));
    }

    @Test
    void invalidRecipient_withUnknownEmployee_saysSo() {
        when(employeeRepo.findByEmail(any())).thenReturn(Optional.empty());
        service.raise(new MailFault(Type.INVALID_RECIPIENT, "T", null, null, "To: x", "nobody"));
        assertTrue(sent().get(0).getBody().contains("employee number not found"));
    }

    @Test
    void redirectBlock_firesOnce() {
        service.raise(fault(Type.REDIRECT_BLOCKED, "INDENT_ACTION_REQUIRED", "redirect is ON but MAIL_REDIRECT_TO has no valid target"));
        EmailRequest r = sent().get(0);
        assertEquals("[ProcureZone ALERT] Mail blocked: no valid redirect target: INDENT_ACTION_REQUIRED", r.getSubject());
        assertTrue(r.getBody().contains("INDENT 715"));
    }

    @Test
    void smtpError_firesOnce_andScrubsAddressesFromTheErrorText() {
        service.raise(fault(Type.SMTP_ERROR, null, "SMTPAddressFailedException: 550 5.1.1 <someone@company.test>: Recipient address rejected"));
        EmailRequest r = sent().get(0);
        assertEquals("[ProcureZone ALERT] SMTP error", r.getSubject());
        assertTrue(r.getBody().contains("Recipient address rejected"));
        assertFalse(r.getBody().contains("someone@company.test"), r.getBody());
        assertTrue(r.getBody().contains("&lt;address&gt;") || r.getBody().contains("<address>") || r.getBody().contains("address"));
    }

    @Test
    void templateMissing_firesOnce() {
        service.raise(fault(Type.TEMPLATE_MISSING, "NO_SUCH", "no email template with this code"));
        assertEquals("[ProcureZone ALERT] Email template missing: NO_SUCH", sent().get(0).getSubject());
    }

    @Test
    void baseUrlMissingAtStartup_firesOnce_plusTheStartupNotice() {
        when(emailService.baseUrlConfigured()).thenReturn(false);

        service.onReady();

        List<EmailRequest> s = sent();
        assertEquals(2, s.size());
        assertEquals("[ProcureZone ALERT] APP_BASE_URL missing", s.get(0).getSubject());
        assertEquals("[ProcureZone ALERT] ProcureZone started", s.get(1).getSubject());
    }

    @Test
    void startupNotice_namesTheHostAndTheRedirectState_andSaysStarted() {
        service.onReady();

        List<EmailRequest> s = sent();
        assertEquals(1, s.size(), "base URL is configured, so only the startup notice");
        String body = s.get(0).getBody();
        assertTrue(body.contains("ProcureZone started"));
        assertTrue(body.contains("smtp.test:25"));
        assertTrue(body.contains("ON (all workflow mail is redirected to 1 test address(es))"));
    }

    @Test
    void jobError_firesOnce() {
        service.raise(new MailFault(Type.JOB_ERROR, null, "JOB", "PendingIndentReminderJob", "Error in Pending Indent Reminder Job | NullPointerException", null));
        EmailRequest r = sent().get(0);
        assertEquals("[ProcureZone ALERT] Scheduled job error: PendingIndentReminderJob", r.getSubject());
        assertTrue(r.getBody().contains("NullPointerException"));
    }

    @Test
    void jobErrorsLoggedByAJobClass_raiseAnAlert_butWarningsDoNot() {
        service.init();                                   // attaches the log hook
        Logger job = (Logger) LoggerFactory.getLogger("com.nslindia.procurezone.scheduler.job.PendingIndentReminderJob");

        job.warn("just a warning");
        verify(emailService, never()).sendEmail(any(EmailRequest.class));
        job.error("Error in Pending Indent Reminder Job", new IllegalStateException("boom"));

        List<EmailRequest> s = sent();
        assertEquals(1, s.size());
        assertEquals("[ProcureZone ALERT] Scheduled job error: PendingIndentReminderJob", s.get(0).getSubject());
        assertTrue(s.get(0).getBody().contains("boom"));
    }

    @Test
    void quartzJobThrewAnException_raisesAnAlert() {
        service.init();
        ((Logger) LoggerFactory.getLogger("org.quartz.core.ErrorLogger")).error("Job (indent.pendingIndentReminderJob threw an exception.",
                new RuntimeException("db down"));
        assertEquals(1, sent().size());
        assertTrue(sent().get(0).getBody().contains("db down"));
    }

    // ---- alert shape --------------------------------------------------------------------------------------------

    @Test
    void everyAlert_goesToMailAlertTo_isInternal_andHasNoNamesOrRecipientLists() {
        for (Type t : Type.values()) {
            service.raise(MailFault.of(t, "T_" + t, "ISSUE_NOTE", "9", "reason for " + t));
        }
        for (EmailRequest r : sent()) {
            assertEquals(List.of(ALERT_TO), r.getTo());
            assertTrue(r.isInternal(), "internal: bypasses the redirect and never raises an alert");
            assertEquals(MailHealthAlertService.TEMPLATE_ALERT, r.getTemplateCode());
            assertTrue(r.getSubject().startsWith("[ProcureZone ALERT]"), r.getSubject());
            assertTrue(r.getCc() == null || r.getCc().isEmpty());
            assertFalse(r.getBody().contains("@"), "no address in any alert: " + r.getBody());
        }
        assertEquals(Type.values().length, sent().size());
    }

    @Test
    void subjectIsKeptWithinTheLogColumn() {
        service.raise(fault(Type.SEND_FAILED, "X".repeat(300), "r"));
        assertTrue(sent().get(0).getSubject().length() <= 200);
    }

    // ---- dedupe -------------------------------------------------------------------------------------------------

    @Test
    void repeatsInTheSameHour_areCounted_andSentAsOneSummary() {
        for (int i = 0; i < 5; i++) {
            service.raise(fault(Type.SEND_FAILED, "INDENT_ACTION_REQUIRED", "Connection refused"));
            clock.plusMinutes(5);
        }
        assertEquals(1, sent().size(), "only the first occurrence is sent at once");

        clock.plusMinutes(60);                            // the hour is over
        service.flushSummaries();

        List<EmailRequest> s = sent();
        assertEquals(2, s.size());
        assertEquals("[ProcureZone ALERT] Mail send FAILED: INDENT_ACTION_REQUIRED (4 more in the last hour)", s.get(1).getSubject());
        assertTrue(s.get(1).getBody().contains("4 more time(s)"));
    }

    @Test
    void noRepeats_noSummary() {
        service.raise(fault(Type.SEND_FAILED, "T", "r"));
        clock.plusMinutes(90);
        service.flushSummaries();
        assertEquals(1, sent().size());
    }

    @Test
    void afterTheHour_theSameFaultIsAFirstOccurrenceAgain() {
        service.raise(fault(Type.SEND_FAILED, "T", "r"));
        service.raise(fault(Type.SEND_FAILED, "T", "r"));    // repeat, counted
        clock.plusMinutes(61);
        service.raise(fault(Type.SEND_FAILED, "T", "r"));    // flushes the summary, then is sent at once

        List<EmailRequest> s = sent();
        assertEquals(3, s.size(), "first + summary of the repeat + new first");
        assertTrue(s.get(1).getSubject().contains("(1 more in the last hour)"));
        assertFalse(s.get(2).getSubject().contains("more in the last hour"));
    }

    @Test
    void distinctFaults_areEachSentAtOnce() {
        service.raise(fault(Type.SEND_FAILED, "A", "r1"));
        service.raise(fault(Type.SEND_FAILED, "B", "r1"));       // other template
        service.raise(fault(Type.SEND_FAILED, "A", "r2"));       // other error text
        service.raise(fault(Type.SMTP_ERROR, "A", "r1"));        // other type
        assertEquals(4, sent().size());
    }

    @Test
    void suppressedRepeats_areLoggedAtInfo() {
        service.raise(fault(Type.SEND_FAILED, "T", "r"));
        service.raise(fault(Type.SEND_FAILED, "T", "r"));
        assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.INFO
                && e.getFormattedMessage().contains("repeat counted")));
    }

    // ---- hourly cap ---------------------------------------------------------------------------------------------

    @Test
    void cap_isTwentyPerHour_thenOneCapMail_thenSilence() {
        for (int i = 0; i < 30; i++) {
            service.raise(fault(Type.SEND_FAILED, "T" + i, "r"));
        }
        List<EmailRequest> s = sent();
        assertEquals(21, s.size(), "20 alerts + one cap-reached mail, the other 9 are silent");
        assertEquals("[ProcureZone ALERT] alert cap reached", s.get(20).getSubject());
        assertEquals(1, s.stream().filter(r -> r.getSubject().contains("alert cap reached")).count());
        assertTrue(appender.list.stream().filter(e -> e.getLevel() == Level.INFO && e.getFormattedMessage().contains("suppressed (hourly cap)")).count() >= 9,
                "every suppressed alert is logged at INFO");
    }

    @Test
    void cap_resetsAtTheNextHour() {
        for (int i = 0; i < 25; i++) {
            service.raise(fault(Type.SEND_FAILED, "T" + i, "r"));
        }
        clock.plusMinutes(60);
        service.raise(fault(Type.SEND_FAILED, "NEW", "r"));

        List<EmailRequest> s = sent();
        assertEquals("[ProcureZone ALERT] Mail send FAILED: NEW", s.get(s.size() - 1).getSubject());
    }

    // ---- loop guard + failed alert ------------------------------------------------------------------------------

    @Test
    void aFailedAlert_writesOneErrorLine_andIsNotRetried() {
        when(emailService.sendEmail(any(EmailRequest.class))).thenReturn(false);

        service.raise(fault(Type.SEND_FAILED, "T", "r"));

        verify(emailService, times(1)).sendEmail(any(EmailRequest.class));
        assertEquals(1, errorLines());
    }

    @Test
    void anAlertThatThrows_isTreatedAsFailed_andNeverEscapes() {
        when(emailService.sendEmail(any(EmailRequest.class))).thenThrow(new IllegalStateException("relay on fire"));

        service.raise(fault(Type.SEND_FAILED, "T", "r"));

        assertEquals(1, errorLines());
    }

    @Test
    void duringAnOutage_furtherAlertsAreNotAttempted_soOneOutageIsOneErrorLine() {
        when(emailService.sendEmail(any(EmailRequest.class))).thenReturn(false);

        service.raise(fault(Type.SEND_FAILED, "A", "r"));
        service.raise(fault(Type.SMTP_ERROR, "A", "r"));
        service.raise(fault(Type.TEMPLATE_MISSING, "B", "r"));

        verify(emailService, times(1)).sendEmail(any(EmailRequest.class));
        assertEquals(1, errorLines());
        assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.INFO && e.getFormattedMessage().contains("relay looks down")));

        clock.plusMinutes(16);                               // cool-down over, relay back
        when(emailService.sendEmail(any(EmailRequest.class))).thenReturn(true);
        service.raise(fault(Type.SEND_FAILED, "C", "r"));
        verify(emailService, times(2)).sendEmail(any(EmailRequest.class));
    }

    @Test
    void theAlertErrorLineCarriesNoAddress() {
        when(emailService.sendEmail(any(EmailRequest.class))).thenReturn(false);
        service.raise(fault(Type.SMTP_ERROR, null, "rejected <someone@company.test>"));
        String line = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).findFirst().orElseThrow().getFormattedMessage();
        assertFalse(line.contains("someone@company.test"), line);
        assertFalse(line.contains(ALERT_TO), line);
    }

    @Test
    void theServiceItselfNeverSendsANonInternalMail() {
        service.raise(fault(Type.SEND_FAILED, "T", "r"));
        service.onReady();
        service.sendCanary();
        for (EmailRequest r : sent()) {
            assertTrue(r.isInternal());
        }
    }

    // ---- alerting off ------------------------------------------------------------------------------------------

    @Test
    void emptyMailAlertTo_alertsAreOff_oneWarn_nothingSent() {
        MailHealthAlertService off = new MailHealthAlertService(emailService, logRepo, employeeRepo, "", clock, Runnable::run);

        off.init();
        off.onReady();
        off.raise(fault(Type.SEND_FAILED, "T", "r"));
        off.flushSummaries();

        assertFalse(off.isEnabled());
        assertFalse(off.sendCanary());
        verify(emailService, never()).sendEmail(any(EmailRequest.class));
        verify(emailService, never()).sendInternalFromTemplate(any(), anyMap(), any());
        verify(emailService, never()).setFaultListener(any());
        long warns = appender.list.stream().filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("MAIL_ALERT_TO is empty")).count();
        assertEquals(1, warns);
    }

    @Test
    void blankOrNullMailAlertTo_isOffToo() {
        for (String v : new String[] { "   ", null }) {
            MailHealthAlertService off = new MailHealthAlertService(emailService, logRepo, employeeRepo, v, clock, Runnable::run);
            assertFalse(off.isEnabled());
        }
    }

    @Test
    void anInvalidMailAlertTo_isOffWithAWarn() {
        MailHealthAlertService off = new MailHealthAlertService(emailService, logRepo, employeeRepo, "not-an-address", clock, Runnable::run);
        assertFalse(off.isEnabled());
        assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("not a valid email")));
    }

    @Test
    void alertingOn_registersTheFaultListener() {
        service.init();
        verify(emailService).setFaultListener(any());
    }

    // ---- canary -------------------------------------------------------------------------------------------------

    @Test
    void canary_sendsTemplateMailCanaryToTheAlertAddress_withYesterdaysCounts() {
        when(logRepo.countByTemplateAndStatus(any(), any())).thenReturn(List.<Object[]>of(
                new Object[] { "INDENT_ACTION_REQUIRED", "SENT", 5L },
                new Object[] { "INDENT_ACTION_REQUIRED", "FAILED", 2L },
                new Object[] { "ISSUE_NOTE_ISSUED", "SENT", 3L }));
        when(emailService.sendInternalFromTemplate(eq("MAIL_CANARY"), anyMap(), eq(ALERT_TO))).thenReturn(true);

        assertTrue(service.sendCanary());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> vars = ArgumentCaptor.forClass(Map.class);
        verify(emailService).sendInternalFromTemplate(eq("MAIL_CANARY"), vars.capture(), eq(ALERT_TO));
        assertEquals("2026-11-28", vars.getValue().get("date"));
        assertEquals("2026-11-27", vars.getValue().get("yesterday"));
        assertEquals("ON (all workflow mail is redirected to 1 test address(es))", vars.getValue().get("redirectState"));
        String table = (String) vars.getValue().get("countsTable");
        assertTrue(table.contains("INDENT_ACTION_REQUIRED") && table.contains("ISSUE_NOTE_ISSUED"));
        assertTrue(table.contains(">5<") && table.contains(">2<") && table.contains(">3<"));
        assertTrue(table.contains("<strong>8</strong>") && table.contains("<strong>2</strong>"), "totals: 8 sent, 2 failed");
        verify(emailService, never()).sendEmail(any(EmailRequest.class));      // no alert: it worked
    }

    @Test
    void canary_asksForYesterdaysRows() {
        when(logRepo.countByTemplateAndStatus(any(), any())).thenReturn(List.of());
        when(emailService.sendInternalFromTemplate(any(), anyMap(), any())).thenReturn(true);

        service.sendCanary();

        verify(logRepo).countByTemplateAndStatus(java.time.LocalDateTime.of(2026, 11, 27, 0, 0), java.time.LocalDateTime.of(2026, 11, 28, 0, 0));
    }

    @Test
    void canary_withNoRows_saysSo() {
        when(logRepo.countByTemplateAndStatus(any(), any())).thenReturn(List.of());
        when(emailService.sendInternalFromTemplate(any(), anyMap(), any())).thenReturn(true);
        service.sendCanary();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> vars = ArgumentCaptor.forClass(Map.class);
        verify(emailService).sendInternalFromTemplate(any(), vars.capture(), any());
        assertTrue(((String) vars.getValue().get("countsTable")).contains("no mail rows yesterday"));
    }

    @Test
    void aFailedCanary_raisesAScheduledJobAlert() {
        when(logRepo.countByTemplateAndStatus(any(), any())).thenReturn(List.of());
        when(emailService.sendInternalFromTemplate(any(), anyMap(), any())).thenReturn(false);

        assertFalse(service.sendCanary());

        EmailRequest alert = sent().get(0);
        assertEquals("[ProcureZone ALERT] Scheduled job error: MAIL_CANARY", alert.getSubject());
        assertTrue(alert.isInternal());
    }

    @Test
    void aCanaryThatThrows_isAlsoAnAlert_andNeverEscapes() {
        when(logRepo.countByTemplateAndStatus(any(), any())).thenThrow(new IllegalStateException("db gone"));

        assertFalse(service.sendCanary());

        assertEquals("[ProcureZone ALERT] Scheduled job error: MAIL_CANARY", sent().get(0).getSubject());
    }

    @Test
    void theCanaryCronDefaultsToSevenAmServerTime() throws Exception {
        var m = MailHealthAlertService.class.getMethod("dailyCanary");
        var sched = m.getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
        assertNotNull(sched);
        assertEquals("${app.mail.canary.cron:0 0 7 * * *}", sched.cron());
    }

    @Test
    void theAlertAddressSettingIsAppMailAlertToWithEnvMailAlertTo() throws Exception {
        var ctor = MailHealthAlertService.class.getConstructors()[0];
        var param = ctor.getParameters()[3].getAnnotation(org.springframework.beans.factory.annotation.Value.class);
        assertEquals("${app.mail.alert.to:${MAIL_ALERT_TO:}}", param.value());
        assertNotNull(ReflectionTestUtils.getField(service, "alertToRaw"));
    }
}
