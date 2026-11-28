package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.notification.dto.EmailRequest;
import com.nslindia.procurezone.notification.model.EmailLog;
import com.nslindia.procurezone.notification.model.EmailTemplate;
import com.nslindia.procurezone.notification.repository.EmailLogRepository;
import com.nslindia.procurezone.notification.repository.EmailTemplateRepository;
import com.nslindia.procurezone.notification.service.MailFault.Type;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

/**
 * Mail-health: EmailService reports each fault to its listener, and ONLY reports. Pure unit test (mocked sender and
 * repositories, nothing can reach SMTP). The alerting side is MailHealthAlertServiceTest.
 */
class EmailFaultHooksTest {

    private static final String GOOD = "rm.one@nslindia.example";
    private static final String BAD = "plainusername";
    private static final String ALERT_TO = "alerts@mail-health.test";

    private JavaMailSender mailSender;
    private EmailLogRepository logRepo;
    private EmailTemplateRepository templateRepo;
    private EmailService service;
    private MimeMessage mime;
    private final List<MailFault> faults = new ArrayList<>();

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
        configure("false", "");
        service.setFaultListener(faults::add);
    }

    private void configure(String enabled, String to) {
        ReflectionTestUtils.setField(service, "redirectEnabledRaw", enabled);
        ReflectionTestUtils.setField(service, "redirectToRaw", to);
    }

    private static EmailRequest request(List<String> to) {
        return EmailRequest.builder().to(to).subject("Indent 1 needs approval").body("<p>x</p>")
                .templateCode("INDENT_ACTION_REQUIRED").referenceType("INDENT").referenceId("715").isHtml(true).build();
    }

    private List<Type> types() {
        return faults.stream().map(MailFault::type).toList();
    }

    private static List<String> addrs(Address[] a) {
        return a == null ? List.of() : Arrays.stream(a).map(x -> ((InternetAddress) x).getAddress()).toList();
    }

    // ---- b. invalid recipient --------------------------------------------------------------------------

    @Test
    void invalidRecipient_isReportedWithTemplateReferenceAndTheAddressForTheLookup() {
        assertTrue(service.sendEmail(request(List.of(GOOD, BAD))));

        assertEquals(List.of(Type.INVALID_RECIPIENT), types());
        MailFault f = faults.get(0);
        assertEquals("INDENT_ACTION_REQUIRED", f.template());
        assertEquals("INDENT", f.referenceType());
        assertEquals("715", f.referenceId());
        assertEquals(BAD, f.address(), "the alerting resolves the employee number from this and drops it");
        assertFalse(f.reason().contains(BAD), "the reason text itself carries no address");
    }

    @Test
    void oneFaultPerSkippedAddress() {
        service.sendEmail(request(List.of(GOOD, BAD, "john@", "a b@x.com")));
        assertEquals(3, types().stream().filter(t -> t == Type.INVALID_RECIPIENT).count());
    }

    // ---- a. FAILED row, d. SMTP exception ---------------------------------------------------------------

    @Test
    void smtpException_raisesSmtpErrorAndSendFailed() {
        doThrow(new MailSendException("relay rejected the message")).when(mailSender).send(any(MimeMessage.class));

        assertFalse(service.sendEmail(request(List.of(GOOD))));

        assertTrue(types().contains(Type.SMTP_ERROR));
        assertTrue(types().contains(Type.SEND_FAILED));
        MailFault smtp = faults.stream().filter(f -> f.type() == Type.SMTP_ERROR).findFirst().orElseThrow();
        assertEquals(null, smtp.template(), "SMTP alert = short error text only, no template");
        assertEquals(null, smtp.referenceId());
        assertTrue(smtp.reason().contains("relay rejected"));
        MailFault failed = faults.stream().filter(f -> f.type() == Type.SEND_FAILED).findFirst().orElseThrow();
        assertEquals("INDENT_ACTION_REQUIRED", failed.template());
        assertEquals("715", failed.referenceId());
        assertTrue(failed.reason().contains("relay rejected"));
    }

    @Test
    void theSmtpAlertShowsTheRootErrorNotTheSpringWrapper() {
        var inner = new jakarta.mail.SendFailedException("550 5.1.1 Recipient address rejected: user unknown");
        doThrow(new MailSendException(Map.<Object, Exception>of("m", inner))).when(mailSender).send(any(MimeMessage.class));

        service.sendEmail(request(List.of(GOOD)));

        MailFault smtp = faults.stream().filter(f -> f.type() == Type.SMTP_ERROR).findFirst().orElseThrow();
        assertTrue(smtp.reason().contains("550 5.1.1 Recipient address rejected"), smtp.reason());
        assertFalse(smtp.reason().contains("Failed messages"), smtp.reason());
    }

    @Test
    void authenticationAndTimeoutFailuresAreSmtpErrorsToo() {
        doThrow(new MailAuthenticationException("auth failed")).when(mailSender).send(any(MimeMessage.class));
        service.sendEmail(request(List.of(GOOD)));
        assertTrue(types().contains(Type.SMTP_ERROR));
    }

    @Test
    void aNonSmtpFailure_isAFailedRowButNotAnSmtpError() {
        EmailRequest noTo = EmailRequest.builder().subject("s").body("b").templateCode("T").build();

        assertFalse(service.sendEmail(noTo));

        assertEquals(List.of(Type.SEND_FAILED), types());
    }

    @Test
    void noValidRecipient_isAFailedRow() {
        assertFalse(service.sendEmail(request(List.of(BAD))));
        assertTrue(types().contains(Type.SEND_FAILED));
        assertEquals("no valid recipient", faults.stream().filter(f -> f.type() == Type.SEND_FAILED).findFirst().orElseThrow().reason());
    }

    // ---- c. redirect blocked ------------------------------------------------------------------------------

    @Test
    void failClosedRedirect_isReported() {
        configure("true", "");

        assertFalse(service.sendEmail(request(List.of(GOOD))));

        assertTrue(types().contains(Type.REDIRECT_BLOCKED));
        assertTrue(types().contains(Type.SEND_FAILED));
        MailFault f = faults.stream().filter(x -> x.type() == Type.REDIRECT_BLOCKED).findFirst().orElseThrow();
        assertEquals("INDENT_ACTION_REQUIRED", f.template());
        assertEquals("715", f.referenceId());
    }

    // ---- e. template missing --------------------------------------------------------------------------------

    @Test
    void missingTemplate_isReported() {
        when(templateRepo.findByCode("NO_SUCH")).thenReturn(Optional.empty());

        assertFalse(service.sendEmailFromTemplate("NO_SUCH", Map.of(), List.of(GOOD), null, null, "ISSUE_NOTE", "9"));

        assertTrue(types().contains(Type.TEMPLATE_MISSING));
        MailFault f = faults.stream().filter(x -> x.type() == Type.TEMPLATE_MISSING).findFirst().orElseThrow();
        assertEquals("NO_SUCH", f.template());
        assertEquals("ISSUE_NOTE", f.referenceType());
        assertEquals("9", f.referenceId());
    }

    // ---- loop guard + redirect bypass ---------------------------------------------------------------------

    private EmailRequest alertRequest() {
        EmailRequest r = EmailRequest.builder().subject("[ProcureZone ALERT] x").body("<p>x</p>")
                .templateCode(MailHealthAlertService.TEMPLATE_ALERT).isHtml(true).internal(true).build();
        r.addToRecipient(ALERT_TO);
        return r;
    }

    @Test
    void anAlertMailThatFails_raisesNothing() {
        doThrow(new MailSendException("relay down")).when(mailSender).send(any(MimeMessage.class));

        assertFalse(service.sendEmail(alertRequest()));

        assertTrue(faults.isEmpty(), "loop guard: " + types());
    }

    @Test
    void aCanaryMailThatFails_raisesNothing() {
        doThrow(new MailSendException("relay down")).when(mailSender).send(any(MimeMessage.class));
        when(templateRepo.findByCode(MailHealthAlertService.TEMPLATE_CANARY)).thenReturn(Optional.of(EmailTemplate.builder()
                .code(MailHealthAlertService.TEMPLATE_CANARY).subject("ProcureZone mail canary ${date}").body("<p>${date}</p>")
                .type("NOTIFICATION").isHtml(true).status(1).build()));

        assertFalse(service.sendInternalFromTemplate(MailHealthAlertService.TEMPLATE_CANARY, Map.of("date", "2026-11-28"), ALERT_TO));

        assertTrue(faults.isEmpty(), "loop guard: " + types());
    }

    @Test
    void aMissingCanaryTemplate_returnsFalseWithoutRaising() {
        when(templateRepo.findByCode(MailHealthAlertService.TEMPLATE_CANARY)).thenReturn(Optional.empty());

        assertFalse(service.sendInternalFromTemplate(MailHealthAlertService.TEMPLATE_CANARY, Map.of(), ALERT_TO));

        assertTrue(faults.isEmpty());
        verify(mailSender, never()).send(any(MimeMessage.class));
    }

    @Test
    void alertMailBypassesTheRedirect_evenWhenItIsOnAndEmpty() throws Exception {
        configure("true", "");                           // fail-closed for workflow mail

        assertTrue(service.sendEmail(alertRequest()));

        verify(mailSender).send(mime);
        assertEquals(List.of(ALERT_TO), addrs(mime.getRecipients(Message.RecipientType.TO)));
        assertEquals("[ProcureZone ALERT] x", mime.getSubject(), "no [TEST ->] prefix");
        ArgumentCaptor<EmailLog> c = ArgumentCaptor.forClass(EmailLog.class);
        verify(logRepo, atLeastOnce()).save(c.capture());
        assertEquals("SYSTEM [ALERT]", c.getAllValues().get(0).getTriggeredBy());
        assertEquals("SENT", c.getAllValues().get(0).getStatus());
    }

    @Test
    void alertMailBypassesAConfiguredRedirectList() throws Exception {
        configure("true", "qa@test.example");

        assertTrue(service.sendEmail(alertRequest()));

        assertEquals(List.of(ALERT_TO), addrs(mime.getRecipients(Message.RecipientType.TO)));
    }

    @Test
    void workflowMailIsStillRedirected_soTheBypassIsOnlyForAlerts() throws Exception {
        configure("true", "qa@test.example");

        assertTrue(service.sendEmail(request(List.of(GOOD))));

        assertEquals(List.of("qa@test.example"), addrs(mime.getRecipients(Message.RecipientType.TO)));
    }

    @Test
    void aInvalidAddressOnAnAlertMail_raisesNothing() {
        EmailRequest r = alertRequest();
        r.addToRecipient("plainusername");

        service.sendEmail(r);

        assertTrue(faults.isEmpty());
    }

    // ---- the listener can never break a send ---------------------------------------------------------------

    @Test
    void aListenerThatThrows_doesNotAffectTheSend() {
        service.setFaultListener(f -> { throw new IllegalStateException("alerting is broken"); });

        assertTrue(service.sendEmail(request(List.of(GOOD, BAD))));
    }

    @Test
    void noListener_behavesAsBefore() {
        service.setFaultListener(null);
        assertTrue(service.sendEmail(request(List.of(GOOD, BAD))));
        assertFalse(service.sendEmail(request(List.of(BAD))));
    }

    // ---- startup helpers ------------------------------------------------------------------------------------

    @Test
    void redirectStateIsDescribedWithoutAddresses() {
        configure("false", "");
        assertTrue(service.redirectStateText().startsWith("OFF"));
        configure("true", "");
        assertTrue(service.redirectStateText().contains("fail-closed"));
        configure("true", "qa1@test.example, qa2@test.example");
        String t = service.redirectStateText();
        assertTrue(t.contains("2 test address"), t);
        assertFalse(t.contains("@"), t);
    }

    @Test
    void baseUrlConfiguredFollowsTheSetting() {
        ReflectionTestUtils.setField(service, "baseUrlRaw", "");
        assertFalse(service.baseUrlConfigured());
        ReflectionTestUtils.setField(service, "baseUrlRaw", "http://172.16.9.158");
        assertTrue(service.baseUrlConfigured());
    }
}
