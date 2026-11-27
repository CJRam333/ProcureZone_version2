package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.model.EmailTemplate;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;

/**
 * Mail-links feature at the EmailService level, using the REAL template text from migration V63: the link
 * (and its visible-text copy) appears in every indent / issue-note mail built from its document reference,
 * the document number is in every subject, no link is built without APP_BASE_URL (and a WARN says so at
 * startup), nothing but the document id is in the link, and the recipient redirect still applies to the new
 * templates. Mocks only: nothing reaches SMTP.
 */
class EmailLinkRenderTest {

    private static final String UAT = "http://172.16.9.158";
    private static final Path MIGRATION = Path.of("src/main/resources/db/migration/V63__add_mail_links_and_raiser_tracking_templates.sql");

    private EmailLogRepository logRepo;
    private EmailTemplateRepository templateRepo;
    private JavaMailSender mailSender;
    private EmailService service;

    @BeforeEach
    void setUp() throws Exception {
        mailSender = mock(JavaMailSender.class);
        logRepo = mock(EmailLogRepository.class);
        templateRepo = mock(EmailTemplateRepository.class);
        when(mailSender.createMimeMessage()).thenReturn(new JavaMailSenderImpl().createMimeMessage());
        when(logRepo.save(any(EmailLog.class))).thenAnswer(inv -> inv.getArgument(0));
        for (String code : new String[] { "INDENT_ACTION_REQUIRED", "INDENT_RAISER_UPDATE", "ISSUE_NOTE_ACTION_REQUIRED",
                "ISSUE_NOTE_RAISER_UPDATE" }) {
            String[] parts = fromMigration(code);
            when(templateRepo.findByCode(code)).thenReturn(Optional.of(EmailTemplate.builder().code(code)
                    .subject(parts[0]).body(parts[1]).type("NOTIFICATION").isHtml(true).status(1).build()));
        }
        service = new EmailService(mailSender, templateRepo, logRepo);
        ReflectionTestUtils.setField(service, "fromAddress", "ezone@test.example");
        ReflectionTestUtils.setField(service, "redirectEnabledRaw", "true");     // nothing leaves the process
        ReflectionTestUtils.setField(service, "redirectToRaw", "");
        ReflectionTestUtils.setField(service, "baseUrlRaw", UAT);
    }

    /** [subject, body] of a template exactly as migration V63 inserts it. */
    private static String[] fromMigration(String code) throws Exception {
        String sql = Files.readString(MIGRATION);
        Matcher m = Pattern.compile("'" + code + "',\\s*'[^']*',\\s*'([^']*)',\\s*'(<html>.*?</html>)'", Pattern.DOTALL).matcher(sql);
        assertTrue(m.find(), "template " + code + " not found in V63");
        return new String[] { m.group(1), m.group(2) };
    }

    private EmailLog row() {
        ArgumentCaptor<EmailLog> c = ArgumentCaptor.forClass(EmailLog.class);
        verify(logRepo, atLeastOnce()).save(c.capture());
        return c.getAllValues().get(0);
    }

    private static Map<String, Object> indentVars() {
        Map<String, Object> v = new HashMap<>();
        v.put("indentNumber", "1100202000726");
        v.put("department", "Seed Production");
        v.put("raisedBy", "Rani Raiser");
        v.put("subjectSuffix", "waiting for Ravi RM");
        v.put("headline", "Your indent was submitted");
        v.put("message", "You raised indent 1100202000726. It is now waiting for Ravi RM.");
        v.put("holder", "Ravi RM (Reporting Manager)");
        v.put("statusText", "Waiting for your approval");
        v.put("eventDate", "2026-11-27 10:00");
        return v;
    }

    @Test
    void anIndentMailCarriesTheLinkAsButtonAndAsVisibleText() {
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        EmailLog r = row();
        assertTrue(r.getBody().contains("href=\"" + UAT + "/indents/715\""));
        assertTrue(r.getBody().contains(">" + UAT + "/indents/715</a>"), "visible text under the button");
        assertFalse(r.getBody().contains("${"), "no placeholder left unfilled: " + r.getBody());
        assertFalse(r.getBody().contains(UAT + "//"), "no double slash");
    }

    @Test
    void anIssueNoteMailLinksToTheIssueNotePage() {
        Map<String, Object> v = indentVars();
        v.put("issueNoteNumber", "1100202000900");
        service.sendEmailFromTemplate("ISSUE_NOTE_ACTION_REQUIRED", v, List.of("rm@test.example"), null, null,
                "ISSUE_NOTE", "42");
        EmailLog r = row();
        assertTrue(r.getBody().contains("href=\"" + UAT + "/issue-notes/42\""));
        assertTrue(r.getBody().contains(">" + UAT + "/issue-notes/42</a>"));
    }

    @Test
    void theDocumentNumberIsInEverySubject() {
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        assertEquals("Indent 1100202000726: waiting for Ravi RM", row().getSubject());
    }

    @Test
    void theIssueNoteSubjectCarriesItsNumberToo() {
        Map<String, Object> v = indentVars();
        v.put("issueNoteNumber", "1100202000900");
        service.sendEmailFromTemplate("ISSUE_NOTE_RAISER_UPDATE", v, "rani@test.example", null, "ISSUE_NOTE", "42");
        assertEquals("Issue Note 1100202000900: waiting for Ravi RM", row().getSubject());
    }

