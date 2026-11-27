package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

/**
 * M4: one bad recipient address (the UAT case: an employee whose login is the plain username "bharath.n") no longer
 * stops the others. Every address in To / CC / BCC is checked with the same rule as the employee save check; only
 * valid ones are sent to; one INFO line per skipped address; nothing valid = a FAILED "no valid recipient" row and
 * no SMTP call. Pure unit test: the mail sender and repositories are mocks, so nothing can reach any SMTP server.
 */
class EmailRecipientValidationTest {

    private static final String BAD = "bharath.n";
    private static final String A = "rm.one@nslindia.example";
    private static final String B = "stores.two@nslindia.example";
    private static final String C = "cc.three@nslindia.example";

    private JavaMailSender mailSender;
    private EmailLogRepository logRepo;
    private EmailService service;
    private MimeMessage mime;
    private ListAppender<ILoggingEvent> appender;
    private Logger emailLogger;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        logRepo = mock(EmailLogRepository.class);
        mime = new JavaMailSenderImpl().createMimeMessage();
        when(mailSender.createMimeMessage()).thenReturn(mime);
        when(logRepo.save(any(EmailLog.class))).thenAnswer(inv -> inv.getArgument(0));
        service = new EmailService(mailSender, mock(EmailTemplateRepository.class), logRepo);
        ReflectionTestUtils.setField(service, "fromAddress", "ezone@test.example");
        configure("false", "");     // redirect OFF unless a test turns it on

