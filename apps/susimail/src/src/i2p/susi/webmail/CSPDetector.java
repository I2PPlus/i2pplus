package i2p.susi.webmail;

import java.util.Locale;

/**
 * <p>Detects Content Security Policy support in user agent strings.
 * @since 0.9.62
 */
class CSPDetector {
    /**
     * <p>Create a detector; all methods are static, so no instance state is needed.
     */
    CSPDetector() {}

    /**
     * <p>
     * See also: <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Content-Security-Policy">Content-Security-Policy header</a>
     * @param ua the user agent string
     * @return true if supported
     */
    public static boolean supportsCSP(String ua) {
        if (ua == null) {return false;}
        ua = ua.toLowerCase(Locale.US);
        // mobile anything: assume no
        if (ua.contains("mobile")) {return false;}

        // ref: https://www.useragents.me/
        // min versions
        // chrome: 25
        // covers edge, opera
        int idx = ua.indexOf("chrome/");
        if (idx >= 0) {
            idx += 7;
            return getVersion(ua, idx) >= 25;
        }
        // safari: 7
        idx = ua.indexOf("safari/");
        if (idx >= 0) {
            idx = ua.indexOf("version/");
            if (idx >= 0) {
                idx += 8;
                return getVersion(ua, idx) >= 7;
            }
        }
        // firefox: 23
        idx = ua.indexOf("firefox/");
        if (idx >= 0) {
            idx += 8;
            return getVersion(ua, idx) >= 23;
        }
        return false;
    }

    /**
     * <p>Reads the run of digits starting at idx in the user-agent string.
     *
     * @param ua the user-agent string
     * @param idx where to start reading
     * @return the number, or 0 if the character at idx is not a digit
     */
    private static int getVersion(String ua, int idx) {
        int rv = 0;
        for (int i = idx; i < ua.length(); i++) {
            char c = ua.charAt(i);
            if (c < '0' || c > '9') {break;}
            if (i > idx) {rv *= 10;}
            rv += c - '0';
        }
        return rv;
    }

}
