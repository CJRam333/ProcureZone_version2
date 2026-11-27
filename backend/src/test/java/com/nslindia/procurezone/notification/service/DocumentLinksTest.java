package com.nslindia.procurezone.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/** Pure rules behind the direct links and the "who gets a mail" decisions. No Spring, no database. */
class DocumentLinksTest {

    private static final String UAT = "http://172.16.9.158";

    // ---- base URL -------------------------------------------------------------------------------------

    @Test
    void theUatBaseUrlIsAcceptedAsIs() {
        assertEquals(Optional.of(UAT), DocumentLinks.normalizeBaseUrl(UAT));
    }

    @Test
    void aTrailingSlashOrSpacesNeverProduceADoubleSlash() {
        assertEquals(Optional.of(UAT), DocumentLinks.normalizeBaseUrl(UAT + "/"));
        assertEquals(Optional.of(UAT), DocumentLinks.normalizeBaseUrl("  " + UAT + "//  "));
        assertEquals(Optional.of(UAT + "/indents/715"), DocumentLinks.url(UAT + "/", "INDENT", "715"));
    }

    @Test
    void aMissingOrMalformedBaseUrlYieldsNoLinkAtAll() {
        for (String bad : new String[] { null, "", "   ", "172.16.9.158", "ftp://172.16.9.158", "http://", "javascript:alert(1)",
                "http://host name", "//evil.example" }) {
            assertTrue(DocumentLinks.normalizeBaseUrl(bad).isEmpty(), "must not accept: " + bad);
            assertTrue(DocumentLinks.url(bad, "INDENT", "1").isEmpty());
        }
    }

    @Test
    void aPortOrAPathPrefixIsKept() {
        assertEquals(Optional.of("http://host:8080/app/indents/9"), DocumentLinks.url("http://host:8080/app", "INDENT", "9"));
        assertEquals(Optional.of("https://procure.example.com/issue-notes/9"),
                DocumentLinks.url("https://procure.example.com", "ISSUE_NOTE", "9"));
    }

    // ---- routes (these are the real frontend routes: router.tsx indents/:id and issue-notes/:id) -------

    @Test
    void theRoutesAreTheFrontendDetailPages() {
        assertEquals(Optional.of(UAT + "/indents/715"), DocumentLinks.url(UAT, "INDENT", "715"));
        assertEquals(Optional.of(UAT + "/issue-notes/42"), DocumentLinks.url(UAT, "ISSUE_NOTE", "42"));
    }

    @Test
    void onlyANumericDocumentIdIsEverPutInALink() {
        assertTrue(DocumentLinks.route("INDENT", "7/../../admin").isEmpty());
        assertTrue(DocumentLinks.route("INDENT", "abc").isEmpty());
        assertTrue(DocumentLinks.route("INDENT", "7?token=x").isEmpty());
        assertTrue(DocumentLinks.route("INDENT", null).isEmpty());
        assertTrue(DocumentLinks.route("PURCHASE_ORDER", "7").isEmpty());
        assertTrue(DocumentLinks.route(null, "7").isEmpty());
    }

    @Test
    void theLinkCarriesNothingButTheId_noTokenNoQuery() {
        String url = DocumentLinks.url(UAT, "INDENT", "715").orElseThrow();
        assertFalse(url.contains("?"));
        assertFalse(url.contains("#"));
        assertFalse(url.toLowerCase().contains("token"));
        assertEquals(UAT + "/indents/715", url);
    }

    // ---- the HTML block ----------------------------------------------------------------------------------

    @Test
    void theBlockHasAButtonAndTheFullLinkAsVisibleTextUnderIt() {
        String block = DocumentLinks.linkBlock(Optional.of(UAT + "/indents/715"));
        assertTrue(block.contains("href=\"" + UAT + "/indents/715\""), "button/link target");
        assertTrue(block.contains("Open in ProcureZone"), "button label");
        assertTrue(block.contains(">" + UAT + "/indents/715</a>"), "the URL is also visible text");
        assertTrue(block.indexOf("Open in ProcureZone") < block.indexOf(">" + UAT + "/indents/715</a>"),
                "the visible link is under the button");
    }

    @Test
    void noLinkMeansAnEmptyBlock() {
        assertEquals("", DocumentLinks.linkBlock(Optional.empty()));
    }

    // ---- mail rules --------------------------------------------------------------------------------------

    @Test
    void onlyANameAtDottedDomainIsAValidMailAddress() {
        assertTrue(WorkflowMailRules.isValidEmail("rani.raiser@nuziveeduseeds.com"));
        assertTrue(WorkflowMailRules.isValidEmail("a@test.local"));
        for (String bad : new String[] { null, "", "rjones", "john@", "@x.com", "john@company", "a b@x.com", "a@b@c.com" }) {
            assertFalse(WorkflowMailRules.isValidEmail(bad), "must not be valid: " + bad);
        }
    }

    @Test
    void sameAddressAndWithoutIgnoreCaseAndSpaces() {
        assertTrue(WorkflowMailRules.sameAddress(" A@x.com", "a@X.com "));
        assertTrue(WorkflowMailRules.contains(List.of("p@x.com", "A@x.com"), "a@x.com"));
        assertFalse(WorkflowMailRules.contains(List.of("p@x.com"), "a@x.com"));
        assertFalse(WorkflowMailRules.contains(null, "a@x.com"));
        assertEquals(List.of("p@x.com"), WorkflowMailRules.without(List.of("p@x.com", "A@x.com"), "a@x.com"));
        assertNull(WorkflowMailRules.without(List.of("A@x.com"), "a@x.com"), "an emptied CC list becomes no CC");
        assertNull(WorkflowMailRules.without(null, "a@x.com"));
    }
}