        emailLogger = (Logger) LoggerFactory.getLogger(EmailService.class);
        appender = new ListAppender<>();
        appender.start();
        emailLogger.addAppender(appender);
        emailLogger.setLevel(Level.INFO);
    }

    @AfterEach
    void tearDown() {
        emailLogger.detachAppender(appender);
    }

    private void configure(String enabled, String to) {
        ReflectionTestUtils.setField(service, "redirectEnabledRaw", enabled);
        ReflectionTestUtils.setField(service, "redirectToRaw", to);
    }

    private static EmailRequest request(List<String> to, List<String> cc, List<String> bcc) {
        return EmailRequest.builder().to(to).cc(cc).bcc(bcc)
                .subject("Issue note IN-1 needs approval").body("<p>hi</p>").templateCode("ISSUE_NOTE_RM_APPROVED")
                .referenceType("ISSUE_NOTE").referenceId("1").isHtml(true).build();
    }

    private static List<String> addrs(Address[] a) {
        return a == null ? List.of() : Arrays.stream(a).map(x -> ((InternetAddress) x).getAddress()).toList();
    }

    private EmailLog row() {
        ArgumentCaptor<EmailLog> c = ArgumentCaptor.forClass(EmailLog.class);
        verify(logRepo, atLeastOnce()).save(c.capture());
        assertEquals(1, c.getAllValues().stream().distinct().count(), "exactly one audit row per send");
        return c.getAllValues().get(0);
    }

    private List<String> skippedLines() {
        return appender.list.stream()
                .filter(e -> e.getLevel() == Level.INFO && e.getFormattedMessage().contains("skipped invalid"))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    // ---- one invalid among valid ------------------------------------------------------------------------

    @Test
    void oneInvalidAmongValid_theValidOnesStillReceiveIt() throws Exception {
        assertTrue(service.sendEmail(request(List.of(A, BAD, B), null, null)));

        verify(mailSender).send(mime);
        assertEquals(List.of(A, B), addrs(mime.getRecipients(Message.RecipientType.TO)));
    }

    @Test
    void theAuditRowStillKeepsTheRealRecipients_theSkippedOneIncluded() {
        service.sendEmail(request(List.of(A, BAD, B), List.of(C), null));

        EmailLog r = row();
        assertEquals(A + ", " + BAD + ", " + B, r.getToAddress());
        assertEquals(C, r.getCcAddress());
        assertEquals("SENT", r.getStatus());
        assertEquals("ISSUE_NOTE", r.getReferenceType());
        assertEquals("1", r.getReferenceId());
    }

    @Test
    void oneInfoLineIsWrittenPerSkippedAddress_withTheReason() {
        service.sendEmail(request(List.of(A, BAD, "john@", "a b@x.com"), List.of("x@company"), null));

        List<String> lines = skippedLines();
        assertEquals(4, lines.size(), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("'" + BAD + "'") && l.contains("To") && l.contains("no '@'")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("'john@'") && l.contains("name@domain.tld")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("'x@company'") && l.contains("CC")), lines.toString());
        assertTrue(lines.stream().allMatch(l -> l.contains("ISSUE_NOTE_RM_APPROVED") && l.contains("ISSUE_NOTE/1")), lines.toString());
    }

    @Test
    void invalidCcAndBccAddressesAreSkippedToo() throws Exception {
        assertTrue(service.sendEmail(request(List.of(A), List.of(BAD, C), List.of("nobody@", B))));

        assertEquals(List.of(A), addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertEquals(List.of(C), addrs(mime.getRecipients(Message.RecipientType.CC)));
        assertEquals(List.of(B), addrs(mime.getRecipients(Message.RecipientType.BCC)));
        assertEquals(2, skippedLines().size());
    }

    @Test
    void spacesAroundAValidAddressAreTrimmed() throws Exception {
        assertTrue(service.sendEmail(request(List.of("  " + A + " "), null, null)));
        assertEquals(List.of(A), addrs(mime.getRecipients(Message.RecipientType.TO)));
    }

    @Test
    void whenNoValidToRemains_theValidCcReceivesIt_soNobodyIsLeftOut() throws Exception {
        assertTrue(service.sendEmail(request(List.of(BAD), List.of(C), null)));

        assertEquals(List.of(C), addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertNull(mime.getRecipients(Message.RecipientType.CC));
    }

    // ---- all invalid ---------------------------------------------------------------------------------------

    @Test
    void allInvalid_nothingIsSent_andAFailedRowSaysNoValidRecipient() {
        assertFalse(service.sendEmail(request(List.of(BAD, "john@"), List.of("x@company"), null)));

        verify(mailSender, never()).send(any(MimeMessage.class));
        verify(mailSender, never()).createMimeMessage();
        EmailLog r = row();
        assertEquals("FAILED", r.getStatus());
        assertEquals("no valid recipient", r.getErrorMessage());
        assertEquals(3, r.getRetryCount(), "it can never succeed, so the retry job leaves it alone");
        assertEquals(BAD + ", john@", r.getToAddress(), "the real recipients are still recorded");
        assertEquals(3, skippedLines().size());
    }

    @Test
    void allInvalidWithRedirectOn_stillNothingIsSent() {
        configure("true", "qa@test.example");

        assertFalse(service.sendEmail(request(List.of(BAD), null, null)));

        verify(mailSender, never()).send(any(MimeMessage.class));
        assertEquals("no valid recipient", row().getErrorMessage());
    }

    @Test
    void aRequestThatNeverHadAnyToAddressKeepsItsOwnFailureMessage() {
        EmailRequest noTo = EmailRequest.builder().subject("s").body("b").templateCode("T").build();

        assertFalse(service.sendEmail(noTo));

        verify(mailSender, never()).send(any(MimeMessage.class));
        EmailLog r = row();
        assertEquals("FAILED", r.getStatus());
        assertTrue(r.getErrorMessage().contains("At least one TO recipient"), r.getErrorMessage());
    }

    // ---- redirect on / off ---------------------------------------------------------------------------------

    @Test
    void redirectOn_appliesToTheReducedList_andTheRowKeepsTheRealRecipients() throws Exception {
        configure("true", "qa1@test.example");

        assertTrue(service.sendEmail(request(List.of(A, BAD, B), List.of(C), null)));

        // what goes on the wire: only the redirect address, subject names the VALID real recipients
        assertEquals(List.of("qa1@test.example"), addrs(mime.getAllRecipients()));
        assertEquals("[TEST -> to: " + A + ", " + B + "; cc: " + C + "] Issue note IN-1 needs approval", mime.getSubject());
        // the audit row: every real recipient, the skipped one included, and the redirect marker
        EmailLog r = row();
        assertEquals(A + ", " + BAD + ", " + B, r.getToAddress());
        assertEquals("SYSTEM [REDIRECTED]", r.getTriggeredBy());
        assertEquals("SENT", r.getStatus());
    }

    @Test
    void redirectOff_sendsToTheValidRealRecipientsOnly() throws Exception {
        configure("false", "");

        assertTrue(service.sendEmail(request(List.of(A, BAD), List.of(C), null)));

        assertEquals(List.of(A), addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertEquals(List.of(C), addrs(mime.getRecipients(Message.RecipientType.CC)));
        assertEquals("SYSTEM", row().getTriggeredBy());
    }

    @Test
    void redirectOnWithAnEmptyList_isStillFailClosed() {
        configure("true", "");

        assertFalse(service.sendEmail(request(List.of(A, BAD), null, null)));

        verify(mailSender, never()).send(any(MimeMessage.class));
        assertEquals("SYSTEM [REDIRECT-BLOCKED]", row().getTriggeredBy());
    }

    // ---- a mail problem never reaches the business action ----------------------------------------------------

    @Test
    void anSmtpFailureReturnsFalse_andNeverThrowsIntoTheCaller() {
        doThrow(new MailSendException("relay down")).when(mailSender).send(any(MimeMessage.class));

        boolean[] result = new boolean[1];
        assertDoesNotThrow(() -> result[0] = service.sendEmail(request(List.of(A, BAD), null, null)));

        assertFalse(result[0]);
        assertEquals("FAILED", row().getStatus());
    }

    @Test
    void theSameRuleIsUsedByTheEmployeeSaveCheck() {
        // WorkflowMailRules.isValidEmail is documented as the same pattern as EmployeeEmailValidator
        for (String ok : new String[] { A, "a@test.local", "x.y@sub.domain.co" }) {
            assertTrue(WorkflowMailRules.isValidEmail(ok), ok);
        }
        for (String bad : new String[] { BAD, "john@", "@x.com", "john@company", "a b@x.com", "a@b@c.com", "" }) {
            assertFalse(WorkflowMailRules.isValidEmail(bad), bad);
        }
    }
}
