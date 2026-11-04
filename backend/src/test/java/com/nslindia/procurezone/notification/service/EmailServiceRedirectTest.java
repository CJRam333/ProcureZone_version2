package com.nslindia.procurezone.notification.service;

import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.dto.InventoryAlertEmailData;
import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.model.EmailTemplate;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Recipient-redirect policy of EmailService (default ON, fail-closed). Pure unit test: the mail sender
 * and repositories are mocks, so nothing here can reach any SMTP server.
 */
class EmailServiceRedirectTest {

    private static final List<String> REAL_TO = List.of("rm.real@nslindia.example", "hod.real@nslindia.example");
    private static final List<String> REAL_CC = List.of("creator.real@nslindia.example");
    private static final List<String> REAL_BCC = List.of("audit.real@nslindia.example");

    private JavaMailSender mailSender;
    private EmailLogRepository logRepo;
    private EmailTemplateRepository templateRepo;
    private EmailService service;
    private MimeMessage mime;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        logRepo = mock(EmailLogRepository.class);
        templateRepo = mock(EmailTemplateRepository.class);
        mime = new JavaMailSenderImpl().createMimeMessage();
        when(mailSender.createMimeMessage()).thenReturn(mime);
        when(logRepo.save(any(EmailLog.class))).thenAnswer(inv -> inv.getArgument(0));
        service = new EmailService(mailSender, templateRepo, logRepo);
        ReflectionTestUtils.setField(service, "fromAddress", "ezone@test.example");
        // Same state a process gets when MAIL_REDIRECT_* are not set: enabled (default), no list.
        configure("true", "");
    }

    private void configure(String enabled, String to) {
        ReflectionTestUtils.setField(service, "redirectEnabledRaw", enabled);
        ReflectionTestUtils.setField(service, "redirectToRaw", to);
    }

    private EmailRequest request() {
        return EmailRequest.builder()
                .to(REAL_TO).cc(REAL_CC).bcc(REAL_BCC)
                .subject("Indent IND-1 pending").body("<p>hello</p>").templateCode("INDENT_CREATED")
                .isHtml(true).build();
    }

    private static List<String> addrs(Address[] a) {
        return a == null ? List.of() : Arrays.stream(a).map(x -> ((InternetAddress) x).getAddress()).toList();
    }

    private EmailLog onlyLogRow() {
        ArgumentCaptor<EmailLog> c = ArgumentCaptor.forClass(EmailLog.class);
        verify(logRepo, org.mockito.Mockito.atLeastOnce()).save(c.capture());
        // the same instance is saved repeatedly (PENDING -> SENT/FAILED); all captures are that one row
        assertEquals(1, c.getAllValues().stream().distinct().count(), "exactly one audit row per send");
        return c.getAllValues().get(0);
    }

    // ---- enabled + list -------------------------------------------------------------------------

    @Test
    void enabledWithList_sendsOnlyToRedirectList_withPrefixedSubject() throws Exception {
        configure("true", "qa1@test.example, qa2@test.example");

        assertTrue(service.sendEmail(request()));

        verify(mailSender).send(mime);
        assertEquals(List.of("qa1@test.example", "qa2@test.example"),
                addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertEquals("[TEST -> to: rm.real@nslindia.example, hod.real@nslindia.example; "
                + "cc: creator.real@nslindia.example] Indent IND-1 pending", mime.getSubject());
    }

    @Test
    void enabledWithList_dropsCcAndBcc() throws Exception {
        configure("true", "qa1@test.example");

        service.sendEmail(request());

        assertNull(mime.getRecipients(Message.RecipientType.CC), "CC must not reach the wire");
        assertNull(mime.getRecipients(Message.RecipientType.BCC), "BCC must not reach the wire");
        // and none of the real addresses appears anywhere in the recipients
        List<String> all = addrs(mime.getAllRecipients());
        assertEquals(List.of("qa1@test.example"), all);
    }

    @Test
    void enabledWithList_logRowKeepsRealRecipientsAndIsMarkedRedirected() {
        configure("true", "qa1@test.example");

        service.sendEmail(request());

        EmailLog row = onlyLogRow();
        assertEquals("rm.real@nslindia.example, hod.real@nslindia.example", row.getToAddress());
        assertEquals("creator.real@nslindia.example", row.getCcAddress());
        assertEquals("audit.real@nslindia.example", row.getBccAddress());
        assertEquals("Indent IND-1 pending", row.getSubject(), "log keeps the ORIGINAL subject");
        assertEquals("SENT", row.getStatus());
        assertEquals("SYSTEM [REDIRECTED]", row.getTriggeredBy());
    }

    @Test
    void enabledWithList_requestWithoutToStillFails_notMaskedByRedirect() {
        configure("true", "qa1@test.example");
        EmailRequest noTo = EmailRequest.builder().subject("s").body("b").templateCode("T").build();

        assertFalse(service.sendEmail(noTo));

        verify(mailSender, never()).send(any(MimeMessage.class));
        assertEquals("FAILED", onlyLogRow().getStatus());
    }

    // ---- enabled + empty list (fail-closed) ------------------------------------------------------

    @Test
    void enabledWithEmptyList_sendsNothing_andRecordsBlockedFailedRow() {
        configure("true", "");

        assertFalse(service.sendEmail(request()));

        verify(mailSender, never()).send(any(MimeMessage.class));
        EmailLog row = onlyLogRow();
        assertEquals("FAILED", row.getStatus());
        assertTrue(row.getErrorMessage().startsWith("blocked by redirect policy"), row.getErrorMessage());
        assertEquals("rm.real@nslindia.example, hod.real@nslindia.example", row.getToAddress());
        assertEquals("creator.real@nslindia.example", row.getCcAddress());
        // never retried later (e.g. after redirect is switched off) -> an old test mail can't reach real people
        assertEquals(3, row.getRetryCount());
        assertEquals("SYSTEM [REDIRECT-BLOCKED]", row.getTriggeredBy());
    }

    @Test
    void enabledWithBlankOrSeparatorOnlyList_isTreatedAsEmpty() {
        configure("true", " , ;  ");

        assertFalse(service.sendEmail(request()));

        verify(mailSender, never()).send(any(MimeMessage.class));
    }

    @Test
    void unsetProperties_defaultToEnabledAndBlocked() {
        // null raw values == property absent. Must be fail-closed, never real recipients.
        configure(null, null);

        assertFalse(service.sendEmail(request()));

        verify(mailSender, never()).send(any(MimeMessage.class));
    }

    // ---- disabled ---------------------------------------------------------------------------------

    @Test
    void disabled_sendsToRealRecipientsUnchanged() throws Exception {
        configure("false", "qa1@test.example");

        assertTrue(service.sendEmail(request()));

        verify(mailSender).send(mime);
        assertEquals(REAL_TO, addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertEquals(REAL_CC, addrs(mime.getRecipients(Message.RecipientType.CC)));
        assertEquals(REAL_BCC, addrs(mime.getRecipients(Message.RecipientType.BCC)));
        assertEquals("Indent IND-1 pending", mime.getSubject());
        assertEquals("SYSTEM", onlyLogRow().getTriggeredBy());
    }

    // ---- flag parsing -----------------------------------------------------------------------------

    @Test
    void onlyAnExplicitFalseDisablesTheRedirect() {
        assertFalse(EmailService.isRedirectEnabled("false"));
        assertFalse(EmailService.isRedirectEnabled(" FALSE "));
        assertTrue(EmailService.isRedirectEnabled("true"));
        assertTrue(EmailService.isRedirectEnabled(""));
        assertTrue(EmailService.isRedirectEnabled(null));
        assertTrue(EmailService.isRedirectEnabled("flase"), "a typo must leave the redirect ON");
        assertTrue(EmailService.isRedirectEnabled("0"));
        assertTrue(EmailService.isRedirectEnabled("no"));
    }

    @Test
    void addressListParsing() {
        assertEquals(List.of("a@x", "b@y", "c@z"), EmailService.parseAddressList(" a@x ,b@y;c@z, "));
        assertEquals(List.of(), EmailService.parseAddressList(null));
        assertEquals(List.of(), EmailService.parseAddressList("   "));
    }

    // ---- property / env resolution of the real @Value expressions -----------------------------------

    private static String resolve(String field, java.util.Map<String, Object> source) throws Exception {
        String expr = EmailService.class.getDeclaredField(field)
                .getAnnotation(org.springframework.beans.factory.annotation.Value.class).value();
        org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().remove("systemProperties");
        env.getPropertySources().remove("systemEnvironment");
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("t", source));
        return env.resolvePlaceholders(expr);
    }

    @Test
    void valueExpressions_defaultOn_andReadTheMailRedirectEnvVarsDirectly() throws Exception {
        // nothing configured anywhere -> enabled, empty list (fail-closed)
        assertEquals("true", resolve("redirectEnabledRaw", java.util.Map.of()));
        assertEquals("", resolve("redirectToRaw", java.util.Map.of()));
        // the documented env vars work with NO yml mapping on the server
        assertEquals("false", resolve("redirectEnabledRaw", java.util.Map.of("MAIL_REDIRECT_ENABLED", "false")));
        assertEquals("a@x,b@y", resolve("redirectToRaw", java.util.Map.of("MAIL_REDIRECT_TO", "a@x,b@y")));
        // an explicit app.mail.redirect.* property (yml) wins over the env fallback
        assertEquals("true", resolve("redirectEnabledRaw", java.util.Map.of(
                "app.mail.redirect.enabled", "true", "MAIL_REDIRECT_ENABLED", "false")));
    }

    // ---- the second send point (scheduled-job emails -> sendEmailInternal) --------------------------

    @Test
    void scheduledJobPath_isRedirectedToo() throws Exception {
        configure("true", "qa1@test.example");
        when(templateRepo.findByCode("INVENTORY_REORDER_ALERT")).thenReturn(Optional.of(EmailTemplate.builder()
                .code("INVENTORY_REORDER_ALERT").subject("Reorder alert").body("<p>x</p>").isHtml(true).build()));
        InventoryAlertEmailData data = InventoryAlertEmailData.builder()
                .criticalItemsTable("t1").lowStockItemsTable("t2")
                .recipients(List.of("stores.real@nslindia.example")).build();

        assertTrue(service.sendInventoryReorderAlert(data));

        verify(mailSender).send(mime);
        assertEquals(List.of("qa1@test.example"), addrs(mime.getAllRecipients()));
        assertEquals("[TEST -> to: stores.real@nslindia.example; cc: -] Reorder alert", mime.getSubject());
        EmailLog row = onlyLogRow();
        assertEquals("stores.real@nslindia.example", row.getToAddress());
        assertEquals("SENT", row.getStatus());
    }

    @Test
    void scheduledJobPath_failsClosedWhenListEmpty() {
        configure("true", "");
        when(templateRepo.findByCode("INVENTORY_REORDER_ALERT")).thenReturn(Optional.of(EmailTemplate.builder()
                .code("INVENTORY_REORDER_ALERT").subject("Reorder alert").body("<p>x</p>").isHtml(true).build()));
        InventoryAlertEmailData data = InventoryAlertEmailData.builder()
                .criticalItemsTable("t1").lowStockItemsTable("t2")
                .recipients(List.of("stores.real@nslindia.example")).build();

        assertFalse(service.sendInventoryReorderAlert(data));

        verify(mailSender, never()).send(any(MimeMessage.class));
        assertNotNull(onlyLogRow().getErrorMessage());
    }

    // ---- the retry job goes through sendEmail -> same policy ---------------------------------------

    @Test
    void retryJob_isRedirectedToo() throws Exception {
        configure("true", "qa1@test.example");
        EmailLog failed = EmailLog.builder().toAddress("rm.real@nslindia.example").subject("old subject")
                .body("<p>old</p>").status("FAILED").retryCount(0).build();
        when(logRepo.findFailedEmailsForRetry()).thenReturn(List.of(failed));

        service.retryFailedEmails();

        verify(mailSender).send(mime);
        assertEquals(List.of("qa1@test.example"), addrs(mime.getAllRecipients()));
    }
}
