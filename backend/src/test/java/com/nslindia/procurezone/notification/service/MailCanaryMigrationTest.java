package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** V64 (the MAIL_CANARY template) is data-only and idempotent, and its placeholders match what the service fills in. */
class MailCanaryMigrationTest {

    private static final Path V64 = Path.of("src/main/resources/db/migration/V64__add_mail_canary_template.sql");

    private static String code() throws Exception {
        return Files.readString(V64).replaceAll("(?m)^\\s*--.*$", "");        // ignore comments
    }

    @Test
    void itIsTheNextVersionAfterV63() {
        assertTrue(Files.exists(Path.of("src/main/resources/db/migration/V63__add_mail_links_and_raiser_tracking_templates.sql")));
        assertTrue(Files.exists(V64));
    }

    @Test
    void theOnlyInsertIsGuardedSoASecondRunInsertsNothing() throws Exception {
        String c = code();
        assertEquals(1, c.split("INSERT INTO tbl_email_template", -1).length - 1);
        assertEquals(1, c.split("WHERE NOT EXISTS", -1).length - 1);
        assertTrue(c.contains("template_code = 'MAIL_CANARY'"));
    }

    @Test
    void itIsDataOnly_noDdlNoUpdatesNoDeletesNoConstraints() throws Exception {
        String c = code();
        assertFalse(c.matches("(?is).*\\b(ALTER|DROP|DELETE|TRUNCATE|CREATE|UPDATE)\\b.*"));
        assertFalse(c.matches("(?is).*\\b(CONSTRAINT|UNIQUE|FOREIGN\\s+KEY|CHECK\\s*\\(|ADD\\s+(UNIQUE\\s+)?(KEY|INDEX))\\b.*"));
    }

    @Test
    void theTemplateCodeMatchesTheServiceAndTheSubjectIsTheSpecifiedOne() throws Exception {
        assertEquals("MAIL_CANARY", MailHealthAlertService.TEMPLATE_CANARY);
        assertTrue(code().contains("'ProcureZone mail canary ${date}'"), "subject: ProcureZone mail canary <yyyy-mm-dd>");
    }

    @Test
    void everyPlaceholderTheTemplateUsesIsOneTheServiceSupplies() throws Exception {
        String c = code();
        for (String p : new String[] { "date", "yesterday", "redirectState", "countsTable", "generatedAt" }) {
            assertTrue(c.contains("${" + p + "}"), p);
        }
        var m = java.util.regex.Pattern.compile("\\$\\{(\\w+)\\}").matcher(c);
        var allowed = java.util.Set.of("date", "yesterday", "redirectState", "countsTable", "generatedAt");
        while (m.find()) {
            assertTrue(allowed.contains(m.group(1)), "unexpected placeholder " + m.group(1));
        }
    }
}
