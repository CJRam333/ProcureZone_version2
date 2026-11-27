package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.model.EmailTemplate;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;

/**
 * Package C item 4: every indent and issue-note mail traces to its document through
 * tbl_email_log.log_reference_type / log_reference_id. Unit test: mocks only, nothing reaches SMTP.
 */
class EmailReferenceTraceTest {

    private EmailLogRepository logRepo;
    private EmailTemplateRepository templateRepo;
    private JavaMailSender mailSender;
    private EmailService service;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        logRepo = mock(EmailLogRepository.class);
        templateRepo = mock(EmailTemplateRepository.class);
        when(mailSender.createMimeMessage()).thenReturn(new JavaMailSenderImpl().createMimeMessage());
        when(logRepo.save(any(EmailLog.class))).thenAnswer(inv -> inv.getArgument(0));
        when(templateRepo.findByCode("INDENT_L1_REJECTED")).thenReturn(Optional.of(EmailTemplate.builder()
                .code("INDENT_L1_REJECTED").subject("Indent ${indentNumber} rejected").body("<p>x</p>")
                .type("HTML").isHtml(true).status(1).build()));
        service = new EmailService(mailSender, templateRepo, logRepo);
        ReflectionTestUtils.setField(service, "fromAddress", "ezone@test.example");
        // default policy: redirect ENABLED with no list -> nothing leaves the process (fail-closed)
        ReflectionTestUtils.setField(service, "redirectEnabledRaw", "true");
        ReflectionTestUtils.setField(service, "redirectToRaw", "");
    }

    private EmailLog row() {
        ArgumentCaptor<EmailLog> c = ArgumentCaptor.forClass(EmailLog.class);
        verify(logRepo, atLeastOnce()).save(c.capture());
        return c.getAllValues().get(0);
    }

    @Test
    void aTemplateMailCarriesItsDocumentReference() {
        service.sendEmailFromTemplate("INDENT_L1_REJECTED", Map.of("indentNumber", "I-1"),
                "creator@test.example", null, "INDENT", "715");
        EmailLog r = row();
        assertEquals("INDENT", r.getReferenceType());
        assertEquals("715", r.getReferenceId());
        assertEquals("INDENT_L1_REJECTED", r.getTemplateCode());
    }

    @Test
    void theMultiRecipientCanonicalOverloadCarriesItToo() {
        service.sendEmailFromTemplate("INDENT_L1_REJECTED", Map.of("indentNumber", "I-1"),
                List.of("a@test.example", "b@test.example"), List.of("c@test.example"), null, "ISSUE_NOTE", "42");
        EmailLog r = row();
        assertEquals("ISSUE_NOTE", r.getReferenceType());
        assertEquals("42", r.getReferenceId());
    }

    @Test
    void theReferenceSurvivesTheFailClosedRedirectBlock() {
        service.sendEmailFromTemplate("INDENT_L1_REJECTED", Map.of("indentNumber", "I-1"),
                "creator@test.example", null, "INDENT", "715");
        // blocked by redirect policy, but the audit row still names its document
        EmailLog r = row();
        assertEquals("FAILED", r.getStatus());
        assertEquals("INDENT", r.getReferenceType());
        assertEquals("715", r.getReferenceId());
    }

    @Test
    void aMissingTemplateIsStillTracedToItsDocument() {
        service.sendEmailFromTemplate("NO_SUCH_TEMPLATE", Map.of(), List.of("a@test.example"), null, null,
                "ISSUE_NOTE", "42");
        EmailLog r = row();
        assertEquals("FAILED", r.getStatus());
        assertEquals("ISSUE_NOTE", r.getReferenceType());
        assertEquals("42", r.getReferenceId());
    }

    @Test
    void theOlderOverloadsStillWorkAndLeaveTheReferenceEmpty() {
        service.sendEmailFromTemplate("INDENT_L1_REJECTED", Map.of("indentNumber", "I-1"), "creator@test.example");
        EmailLog r = row();
        assertNull(r.getReferenceType());
        assertNull(r.getReferenceId());
    }

    // ---- audit guard: no indent / issue-note send call may be added without a reference ----------------

    private static void everySendCallPassesAReference(String file, String token) throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/nslindia/procurezone/" + file));
        String needle = "emailService.sendEmailFromTemplate(";
        int from = 0;
        int calls = 0;
        while ((from = src.indexOf(needle, from)) >= 0) {
            int end = src.indexOf(");", from);
            String call = src.substring(from, end).replaceAll("\\s+", " ");   // a call may span lines
            assertTrue(call.contains(token), file + ": send call without a document reference: " + call);
            calls++;
            from = end;
        }
        assertTrue(calls > 0, "no send calls found in " + file);
    }

    @Test
    void everyIndentMailPassesItsIndentId() throws Exception {
        everySendCallPassesAReference("indent/IndentService.java", "\"INDENT\", String.valueOf(indent.getId())");
    }

    @Test
    void everyIssueNoteMailPassesItsIssueNoteId() throws Exception {
        everySendCallPassesAReference("issuenote/IssueNoteService.java", "\"ISSUE_NOTE\", String.valueOf(issueNote.getId())");
        assertFalse(Files.readString(Path.of("src/main/java/com/nslindia/procurezone/issuenote/IssueNoteService.java"))
                .isEmpty());
    }
}
