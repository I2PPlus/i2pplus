package net.i2p.router.web;

import java.io.File;
import java.util.Locale;
import net.i2p.util.FileUtil;

/**
 * <p>Helper for including static content files in router console pages.
 * @since 0.9.35
 */
public class ContentHelper extends HelperBase {

    /**
     * <p>Constructor, used by the console to build the bean before the setters
     * below populate it. Nothing is selected until {@link #setPage} supplies a file,
     * and {@link #getContent()} has nothing to read before that.
     */
    public ContentHelper() {}

    /**
     * <p>Absolute path of the content file to include, empty until set.
     */
    protected String _page;
    /** <p>Most lines shown on the page. */
    private int _maxLines;
    /** <p>True to show the start of the log, not the end. */
    private boolean _startAtBeginning;
    /** <p>Language of the page being rendered. */
    private String _lang;

    /**
     * <p>Caution, use absolute paths only, do not assume files are in CWD.
     *
     * @param page the absolute path of the content file to include, resolved by
     * {@link #filename()} to a localized variant such as file_lang.ext when one exists
     */
    public void setPage(String page) { _page = page; }
    /**
     * <p>Chooses which end of the file to keep when trimming to maxLines.
     *
     * @param moo parsed as a boolean: true keeps the first lines of the file,
     *            false (the default) keeps the last
     */
    public void setStartAtBeginning(String moo) {
        _startAtBeginning = Boolean.parseBoolean(moo);
    }
    /**
     * <p>Bean property setter, intentionally a no-op. An earlier version
     * persisted the language here for the desktopgui, but that bypassed the
     * CSRF nonce check; language is now handled by {@link CSSHelper}.
     *
     * @param l the requested language, accepted so the bean property keeps
     *          working but discarded
     */
    public void setLang(String l) {
        // not implemented, see above
    }

    /**
     * <p>Limits how many lines of the file are read in.
     *
     * @param lines the maximum number of lines to keep, parsed as an integer;
     *              null or any non-numeric value means unlimited
     */
    public void setMaxLines(String lines) {
        if (lines != null) {
            try {
                _maxLines = Integer.parseInt(lines);
            } catch (NumberFormatException nfe) {
                _maxLines = -1;
            }
        } else {
            _maxLines = -1;
        }
    }
    /**
     * <p>Return the raw text of the resolved page file.
     *
     * @return the file text, or an empty string if it cannot be read
     */
    public String getContent() {
        String str = FileUtil.readTextFile(filename(), _maxLines, _startAtBeginning);
        if (str == null)
            return "";
        else
            return str;
    }
    /**
     * <p>Return the page text escaped for HTML and wrapped in a "pre" element.
     *
     * @return the text content
     */
    public String getTextContent() {
        String str = FileUtil.readTextFile(filename(), _maxLines, _startAtBeginning);
        if (str == null)
            return "";
        else {
            StringBuilder sb = new StringBuilder(str.length()+11);
            sb.append("<pre>");
            for (int i=0; i < str.length(); i++) {
                char c = str.charAt(i);
                switch (str.charAt(i)) {
                    case '<': sb.append("&lt;"); break;
                    case '>': sb.append("&gt;"); break;
                    case '&': sb.append("&amp;"); break;
                    default: sb.append(c); break;
                }
            }
            return sb.append("</pre>").toString();
   }
    }

    /**
     * <p>Convert file.ext to file_lang.ext if it exists.
     * Get lang from the cgi lang param, then properties, then from the default locale.
     * _context must be set to check the property.
     *
     * @return the localized page filename, or the original page if no localized file exists
     */
    private String filename() {
        int lastdot = _page.lastIndexOf('.');
        if (lastdot <= 0)
            return _page;
        String lang = _lang;
        if (lang == null || lang.length() <= 0) {
            if (_context != null)
                lang = _context.getProperty(Messages.PROP_LANG);
            if (lang == null || lang.length() <= 0) {
                lang = Locale.getDefault().getLanguage();
                if (lang == null || lang.length() <= 0)
                    return _page;
            }
        }
        if (lang.equals("en"))
            return _page;
        String newname = _page.substring(0, lastdot) + '_' + lang + _page.substring(lastdot);
        File newfile = new File(newname);
        if (newfile.exists())
            return newname;
        return _page;
    }
}