    @Test
    void theBodyShowsTheRaiserAndWhoHoldsItNow() {
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        String body = row().getBody();
        assertTrue(body.contains("Dear Rani Raiser"));
        assertTrue(body.contains("Ravi RM (Reporting Manager)"), "who holds it now");
        assertTrue(body.contains("Your indent was submitted"));
    }

    @Test
    void theNextActorBodyNamesTheRaiser() {
        Map<String, Object> v = indentVars();
        v.put("message", "Rani Raiser raised indent 1100202000726. It needs your approval as Reporting Manager.");
        service.sendEmailFromTemplate("INDENT_ACTION_REQUIRED", v, List.of("rm@test.example"), null, null, "INDENT", "715");
        assertTrue(row().getBody().contains("Rani Raiser raised indent 1100202000726"));
    }

    // ---- no base URL -----------------------------------------------------------------------------------

    @Test
    void withoutABaseUrlTheMailGoesOutWithoutAnyLink() {
        ReflectionTestUtils.setField(service, "baseUrlRaw", "");
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        EmailLog r = row();
        assertFalse(r.getBody().contains("http"), "no link, and never one built from a guessed host");
        assertFalse(r.getBody().contains("Open in ProcureZone"));
        assertFalse(r.getBody().contains("${"));
        assertEquals("Indent 1100202000726: waiting for Ravi RM", r.getSubject());     // the mail itself is unaffected
    }

    @Test
    void aBaseUrlWithoutASchemeIsTreatedAsMissing() {
        ReflectionTestUtils.setField(service, "baseUrlRaw", "172.16.9.158");
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        assertFalse(row().getBody().contains("172.16.9.158"));
    }

    @Test
    void aMissingBaseUrlLogsAWarnAtStartupAndAValidOneLogsInfo() {
        Logger logger = (Logger) LoggerFactory.getLogger(EmailService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ReflectionTestUtils.setField(service, "baseUrlRaw", "");
            ReflectionTestUtils.invokeMethod(service, "logBaseUrlAtStartup");
            assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.WARN
                    && e.getFormattedMessage().contains("APP_BASE_URL") && e.getFormattedMessage().contains("WITHOUT a direct link")),
                    "a WARN names APP_BASE_URL");

            appender.list.clear();
            ReflectionTestUtils.setField(service, "baseUrlRaw", "172.16.9.158");
            ReflectionTestUtils.invokeMethod(service, "logBaseUrlAtStartup");
            assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.WARN
                    && e.getFormattedMessage().contains("not a valid http(s) URL")));

            appender.list.clear();
            ReflectionTestUtils.setField(service, "baseUrlRaw", UAT);
            ReflectionTestUtils.invokeMethod(service, "logBaseUrlAtStartup");
            assertTrue(appender.list.stream().noneMatch(e -> e.getLevel() == Level.WARN), "no WARN when it is set");
        } finally {
            logger.detachAppender(appender);
        }
    }

    // ---- the existing templates that are only given the link --------------------------------------------

    @Test
    void theMigrationHitsEveryExistingTemplateItAddsTheLinkTo() throws Exception {
        String sql = Files.readString(MIGRATION);
        Matcher list = Pattern.compile("WHERE template_code IN \\(([^)]*)\\)", Pattern.DOTALL).matcher(sql);
        assertTrue(list.find());
        List<String> codes = Pattern.compile("'([A-Z0-9_]+)'").matcher(list.group(1)).results().map(r -> r.group(1)).toList();
        assertEquals(8, codes.size());
        String origin = Files.readString(Path.of("src/main/resources/db/migration/V47__add_approval_email_templates.sql"))
                + Files.readString(Path.of("src/main/resources/db/migration/V60__add_procurement_status_email_template.sql"))
                + Files.readString(Path.of("src/main/resources/db/migration/V62__add_issue_note_auto_to_stores_template.sql"));
        for (String code : codes) {
            int at = origin.indexOf("'" + code + "'");
            assertTrue(at >= 0, code + " is defined in V47 / V60 / V62");
            int end = origin.indexOf("</html>", at);
            String body = origin.substring(at, end);
            assertTrue(body.contains("<p style=\"margin-top:30px\">Best regards"),
                    code + ": the closing paragraph the UPDATE keys on is present");
        }
    }

    // ---- recipient redirect still applies to the new templates -----------------------------------------

    @Test
    void theMailRedirectStillAppliesToTheNewTemplates() {
        ReflectionTestUtils.setField(service, "redirectToRaw", "qa@test.example");
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        EmailLog r = row();
        assertEquals("SYSTEM [REDIRECTED]", r.getTriggeredBy());
        assertEquals("rani@test.example", r.getToAddress(), "the real recipient is kept in the log, not on the wire");
    }

    @Test
    void theFailClosedRedirectStillBlocksThem() {
        service.sendEmailFromTemplate("INDENT_RAISER_UPDATE", indentVars(), "rani@test.example", null, "INDENT", "715");
        EmailLog r = row();
        assertEquals("FAILED", r.getStatus());
        assertEquals("SYSTEM [REDIRECT-BLOCKED]", r.getTriggeredBy());
        assertEquals("INDENT", r.getReferenceType());
        assertEquals("715", r.getReferenceId());
    }
}
