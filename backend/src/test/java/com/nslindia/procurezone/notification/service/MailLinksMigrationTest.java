package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/** V63 is data-only and idempotent, adds no constraint, and its templates have the link and the number. */
class MailLinksMigrationTest {

    private static final Path V63 = Path.of("src/main/resources/db/migration/V63__add_mail_links_and_raiser_tracking_templates.sql");

    private static String code() throws Exception {
        return Files.readString(V63).replaceAll("(?m)^\\s*--.*$", "");        // ignore comments
    }

    @Test
    void itIsTheNextVersionAfterV62() throws Exception {
        assertTrue(Files.exists(Path.of("src/main/resources/db/migration/V62__add_issue_note_auto_to_stores_template.sql")));
        assertTrue(Files.exists(V63));
    }

    @Test
    void everyInsertIsGuardedSoASecondRunInsertsNothing() throws Exception {
        String c = code();
        int inserts = c.split("INSERT INTO tbl_email_template", -1).length - 1;
        int guards = c.split("WHERE NOT EXISTS", -1).length - 1;
        assertEquals(4, inserts, "four new templates");
        assertEquals(inserts, guards, "each INSERT has its NOT EXISTS guard");
    }

    @Test
    void theOnlyUpdateAddsThePlaceholderOnceAndKeepsOtherEdits() throws Exception {
        String c = code();
        assertEquals(1, c.split("\\bUPDATE\\b", -1).length - 1);
        assertTrue(c.contains("NOT LIKE '%${linkBlock}%'"), "idempotent: a template that already has it is left alone");
        assertTrue(c.contains("REPLACE(template_body"), "surgical: only the closing paragraph gets the placeholder in front");
        assertFalse(c.contains("SET template_body = '"), "never overwrites a whole body");
    }

    @Test
    void itIsDataOnly_noDdlNoDeletesNoConstraints() throws Exception {
        String c = code();
        assertFalse(c.matches("(?is).*\\b(ALTER|DROP|DELETE|TRUNCATE|CREATE)\\b.*"));
        assertFalse(c.matches("(?is).*\\b(CONSTRAINT|UNIQUE|FOREIGN\\s+KEY|CHECK\\s*\\(|ADD\\s+(UNIQUE\\s+)?(KEY|INDEX))\\b.*"));
    }

    @Test
    void everyNewTemplateHasTheLinkBlockAndTheDocumentNumberInItsSubject() throws Exception {
        String c = code();
        for (String t : new String[] { "INDENT_ACTION_REQUIRED", "INDENT_RAISER_UPDATE", "ISSUE_NOTE_ACTION_REQUIRED",
                "ISSUE_NOTE_RAISER_UPDATE" }) {
            var m = Pattern.compile("'" + t + "',\\s*'[^']*',\\s*'([^']*)',\\s*'(<html>.*?</html>)'", Pattern.DOTALL).matcher(c);
            assertTrue(m.find(), t);
            boolean indent = t.startsWith("INDENT");
            assertTrue(m.group(1).contains(indent ? "${indentNumber}" : "${issueNoteNumber}"), t + ": number in subject");
            assertTrue(m.group(1).contains("${subjectSuffix}"), t);
            assertTrue(m.group(2).contains("${linkBlock}"), t + ": link block");
        }
    }
}
