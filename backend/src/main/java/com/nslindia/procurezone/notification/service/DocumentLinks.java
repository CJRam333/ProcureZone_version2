package com.nslindia.procurezone.notification.service;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Direct links to a document's page, for workflow mails.
 *
 * <p>The link is {@code <app.base-url>/<frontend route>} where the routes are the real ones in the frontend
 * router: {@code /indents/:id} (IndentDetailPage) and {@code /issue-notes/:id} (IssueNoteDetailPage). It carries
 * ONLY the numeric document id: never a token, never a name. Opening it still needs a login and still passes
 * the same role guards and the same server-side access rules as opening the page from the menu.
 *
 * <p>The base URL is configuration (app.base-url, env APP_BASE_URL). When it is missing or is not an
 * http(s) URL, NO link is built: a link is never guessed from a host name.
 */
public final class DocumentLinks {

    /** Reference types written by the workflow mails (tbl_email_log.log_reference_type). */
    public static final String INDENT = "INDENT";
    public static final String ISSUE_NOTE = "ISSUE_NOTE";

    private static final Pattern HTTP_URL = Pattern.compile("^https?://[^\\s/?#]+(:\\d+)?(/[^\\s?#]*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DIGITS = Pattern.compile("^\\d{1,10}$");

    private DocumentLinks() {
    }

    /**
     * The usable base URL, without a trailing slash, or empty when {@code raw} is blank or not an http(s) URL
     * (so a typo such as "172.16.9.158" without a scheme yields NO links instead of broken ones).
     */
    public static Optional<String> normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return HTTP_URL.matcher(trimmed).matches() ? Optional.of(trimmed) : Optional.empty();
    }

    /** Frontend route of the document's page, or empty for an unknown type / a non-numeric id. */
    public static Optional<String> route(String referenceType, String referenceId) {
        if (referenceType == null || referenceId == null || !DIGITS.matcher(referenceId).matches()) {
            return Optional.empty();
        }
        return switch (referenceType) {
            case INDENT -> Optional.of("/indents/" + referenceId);
            case ISSUE_NOTE -> Optional.of("/issue-notes/" + referenceId);
            default -> Optional.empty();
        };
    }

    /** Full link {@code <base><route>} (single slash between them), or empty when either part is missing. */
    public static Optional<String> url(String baseUrlRaw, String referenceType, String referenceId) {
        Optional<String> base = normalizeBaseUrl(baseUrlRaw);
        if (base.isEmpty()) {
            return Optional.empty();
        }
        return route(referenceType, referenceId).map(r -> base.get() + r);
    }

    /**
     * HTML for the mail: a button AND the full link as plain visible text under it, so a mail client that
     * blocks buttons or styled links still shows something to copy. Empty string when there is no link.
     */
    public static String linkBlock(Optional<String> url) {
        if (url.isEmpty()) {
            return "";
        }
        String u = escape(url.get());
        return "<p style=\"margin:24px 0 8px\"><a href=\"" + u + "\" style=\"display:inline-block;background:#2563eb;"
                + "color:#ffffff;padding:10px 18px;border-radius:4px;text-decoration:none\">Open in ProcureZone</a></p>"
                + "<p style=\"font-size:12px;color:#555;margin:0 0 16px\">If the button does not work, copy this link "
                + "into your browser:<br/><a href=\"" + u + "\">" + u + "</a></p>";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
