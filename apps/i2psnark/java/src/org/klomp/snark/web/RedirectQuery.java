/* RedirectQuery - Redirect query string validation
   Copyright (C) 2024 The I2P+ Project
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark.web;

import java.util.regex.Pattern;

/**
 * <p>Validation for the query strings the web UI carries through its
 * post/redirect/get pattern.
 *
 * <p>A redirect query string is later handed to
 * {@code response.sendRedirect()}; it must therefore only ever contain the
 * torrent list's own parameters with values that cannot start a new URL or
 * carry markup. Crafted input with a scheme, a host or an embedded HTML
 * entity is rejected, so the target can never be an external URL.
 *
 * @since 0.9.71+
 */
public final class RedirectQuery {

    /**
     * <p>Static class, no instances.
     *
     * @since 0.9.71+
     */
    private RedirectQuery() {}

    /**
     * <p>Characters a free-text or base64 value may hold once the page has
     * written it: the unreserved URL set, the percent escapes, and the
     * {@code +} the encoder uses for a space. Everything that could open a
     * scheme, a host, a fragment or markup - {@code :}, {@code /},
     * {@code ?}, {@code #}, {@code @}, {@code &}, quotes, angle brackets and
     * space - is excluded.
     *
     * @since 0.9.72+
     */
    private static final Pattern SAFE_TOKEN =
            Pattern.compile("[A-Za-z0-9%_.~+-]{1,256}");

    /**
     * <p>A value that is nothing but digits. Only {@code p} is checked against
     * it: a digit run is the one form that can be neither a page number nor a
     * base64 info hash, because a hash encodes 28 or 44 characters - far more
     * than a signed int holds.
     *
     * @since 0.9.72+
     */
    private static final Pattern DIGITS_ONLY = Pattern.compile("[0-9]+");

    /**
     * <p>A status-filter id: a short lowercase word. The page emits only ids
     * from its own set; this is the looser check that keeps a crafted value
     * out of the redirect without duplicating that set here.
     *
     * @since 0.9.72+
     */
    private static final Pattern FILTER_ID = Pattern.compile("[a-z]{1,16}");

    /**
     * <p>Validate a redirect query string. It must be null/empty, or start with
     * '?' and carry only the {@code p}, {@code sort}, {@code st}, {@code ps},
     * {@code filter} and {@code search} parameters, separated by '&amp;'.
     * <p>{@code sort}, {@code st} and {@code ps} must be integers. {@code p}
     * is an integer or a torrent info hash in base64 - the form it takes when
     * the peer display is limited to one torrent - so a run of digits too
     * large for an int is rejected as neither form. {@code filter} is a short
     * lowercase word, and {@code search} is free text in the encoded form the
     * page writes. Anything else - a scheme, a host, a different parameter,
     * or an embedded entity like "&amp;amp;" - is rejected.
     *
     * @param qs the query string, may be null or empty
     * @return true if the query string is safe to redirect to
     */
    public static boolean isSafeRedirectQuery(String qs) {
        if (qs == null || qs.isEmpty()) {return true;}
        if (!qs.startsWith("?")) {return false;}
        for (String part : qs.substring(1).split("&")) {
            if (part.isEmpty()) {continue;}
            int eq = part.indexOf('=');
            if (eq <= 0) {return false;}
            String name = part.substring(0, eq);
            if (!isSafeValue(name, part.substring(eq + 1))) {return false;}
        }
        return true;
    }

    /**
     * <p>Whether a value is a form this parameter name is ever written in. An
     * unknown name is rejected outright - it is not part of the torrent
     * list's view state, so the page could not have produced it.
     *
     * @param name the parameter name, before the '=', not empty
     * @param value the value after the '=', not empty
     * @return true if this pair may be redirected to
     * @since 0.9.72+
     */
    private static boolean isSafeValue(String name, String value) {
        if (name.equals("sort") || name.equals("st") || name.equals("ps")) {
            return isValidNumeric(value);
        }
        if (name.equals("filter")) {
            return FILTER_ID.matcher(value).matches();
        }
        if (name.equals("p")) {
            // The page writes 1, 2 or a base64 info hash here. A digit run
            // that overflows an int is neither: the caller decodes it as a
            // hash and finds no torrent, and one that parses it as a number
            // gets an exception.
            boolean digitsOnly = DIGITS_ONLY.matcher(value).matches();
            return SAFE_TOKEN.matcher(value).matches() &&
                   (!digitsOnly || isValidNumeric(value));
        }
        if (name.equals("search")) {
            return SAFE_TOKEN.matcher(value).matches();
        }
        return false;
    }

    /**
     * <p>Test whether the given string is exactly a signed 32-bit integer,
     * without throwing. Unlike a naive {@code matches()} + {@code parseInt()}
     * combination, an extremely long digit string cannot escape as an
     * uncaught {@link NumberFormatException}.
     *
     * @param str the string to test, may be null
     * @return true if the string parses cleanly to an int
     */
    public static boolean isValidNumeric(String str) {
        if (str == null || str.isEmpty()) {return false;}
        try {
            Integer.parseInt(str);
            return true;
        } catch (NumberFormatException nfe) {
            return false;
        }
    }
}
