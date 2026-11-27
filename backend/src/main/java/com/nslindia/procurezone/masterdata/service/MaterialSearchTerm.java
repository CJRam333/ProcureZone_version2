package com.nslindia.procurezone.masterdata.service;

import java.util.Locale;

/**
 * A material-picker search term prepared for the ranked dropdown queries.
 *
 * <p>The user's text is lower-cased and trimmed, and the three LIKE special characters are escaped so a typed
 * {@code %} or {@code _} is matched literally instead of acting as a wildcard (before this, typing "50%" or "A_B"
 * matched far more rows than it should). {@code !} is the escape character, used instead of a backslash because a
 * backslash inside a string literal means something different to MySQL than to standard SQL, and the queries
 * must give the same answer on both.
 *
 * <p>{@code search} is the plain lower-cased text (used for the exact-description comparison and for the
 * "empty term = everything" test); {@code starts} and {@code contains} are ready-made LIKE patterns.
 */
public record MaterialSearchTerm(String search, String starts, String contains) {

    /** The escape character the queries declare with {@code ESCAPE '!'}. */
    public static final char ESCAPE = '!';

    /** Upper limit so an absurd pasted value cannot turn into a huge LIKE pattern. */
    static final int MAX_LENGTH = 200;

    public static MaterialSearchTerm of(String raw) {
        String text = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (text.length() > MAX_LENGTH) {
            text = text.substring(0, MAX_LENGTH);
        }
        String escaped = escapeLike(text);
        return new MaterialSearchTerm(text, escaped + "%", "%" + escaped + "%");
    }

    /** Escape {@code !}, {@code %} and {@code _} with {@link #ESCAPE} so they match literally. */
    public static String escapeLike(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ESCAPE || c == '%' || c == '_') {
                sb.append(ESCAPE);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public boolean isEmpty() {
        return search.isEmpty();
    }
}
