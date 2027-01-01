// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail;

import static i2p.susi.webmail.Sorters.*;

import i2p.susi.util.Buffer;
import i2p.susi.util.Config;
import i2p.susi.util.DecodingOutputStream;
import i2p.susi.util.EscapeHTMLWriter;
import i2p.susi.util.FileBuffer;
import i2p.susi.util.FilenameUtil;
import i2p.susi.util.Folder;
import i2p.susi.util.Folder.SortOrder;
import i2p.susi.util.OutputStreamBuffer;
import i2p.susi.util.RegexOutputStream;
import i2p.susi.util.StringBuilderWriter;
import i2p.susi.webmail.encoding.Encoding;
import i2p.susi.webmail.encoding.EncodingException;
import i2p.susi.webmail.encoding.EncodingFactory;
import i2p.susi.webmail.pop3.POP3MailBox;
import i2p.susi.webmail.smtp.SMTPClient;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UnsupportedEncodingException;
import java.io.Writer;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpSessionBindingEvent;
import javax.servlet.http.HttpSessionBindingListener;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.servlet.RequestWrapper;
import net.i2p.servlet.util.OriginCheck;
import net.i2p.servlet.util.ServletUtil;
import net.i2p.util.Escapes;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.RFC822Date;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.Translate;

import java.nio.charset.StandardCharsets;
/**
 * <p>Main webmail application class providing email functionality for I2P.
 */
public class WebMail extends HttpServlet {
    /**
     * <p>A fresh servlet: the logger is built by the field initialiser and every other
     * setting is static, so {@link #init()} and the requests do the rest.
     */
    public WebMail() {}

    /** <p>Router log for this servlet. */
    private final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(WebMail.class);
    /** <p>Fixed id, the servlet is never serialized across versions. */
    private static final long serialVersionUID = 1L;
    /** <p>Mail server host used when none is configured. */
    private static final String DEFAULT_HOST = "127.0.0.1";
    /** <p>POP3 port used when none is configured. */
    private static final int DEFAULT_POP3PORT = 7660;
    /** <p>SMTP port used when none is configured. */
    private static final int DEFAULT_SMTPPORT = 7659;
    /**
     * <p>The page the servlet shows next. Package visible so the transitions between
     * pages, and what each one does to the session, can be pinned by test.
     */
    enum State {
        /** <p>Waiting for the login form. */
        AUTH,
        /** <p>Fetching the mailbox for the first time. */
        LOADING,
        /** <p>Showing the message list. */
        LIST,
        /** <p>Showing one message. */
        SHOW,
        /** <p>Composing a message. */
        NEW,
        /** <p>Editing the settings. */
        CONFIG }

    /**
     * <p>How HTML parts are displayed.
     *
     * @since 0.9.62
     */
    private enum HtmlMode {
        /** <p>Show the text part only. */
        NONE,
        /** <p>Offer a link to the HTML part. */
        LINK,
        /** <p>Show the HTML part when the user allows it. */
        ALLOW,
        /** <p>Show the HTML part unless the user opts out. */
        PREFER }

    // TODO generate from servlet name to allow for renaming or multiple instances
    /** <p>Path prefix used to build the page's own links. */
    private static final String myself = "/susimail/";

    /** <p>Parameter for the login action. */
    private static final String LOGIN = "login";
    /** <p>Parameter set while the mail server is unreachable. */
    private static final String OFFLINE = "offline";
    /** <p>Parameter carrying the login user. */
    private static final String USER = "user";
    /** <p>Parameter carrying the login password. */
    private static final String PASS = "pass";
    /** <p>Parameter carrying the mail server host. */
    private static final String HOST = "host";
    /** <p>Parameter carrying the POP3 port. */
    private static final String POP3 = "pop3";
    /** <p>Parameter carrying the SMTP port. */
    private static final String SMTP = "smtp";

    /** <p>Parameter carrying the page number. */
    private static final String CUR_PAGE  = "page";

    /** <p>Parameter carrying the form nonce. */
    private static final String SUSI_NONCE = "susiNonce";
    /** <p>Parameter naming the message to show, by base64 UIDL. */
    private static final String B64UIDL = "msg";
    /** <p>Parameter naming a newly arrived message. */
    private static final String NEW_UIDL = "newmsg";
    /** <p>Parameter naming the previous message. */
    private static final String PREV_B64UIDL = "prevmsg";
    /** <p>Parameter naming the next message. */
    private static final String NEXT_B64UIDL = "nextmsg";
    /** <p>Parameter carrying the previous page number. */
    private static final String PREV_PAGE_NUM = "prevpagenum";
    /** <p>Parameter carrying the next page number. */
    private static final String NEXT_PAGE_NUM = "nextpagenum";
    /** <p>Parameter naming the sort in effect. */
    private static final String CURRENT_SORT = "currentsort";
    /** <p>Parameter naming the folder being shown. */
    private static final String CURRENT_FOLDER = "folder";
    /** <p>Parameter naming a folder to create. */
    private static final String NEW_FOLDER  = "newfolder";
    /** <p>Parameter set when a draft is already stored. */
    private static final String DRAFT_EXISTS = "draftexists";
    /** <p>Parameter reporting the current state, for debugging. */
    private static final String DEBUG_STATE = "currentstate";

    /** <p>Button ending the session. */
    private static final String LOGOUT = "logout";
    /** <p>Button saving the settings. */
    private static final String SAVE = "save";
    /** <p>Button saving the settings under a new name. */
    private static final String SAVE_AS = "saveas";
    /** <p>Button re-fetching the mailbox. */
    private static final String REFRESH = "refresh";
    /** <p>Button opening the settings page. */
    private static final String CONFIGURE = "configure"; // also a GET param
    /** <p>Button starting a new message. */
    private static final String NEW = "new";
    /** <p>Button replying to the message. */
    private static final String REPLY = "reply";
    /** <p>Button replying to all recipients. */
    private static final String REPLYALL = "replyall";
    /** <p>Button forwarding the message. */
    private static final String FORWARD = "forward";
    /** <p>Button moving the message to the trash. */
    private static final String DELETE = "delete";
    /** <p>Button deleting the message for good. */
    private static final String REALLYDELETE = "really_delete";
    /** <p>Button moving the message to another folder. */
    private static final String MOVE_TO = "moveto";
    /** <p>Button switching to another folder. */
    private static final String SWITCH_TO = "switchto";
    /** <p>Button showing one message. */
    private static final String SHOW = "show"; // also a GET param
    /** <p>Button downloading an attachment. */
    private static final String DOWNLOAD = "download";
    /** <p>Parameter naming an attachment to download. */
    private static final String RAW_ATTACHMENT = "att";
    /** <p>Parameter naming an inline part by content id. */
    private static final String CID_ATTACHMENT = "cid";
    /** <p>Parameter naming a draft's attachment. */
    private static final String DRAFT_ATTACHMENT = "datt";
    /** <p>Parameter requesting the HTML view. */
    private static final String HTML = "html";
    /** <p>Button marking every message read. */
    private static final String MARKALL = "markall";
    /** <p>Button clearing the message selection. */
    private static final String CLEAR = "clearselection";
    /** <p>Button inverting the message selection. */
    private static final String INVERT = "invertselection";
    /** <p>Button showing the previous page. */
    private static final String PREVPAGE = "prevpage";
    /** <p>Button showing the next page. */
    private static final String NEXTPAGE = "nextpage";
    /** <p>Button showing the first page. */
    private static final String FIRSTPAGE = "firstpage";
    /** <p>Button showing the last page. */
    private static final String LASTPAGE = "lastpage";
    /** <p>Parameter carrying the current page size. */
    private static final String PAGESIZE = "pagesize";
    /** <p>Button changing the page size. */
    private static final String SETPAGESIZE = "setpagesize";
    /** <p>Button sending the composed message. */
    private static final String SEND = "send";
    /** <p>Button saving the composed message as a draft. */
    private static final String SAVE_AS_DRAFT = "saveasdraft";
    /** <p>Button discarding the composed message. */
    private static final String CANCEL = "cancel";
    /** <p>Button dropping an attachment from the draft. */
    private static final String DELETE_ATTACHMENT = "delete_attachment";
    /** <p>Compose field for the sender address. */
    private static final String NEW_FROM = "new_from";
    /** <p>Compose field for the subject. */
    private static final String NEW_SUBJECT = "new_subject";
    /** <p>Compose field for the recipients. */
    private static final String NEW_TO = "new_to";
    /** <p>Compose field for the cc list. */
    private static final String NEW_CC = "new_cc";
    /** <p>Compose field for the bcc list. */
    private static final String NEW_BCC = "new_bcc";
    /** <p>Compose field for the message body. */
    private static final String NEW_TEXT = "new_text";
    /** <p>Compose field naming an attachment to upload. */
    private static final String NEW_FILENAME = "new_filename";
    /** <p>Compose field carrying the uploaded attachment. */
    private static final String NEW_UPLOAD = "new_upload";
    /** <p>Button returning to the message list. */
    private static final String LIST = "list";
    /** <p>Button showing the previous message. */
    private static final String PREV = "prev";
    /** <p>Button showing the next message. */
    private static final String NEXT = "next";
    /** <p>Parameter naming the sort to apply. */
    private static final String SORT = "sort"; // SORT is a GET or POST param, SORT_XX are the values, possibly prefixed by '-'
    /** <p>Sort value for the message id. */
    static final String SORT_ID = "id";
    /** <p>Sort value for the sender. */
    static final String SORT_SENDER = "sender";
    /** <p>Sort value for the subject. */
    static final String SORT_SUBJECT = "subject";
    /** <p>Sort value for the date. */
    static final String SORT_DATE = "date";
    /** <p>Sort value for the size. */
    static final String SORT_SIZE = "size";
    /** <p>Default sort column. */
    static final String SORT_DEFAULT = SORT_DATE;
    /** <p>Default sort order. */
    static final SortOrder SORT_ORDER_DEFAULT = SortOrder.UP;
    /** <p>The sort values accepted from a request, anything else is rejected. */
    private static final List<String> VALID_SORTS = Arrays.asList(new String[] {// for XSS
                                      SORT_ID, SORT_SENDER, SORT_SUBJECT, SORT_DATE, SORT_SIZE,
                                      '-' + SORT_ID, '-' + SORT_SENDER, '-' + SORT_SUBJECT, '-' +
                                      SORT_DATE, '-' + SORT_SIZE});
    /** <p>Maildir subfolder for current mail. */
    static final String DIR_FOLDER = "cur"; // MailDir-like
    /** <p>Translated "Drafts" folder name. */
    public static final String DIR_DRAFTS = _x("Drafts"); // MailDir-like
    /** <p>Translated "Sent" folder name. */
    public static final String DIR_SENT = _x("Sent"); // MailDir-like
    /** <p>Display name of the trash folder. */
    private static final String DIR_TRASH = _x("Trash"); // MailDir-like
    /** <p>Display name of the spam folder. */
    private static final String DIR_SPAM = _x("Bulk Mail"); // MailDir-like
    /** <p>The folder names, in internal order. */
    private static final String[] DIRS = {DIR_FOLDER, DIR_DRAFTS, DIR_SENT, DIR_TRASH, DIR_SPAM }; // internal/on-disk names
    /** <p>The folder names as shown, translated on use. */
    private static final String[] DISPLAY_DIRS = {_x("Inbox"), DIR_DRAFTS, DIR_SENT, DIR_TRASH, DIR_SPAM }; // untranslated, translate on use
    /** <p>Compose-style field carrying the raw config text. */
    private static final String CONFIG_TEXT = "config_text";
    /**
     * <p>Field carrying the mailbox password a settings change is authorized with.
     *
     * @since 0.9.72+
     */
    private static final String CONFIG_PASSWORD = "config_password";
    /** <p>Switch enabling the HTML view of a message. */
    private static final boolean SHOW_HTML = true;
    /** <p>Switch forcing the text-only view of every message. */
    private static final boolean TEXT_ONLY = false;

    /** <p>Config key for the mail server host. */
    private static final String CONFIG_HOST = "host";
    /** <p>Config key pinning the POP3 and SMTP ports. */
    private static final String CONFIG_PORTS_FIXED = "ports.fixed";
    /** <p>Config key for the POP3 port. */
    private static final String CONFIG_PORTS_POP3 = "ports.pop3";
    /** <p>Config key for the SMTP port. */
    private static final String CONFIG_PORTS_SMTP = "ports.smtp";
    /**
     * <p>Config keys that decide where mail goes, kept at their current values when the
     * settings are saved from the page, as the host already is. POP3 authentication is
     * cleartext, so moving its port moves where the next login's password goes.
     *
     * @since 0.9.72+
     */
    private static final String[] PINNED_SETTINGS = {CONFIG_PORTS_POP3, CONFIG_PORTS_SMTP,
                                                     CONFIG_PORTS_FIXED};
    /**
     * <p>Attempts to authorize a settings change in one session before it has to sign in
     * again, so the password check cannot be worked through.
     *
     * @since 0.9.72+
     */
    static final int MAX_CONFIG_ATTEMPTS = 5;
    /** <p>Config key pinning the sender address. */
    private static final String CONFIG_SENDER_FIXED = "sender.fixed";
    /** <p>Config key for the sender domain. */
    private static final String CONFIG_SENDER_DOMAIN = "sender.domain";
    /** <p>Config key for the display name sent with mail. */
    private static final String CONFIG_SENDER_NAME = "sender.name";
    /** <p>Config key for the composer width in columns. */
    private static final String CONFIG_COMPOSER_COLS = "composer.cols";
    /** <p>Config key for the composer height in rows. */
    private static final String CONFIG_COMPOSER_ROWS = "composer.rows";
    /** <p>Composer width used when the key is unset or unreadable, in characters. */
    private static final int DEFAULT_COMPOSER_COLS = 80;
    /** <p>Composer height used when the key is unset or unreadable, in lines. */
    private static final int DEFAULT_COMPOSER_ROWS = 10;
    /** <p>Narrowest composer the page draws, in characters - the config page takes any integer. */
    private static final int MIN_COMPOSER_COLS = 1;
    /** <p>Shortest composer the page draws, in lines. */
    private static final int MIN_COMPOSER_ROWS = 1;
    /** <p>Config key allowing HTML mail at all. */
    private static final String CONFIG_HTML_ALLOWED = "view.html.allowed";
    /** <p>Config key preferring the HTML view. */
    private static final String CONFIG_HTML_PREFERRED = "view.html.preferred";
    /** <p>Config key showing a warning before HTML mail. */
    private static final String CONFIG_HTML_SHOW_WARNING = "view.html.warning";
    /** <p>Config key inverting HTML mail for dark themes. */
    private static final String CONFIG_HTML_ENABLE_DARKMODE = "view.html.darkMode";
    /** <p>Config key marking blocked images in HTML mail. */
    private static final String CONFIG_HTML_SHOW_BLOCKED_IMAGES = "view.html.blockedImages";
    /** <p>Config key enabling one-line message previews. */
    private static final String CONFIG_ENABLE_MAIL_PREVIEWS = "view.enableMailPreviews";
    /** <p>Config key copying sent mail to the sent folder. */
    private static final String CONFIG_COPY_TO_SENT = "composer.copy.to.sent";
    /** <p>Config key: leave mail on the server. */
    static final String CONFIG_LEAVE_ON_SERVER = "pop3.leave.on.server";
    /**
     * <p>Property key enabling the background POP3 check for new mail.
     */
    public static final String CONFIG_BACKGROUND_CHECK = "pop3.check.enable";
    /**
     * <p>Property key setting the interval between background POP3 checks, in minutes.
     */
    public static final String CONFIG_CHECK_MINUTES = "pop3.check.interval.minutes";
    /**
     * <p>Property key setting the POP3 idle timeout, in seconds.
     */
    public static final String CONFIG_IDLE_SECONDS = "pop3.idle.timeout.seconds";
    /** <p>Console property naming the theme. */
    private static final String RC_PROP_THEME = "routerconsole.theme";
    /** <p>Console property applying one theme to all apps. */
    private static final String RC_PROP_UNIVERSAL_THEMING = "routerconsole.universal.theme";
    /** <p>Console property forcing the mobile layout. */
    private static final String RC_PROP_FORCE_MOBILE_CONSOLE = "routerconsole.forceMobileConsole";
    /** <p>Console property selecting the Sora font. */
    private static final String RC_PROP_ENABLE_SORA_FONT = "routerconsole.displayFontSora";
    /** <p>Config key for the susimail theme. */
    private static final String CONFIG_THEME = "theme";
    /** <p>Theme used when none is configured. */
    private static final String DEFAULT_THEME = "dark";
    /** <p>Spacer cell text, spacing is better done with CSS. */
    private static final String spacer = ""; /* this is best done with css */
    /** <p>Bundle holding the console's translated strings. */
    private static final String CONSOLE_BUNDLE_NAME = "net.i2p.router.web.messages";
    static {Config.setPrefix("susimail");}

    /** <p>Data structure to hold any persistent data (to store them in session dictionary). */
    private static class SessionObject implements HttpSessionBindingListener, NewMailListener {

        /** <p>SMTP port this session sends through. */
        int smtpPort;
        /** <p>The connected mailbox, null until login succeeds. */
        POP3MailBox mailbox;
        /** <p>The message caches, by folder. */
        final Map<String, MailCache> caches;
        /** <p>True while the threaded connector is fetching. */
        boolean isFetching;
        /** <p>Error from the threaded connector, null if it connected. */
        String connectError; // Set by threaded connector. Error or null
        /** <p>New messages from the last fetch, -1 until it completes. */
        int newMails = -1; // Set by threaded connector. -1 if nothing to report, 0 or more after fetch complete
        /** <p>The login user. */
        String user;
        /** <p>The login password. */
        String pass;
        /** <p>The mail server host. */
        String host;
        /** <p>Error message to show the user. */
        String error = "";
        /** <p>Info message to show the user. */
        String info = "";
        /** <p>UIDL of the draft being edited. */
        String draftUIDL; // Just convenience to pass from PSCB to P-R-G
        /**
         * <p>The login password, hashed with a per-session salt, so a settings rewrite
         * can ask the session to prove it still holds the credential. Null until a
         * login supplies a password, and null again once the mailbox is gone.
         *
         * @since 0.9.70+
         */
        private LocalPassword _localPassword;
        /**
         * <p>Settings changes this session has been refused for want of the password.
         *
         * @since 0.9.72+
         */
        private int _configFails;
        /**
         * <p>Attachments staged for this session, cleared and deleted together.
         */
        public ArrayList<Attachment> attachments; // TODO Map of UIDL to List
        /**
         * <p>P-R-G.
         */
        public boolean reallyDelete; // This is only for multi-delete. Single-message delete is handled with P-R-G
        /** <p>Path prefix for the theme's links. */
        String themePath;
        /** <p>Path prefix for the images' links. */
        String imgPath;
        /** <p>True when serving the mobile layout. */
        boolean isMobile;
        /** <p>The form nonces still accepted. */
        private final List<String> nonces;
        /** <p>How many issued nonces stay valid. */
        private static final int MAX_NONCES = 15;
        /**
         * <p>Log scoped to this session's requests.
         */
        public final Log log;
        /**
         * <p>Cached error text from the last render, to avoid repeating it.
         */
        public String lastError = "";
        /**
         * <p>Cached informational text from the last render, to avoid repeating it.
         */
        public String lastInfo = "";
        /**
         * <p>Status message slot for the session, alongside lastError and lastInfo.
         */
        public String lastNotice = "";

        /**
         * <p>Creates the session state for one browser.
         *
         * @param log the logger to report through
         */
        SessionObject(Log log) {
            nonces = new ArrayList<>(MAX_NONCES + 1);
            caches = new HashMap<>(8);
            this.log = log;
        }

        /**
         * <p>Hash and store a local password.
         *
         * @param password the plain text password to store
         * @since 0.9.70+
         */
        public void setLocalPassword(String password) {
            if (password == null || password.isEmpty()) return;
            _localPassword = LocalPassword.create(password, LocalPassword.newSalt());
            if (_localPassword == null && log.shouldWarn()) {
                log.warn("Hashing the login password for this session failed -> " +
                         "Saving the settings will not ask for it again");
            }
        }

        /**
         * <p>Verify a password against the stored hash.
         *
         * @param password the password to check
         * @return true if password matches
         * @since 0.9.70+
         */
        public boolean verifyLocalPassword(String password) {
            return _localPassword != null && _localPassword.matches(password);
        }

        /**
         * <p>Is there a password to re-authorize against? A mailbox signed into without a
         * password has none, and there the sign-in itself is the proof.
         *
         * @return true if a login password was stored for this session
         * @since 0.9.72+
         */
        boolean hasLocalPassword() {
            return _localPassword != null;
        }

        /**
         * <p>Forget the hashed login password, because the mailbox it belonged to is gone
         * and the next sign-in will supply a new one.
         *
         * @since 0.9.72+
         */
        void clearLocalPassword() {
            _localPassword = null;
        }

        /**
         * <p>How many settings changes this session has been refused for want of the
         * password.
         *
         * @return the failures counted so far
         * @since 0.9.72+
         */
        int getConfigFailures() {
            return _configFails;
        }

        /**
         * <p>Count a settings change refused for want of the password, so the check cannot
         * be worked through at leisure.
         *
         * @since 0.9.72+
         */
        void countConfigFailure() {
            _configFails++;
        }

        /**
         * <p>Forget the refused settings changes, because the account was just signed into
         * again and proved the password another way.
         *
         * @since 0.9.72+
         */
        void clearConfigFailures() {
            _configFails = 0;
        }

        /**
         * <p>No-op, nothing to do when the session is bound.
         *
         * @since 0.9.13
         */
        public void valueBound(HttpSessionBindingEvent event) { /* no-op */ }

        /**
         * <p>Called when the session attribute is removed.
         * @since 0.9.13
         */
        public void valueUnbound(HttpSessionBindingEvent event) {
            if (log.shouldDebug()) log.debug("Session unbound: " + event.getSession().getId());
            POP3MailBox mbox = mailbox;
            if (mbox != null) {
                mbox.destroy();
                mailbox = null;
            }
        }

        /**
         * <p>Handle new mail notification.
         *
         * @since 0.9.13
         */
        @Override
        public void foundNewMail(boolean yes) {
            if (!yes) {return;}
            MailCache mc = caches.get(DIR_FOLDER);
            if (mc != null) {
                String[] uidls = mc.getUIDLs();
                mc.getFolder().addElements(Arrays.asList(uidls));
            }
        }

        /**
         * <p>Record a form nonce for the session.
         *
         * @param nonce the nonce to record
         * @since 0.9.27
         */
        public void addNonce(String nonce) {
            synchronized(nonces) {
                nonces.add(0, nonce);
                if (nonces.size() > MAX_NONCES) {nonces.remove(MAX_NONCES);}
            }
        }

        /**
         * <p>Check and consume a form nonce.
         *
         * @param nonce the nonce to check
         * @return true if the nonce was issued and not yet used
         * @since 0.9.27
         */
        public boolean isValidNonce(String nonce) {
            synchronized(nonces) {return nonces.contains(nonce);}
        }

        /**
         * <p>Clear the attachment list.
         * @since 0.9.33
         */
        public void clearAttachments() {
            if (attachments != null) {attachments.clear();}
        }

        /**
         * <p>Delete attachment files.
         * @since 0.9.35
         */
        public void deleteAttachments() {
            if (attachments != null) {
                for (Attachment a : attachments) {a.deleteData();}
                attachments.clear();
            }
        }
    }

    /**
     * <p>Compares two strings, counting null as equal only to null.
     *
     * @param a one of the two strings to compare, may be null
     * @param b the string compared against a, may be null
     * @return true if both are null or both non-null and equal, so a null
     *         operand never throws
     */
    public static boolean safeEquals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /**
     * <p>Returns html string of a form button with name and label.
     *
     * @param name the button name, also used as its CSS class; some known
     *             names get extra classes or a title attribute
     * @param label the text displayed on the button
     * @return the HTML for an input type=submit element, non-null
     */
    private static String button(String name, String label) {
        StringBuilder buf = new StringBuilder(128);
        buf.append("<input type=submit name=\"").append(name).append("\" value=\"").append(label).append('"')
           .append(" class=\"").append(name);
        if (name.equals(SEND) || name.equals(CANCEL) || name.equals(DELETE_ATTACHMENT) ||
            name.equals(NEW_UPLOAD) || name.equals(SAVE_AS_DRAFT) ||  // compose page
            name.equals(SETPAGESIZE) || name.equals(SAVE))  {// config page
            buf.append(" beforePopup\"");
        } else if (name.equals(REFRESH)) {buf.append("\" id=serverRefresh");}
        else {buf.append('"');}
        if (name.equals(FIRSTPAGE) || name.equals(PREVPAGE) || name.equals(NEXTPAGE) || name.equals(LASTPAGE) ||
            name.equals(PREV) || name.equals(LIST) || name.equals(NEXT)) {
            buf.append(" title=\"").append(label).append('"');
        }
        buf.append('>');
        return buf.toString();
    }

    /**
     * <p>Returns html string of a disabled form button with name and label.
     *
     * @param name the button name, also used as its CSS class
     * @param label the text displayed on the button
     * @return the HTML for a disabled input type=submit element, non-null
     */
    private static String button2(String name, String label) {
        return "<input type=submit class=\"" + name + "\" name=\"" + name + "\" value=\"" + label + "\" disabled>";
    }

    /**
     * <p>Returns a html string of the label and two imaged links using the parameter name
     * (used for sorting buttons in folder view).
     *
     * @param name the column name this header sorts by, also the sort link's
     *             parameter value
     * @param label the text displayed in the header cell
     * @param imgPath URL prefix for the up and down arrow images
     * @param currentName the column currently sorted by; when it equals name
     *                    the active arrow is drawn as a plain image
     * @param currentOrder the current sort direction, UP (descending) or
     *                     DOWN (ascending)
     * @param page current page number, kept in the sort links
     * @param folder current folder name, kept in the sort links
     * @return the HTML markup for the header cell: the label followed by the
     *         up and down image links
     */
    private static String sortHeader(String name, String label, String imgPath,
                                     String currentName, SortOrder currentOrder, int page, String folder) {
        StringBuilder buf = new StringBuilder(128);
        buf.append(label).append("&nbsp;&nbsp;");
        // UP is reverse sort (descending). DOWN is normal sort (ascending).
        if (name.equals(currentName) && currentOrder == SortOrder.UP) {
            buf.append("<img class=\"sort selected\" src=\"").append(imgPath).append("../../images/up.svg\" alt=\"^\">\n");
        } else {
            buf.append("<a class=sort href=\"").append(myself).append("?page=").append(page).append("&amp;sort=-")
               .append(name).append("&amp;folder=").append(folder).append("\">")
               .append("<img class=sort src=\"").append(imgPath).append("../../images/up.svg\" alt=\"^\">")
               .append("</a>\n");
        }
        if (name.equals(currentName) && currentOrder == SortOrder.DOWN) {
            buf.append("<img class=\"sort selected\" src=\"").append(imgPath).append("../../images/down.svg\" alt=\"v\">");
        } else {
            buf.append("<a class=sort href=\"").append(myself).append("?page=").append(page).append("&amp;sort=")
               .append(name).append("&amp;folder=").append(folder).append("\">")
               .append("<img class=sort src=\"").append(imgPath).append("../../images/down.svg\" alt=\"v\">")
               .append("</a>");
        }
        return buf.toString();
    }

    /**
     * <p>Check whether the named submit button "was pressed" in the request.
     *
     * @param request the current HTTP request
     * @param key the button name to look up as a request parameter
     * @return true if the parameter is present; CONFIGURE and NEW_UIDL also
     *         count when sent with an empty value
     */
    private static boolean buttonPressed(RequestWrapper request, String key) {
        String value = request.getParameter(key);
        return value != null && (!value.isEmpty() || key.equals(CONFIGURE) || key.equals(NEW_UIDL));
    }
    /**
     * <p>Recursively render all mail body parts.
     *
     * 1. if type is multipart/alternative, look for preferred section and ignore others
     * 2. if type is multipart/*, recursively call all these parts
     * 3. if type is text/plain (or mail is not mime), print out
     * 4. in all other cases print out message, that part is not displayed
     *
     * @param out where the rendered part is written
     * @param mailPart the MIME part to render, recursed into for multipart
     *                 types
     * @param level is increased by recursively calling sub parts
     * @param html use html styling
     * @param allowHtml allow display of text/html parts
     */
    private static void showPart(PrintWriter out, MailPart mailPart, int level, boolean html, HtmlMode allowHtml) {
        StringBuilder buf = new StringBuilder(32*1024);
        String br = html ? "<br>\r\n" : "\r\n";

        if (html) {
            buf.append("<tr class=debugHeader style=display:none><td><table>");
            List<Map.Entry<String, String>> headerEntries = new ArrayList<>();
            for (String headerLine : mailPart.headerLines) {
                int colonIndex = headerLine.indexOf(':');
                if (colonIndex < 0) {continue;}
                String headerName = toTitleCase(headerLine.substring(0, colonIndex));
                String headerValue = headerLine.substring(colonIndex + 1).trim();

                headerName = headerName.replace("--", "&#45;&#45;").replace("<", "&lt;").replace(">", "&gt;").replace("  ", " ");
                headerValue = headerValue.replace("--", "&#45;&#45;").replace("<", "&lt;").replace(">", "&gt;").replace("  ", " ");
                headerEntries.add(new AbstractMap.SimpleEntry<>(headerName, headerValue));
            }

            headerEntries.sort(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER));

            for (Map.Entry<String, String> entry : headerEntries) {
                buf.append("<tr><td>").append(entry.getKey()).append("</td>");
                buf.append("<td>").append(entry.getValue()).append("</td></tr>\n");
            }
            buf.append("</table></td></tr>\n");
        }
        out.append(buf);
        out.flush();
        buf.setLength(0);

        if (mailPart.multipart) {
            if (mailPart.type.equals("multipart/alternative") || mailPart.type.equals("multipart/related")) {
                MailPart chosen = null;
                String preferred = html && allowHtml == HtmlMode.PREFER ? "text/html" : "text/plain";
                for (MailPart subPart : mailPart.parts) {
                    // check for multipart/related type=text/html RFC 2387
                    if (preferred.equals(subPart.type) || preferred.equals(subPart.multipart_type)) {
                        chosen = subPart;
                        break;
                    }
                }
                if (chosen == null) {
                    String backup = html && allowHtml != HtmlMode.NONE ? "text/html" : "text/plain";
                    if (!backup.equals(preferred)) {
                        for (MailPart subPart : mailPart.parts) {
                            if (backup.equals(subPart.type) || backup.equals(subPart.multipart_type)) {
                                chosen = subPart;
                                break;
                            }
                        }
                    }
                }
                if (chosen != null) {
                    showPart(out, chosen, level + 1, html, allowHtml);
                    if (html) {
                        for (MailPart subPart : mailPart.parts) {
                            if (chosen.equals(subPart)) {continue;}
                            if ("text/html".equals(subPart.type) || "text/html".equals(subPart.multipart_type)) {
                                if (allowHtml != HtmlMode.NONE) {
                                    buf.append("<tr id=toggleHtmlView class=mailbody><td colspan=2>")
                                       .append("<p class=info><a id=toggleHtmlLink href=\"").append(myself).append("?")
                                       .append(SHOW).append("=").append(Base64.encode(subPart.uidl)).append("&amp;")
                                       .append(HTML).append("=1\">").append(_t("View message as HTML")).append("</a></p>")
                                       .append("</td></tr>\n");
                                }
                            } else if ("text/plain".equals(subPart.type) || "text/plain".equals(subPart.multipart_type)) {
                                if (allowHtml != HtmlMode.NONE) {
                                    buf.append("<tr id=toggleHtmlView class=mailbody><td colspan=2>")
                                       .append("<p class=info><a id=toggleHtmlLink class=viewAsPlainText href=\"")
                                       .append(myself).append("?").append(SHOW).append("=").append(Base64.encode(subPart.uidl))
                                       .append("&amp;").append(HTML).append("=0\">").append(_t("View message as plain text"))
                                       .append("</a></p></td></tr>\n");
                                }
                            // show as attachment - if image is loaded as a CID in the iframe, we will still show it as an attachment
                            } else {showPart(out, subPart, level + 1, html, allowHtml);}
                        }
                        out.append(buf);
                        out.flush();
                        buf.setLength(0);
                    }
                    return;
                }
            }
            for (MailPart part : mailPart.parts) {showPart(out, part, level + 1, html, allowHtml);}
        } else if (mailPart.message) {
            for (MailPart part : mailPart.parts) {showPart(out, part, level + 1, html, allowHtml);}
        } else {
            boolean showBody = false;
            boolean prepareAttachment = false;
            String reason = "";
            String ident = quoteDisplay((mailPart.description != null ? mailPart.description + " " : "") +
                                     (mailPart.filename != null ? mailPart.filename + " " : "") +
                                     (mailPart.name != null ? mailPart.name + " " : "") +
                                     (mailPart.type != null ? '(' + mailPart.type + ')' : _t("unknown")));

            if (level == 0 && mailPart.version == null) {showBody = true;} // not a MIME mail, so simply print it literally
            if (!showBody && mailPart.type != null) {
                if (mailPart.type.equals("text/plain") || (html && allowHtml != HtmlMode.NONE && mailPart.type.equals("text/html"))) {
                    showBody = true;
                } else {prepareAttachment = true;}
            }
            if (reason != null && !reason.isEmpty()) {
                if (html) {buf.append("<p class=info>");}
                buf.append(reason);
                if (html) {buf.append("</p>\n");}
                reason = "";
            }

            boolean showHTMLWarning = Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_SHOW_WARNING, "true"));
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            boolean showBlockedImages = Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_SHOW_BLOCKED_IMAGES, "false"));
            String theme = ctx.getProperty(RC_PROP_THEME, DEFAULT_THEME);

            if (html && allowHtml != HtmlMode.NONE && showBody && "text/html".equals(mailPart.type) && showHTMLWarning) {
                buf.append("<tr id=privacywarn><td colspan=2><p class=info>")
                   .append(_t("To protect your privacy, SusiMail is blocking Javascript and any remote content contained in this HTML message."))
                   .append("<noscript><br>").append(_t("Enable Javascript for enhanced presentation and additional features.")).append("</noscript>")
                   .append("</p></td></tr>\n");
            }

            if (html) {
                if (!showBlockedImages) {
                    // each tally is in its own span, so a message with only tracking
                    // images, or only blocked ones, reports the one it has
                    buf.append("<tr id=blockedImages hidden><td colspan=2><p class=info><span id=webBugs hidden>")
                       .append(_t("Tracking images removed from message: {0}", "<span id=webBugCount></span>")).append("<br></span>")
                       .append("<span id=blockedImgLine hidden>")
                       .append(_t("Blocked images not displayed: {0}", "<span id=blockedImgCount></span>")).append("</span>")
                       .append("</p></td></tr>\n");
                }
                buf.append("<tr class=\"mailbody htmlView\"><td colspan=2>");
            }

            if (html && allowHtml != HtmlMode.NONE && showBody && "text/html".equals(mailPart.type)) {
                boolean enableDarkMode = Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_ENABLE_DARKMODE, "true"));
                buf.append(mailFrame(myself, mailPart, theme, enableDarkMode, showBlockedImages))
                   .append("</td></tr>\n")
                   .append("<tr class=mailbody><td colspan=2>");
            } else if (showBody) {
                String mdName = mailPart.filename;
                if (mdName == null) {mdName = mailPart.name;}
                boolean isMarkdown = mdName != null &&
                    (mdName.endsWith(".md") || mdName.endsWith(".markdown"));
                if (html) {buf.append("<p class=mailbody").append(isMarkdown ? " data-markdown" : "").append(">");}
                else if (isMarkdown) {buf.append("<tr class=mailbody data-markdown><td colspan=2>");}
                else {buf.append("<tr class=mailbody><td colspan=2>");}
                String charset = mailPart.charset;
                if (charset == null) {charset = "UTF-8";}
                try (StringWriter sw = new StringWriter();
                     Writer escaper = new EscapeHTMLWriter(sw)) {
                    Buffer ob = new OutputStreamBuffer(new DecodingOutputStream(escaper, charset));
                    mailPart.decode(0, ob);
                    ob.writeComplete(true);
                    String content = sw.toString();
                    buf.append(content);
                }
                catch(UnsupportedEncodingException uee) {
                    showBody = false;
                    reason = _t("Charset \\''{0}\\'' not supported.", quoteHTML(mailPart.charset)) + br;
                }
                catch (IOException e1) {
                    showBody = false;
                    reason += _t("Part ({0}) not shown, because of {1}", ident, e1.toString()) + br +
                              _t("Reloading the page may fix the error.");
                }
                if (html) {buf.append("</p>\n");}
            }
            if (reason != null && !reason.isEmpty()) {
                if (html) {buf.append("<p class=info>");}
                buf.append(reason);
                if (html) {buf.append("</p>\n");}
            }
            if (prepareAttachment) {
                if (html) {
                    buf.append("<hr>\n<div class=attached>");
                    String type = mailPart.type;
                    if (type != null && type.startsWith("image/")) {// we at least show images safely...
                        String name = mailPart.filename;
                        if (name == null) {
                            name = mailPart.name;
                            if (name == null) {name = mailPart.description;}
                        }
                        name = quoteDisplay(name);
                        buf.append("<img src=\"").append(myself).append('?').append(RAW_ATTACHMENT).append('=').append(mailPart.getID())
                           .append("&amp;").append(B64UIDL).append('=').append(Base64.encode(mailPart.uidl)).append("\" alt=\"").append(name).append("\">")
                           .append("<span id=imageInfo><b>").append(_t("File")).append(": ").append("</b><a target=_blank href=\"")
                           .append(myself).append('?').append(RAW_ATTACHMENT).append('=').append(mailPart.getID()).append("&amp;").append(B64UIDL)
                           .append('=').append(Base64.encode(mailPart.uidl)).append("\">").append(name).append("</a>");
                    } else if (type != null && (
                        // type list from snark
                        type.startsWith("audio/") || type.equals("application/ogg") || type.startsWith("video/") ||
                        (type.startsWith("text/") && !type.equals("text/html")) ||
                        type.equals("application/zip") || type.equals("application/x-gtar") || type.equals("application/x-zip-compressed") ||
                        type.equals("application/compress") || type.equals("application/gzip") || type.equals("application/x-7z-compressed") ||
                        type.equals("application/x-rar-compressed") || type.equals("application/x-tar") || type.equals("application/x-bzip2") ||
                        type.equals("application/pdf") || type.equals("application/x-bittorrent") ||
                        type.equals("application/pgp-encrypted") || type.equals("application/pgp-signature") ||
                        (type.equals("application/octet-stream") &&
                        ((mailPart.filename != null && mailPart.filename.endsWith(".asc")) ||
                        (mailPart.name != null && mailPart.name.endsWith(".asc")))))) {
                        buf.append("<a href=\"").append(myself).append('?').append(RAW_ATTACHMENT).append('=').append(mailPart.getID())
                           .append("&amp;").append(B64UIDL).append('=').append(Base64.encode(mailPart.uidl)).append("\">")
                           .append(_t("Download attachment {0}", ident)).append("</a>");
                    } else {
                        buf.append("<a target=_blank href=\"").append(myself).append('?').append(DOWNLOAD).append('=').append(mailPart.getID())
                           .append("&amp;").append(B64UIDL).append('=').append(Base64.encode(mailPart.uidl)).append("\">")
                           .append(_t("Download attachment {0}", ident)).append("</a>").append(" (")
                           .append(_t("File is packed into a zipfile for security reasons.")).append(')');
                    }
                    buf.append("</div>");
                }
                else {buf.append(_t("Attachment ({0}).", ident));}
            }
            buf.append("</td></tr>\n");
        }

        out.print(buf.toString());
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Capitalizes the first letter of each word.
     *
     * @param input the text to convert
     * @return the text in title case
     * @since 0.9.64+
     */
    private static String toTitleCase(String input) {
        if (input == null || input.isEmpty()) {return input;}
        return Character.toUpperCase(input.charAt(0)) + input.substring(1);
    }

    /**
     * <p>Prepare line for presentation between html tags.
     *
     * Escapes html tags
     *
     * @param line null OK
     * @return escaped string or "" for null input
     */
    static String quoteHTML(String line) {
        if (line != null) {line = DataHelper.escapeHTML(line);}
        else {line = "";}
        return line;
    }

    /**
     * <p>The draft id the compose form carries in its hidden field, taken from the
     * request parameter of the same name. Anything that is not base64 is replaced with
     * a fresh id: the value is written into an HTML attribute unescaped, so a
     * caller-chosen one carrying a quote ends the attribute and puts an event handler
     * of its own on the form, while a decodable value is limited to the base64
     * alphabet. A fresh id is also what the send path makes when it cannot decode the
     * parameter, so the compose round-trip keeps one identity either way.
     *
     * @param param the parameter as the request gave it, null or empty for a new draft
     * @param ctx supplies the random part of a generated id
     * @return base64 that decodes, never empty
     * @since 0.9.72+
     */
    static String newUIDL(String param, I2PAppContext ctx) {
        if (param != null && param.length() > 0 && Base64.decode(param) != null)
            return param;
        return Base64.encode(ctx.random().nextLong() + "drft");
    }

    /**
     * <p>Escape a label the correspondent wrote, after taking out the characters that
     * let it hide or reverse text. The list rows, the attachment labels and the
     * compose form's headers all show text from the mail, and a zero-width or
     * directional character in one of them shows the operator something other than
     * what was sent. The compose values matter twice over: on a reply they are
     * seeded from the incoming headers, so a spoofed name is handed back as if it
     * were the correspondent's own.
     *
     * @param line the mail-supplied text, may be null
     * @return the text with the invisible and directional characters removed and
     *         then escaped, never null
     * @since 0.9.72+
     */
    static String quoteDisplay(String line) {
        return quoteHTML(Mail.displayable(line));
    }

    /**
     * <p>Start of state change and button processing: handle the login form,
     * connecting to the mailbox.
     *
     * @param sessionObject the session to authenticate and store the mailbox in
     * @param request the current HTTP request carrying the login form fields
     * @param state the current state; acted on only when it is AUTH
     * @return the next state: LOADING or LIST after a successful login,
     *         otherwise the incoming state unchanged
     */
    private static State processLogin(SessionObject sessionObject, RequestWrapper request, State state) {
        if (state == State.AUTH) {
            String user = request.getParameter(USER);
            String pass = request.getParameter(PASS);
            String host = request.getParameter(HOST);
            String pop3Port = request.getParameter(POP3);
            String smtpPort = request.getParameter(SMTP);
            boolean fixedPorts = Boolean.parseBoolean(Config.getProperty(CONFIG_PORTS_FIXED, "true"));
            if (fixedPorts) {
                host = Config.getProperty(CONFIG_HOST, DEFAULT_HOST);
                pop3Port = Config.getProperty(CONFIG_PORTS_POP3, Integer.toString(DEFAULT_POP3PORT));
                smtpPort = Config.getProperty(CONFIG_PORTS_SMTP, Integer.toString(DEFAULT_SMTPPORT));
            }
            boolean doContinue = true;

            /*
             * security :(
             */
            boolean offline = buttonPressed(request, OFFLINE);
            if (buttonPressed(request, LOGIN) || offline) {

                if (user == null || user.isEmpty()) {
                    sessionObject.error += _t("Need username for authentication.") + '\n';
                    doContinue = false;
                } else {
                    user = user.trim();
                    if (user.endsWith("@mail.i2p")) {
                        sessionObject.error += _t("Do not include @mail.i2p in the username") + '\n';
                        doContinue = false;
                    }
                }

                if (pass == null || pass.isEmpty()) {
                    sessionObject.error += _t("Need password for authentication.") + '\n';
                    doContinue = false;
                } else {pass = pass.trim();}

                if (host == null || host.isEmpty()) {
                    sessionObject.error += _t("Need hostname for connect.") + '\n';
                    doContinue = false;
                } else {host = host.trim();}

                int pop3PortNo = 0;
                if (pop3Port == null || pop3Port.isEmpty()) {
                    sessionObject.error += _t("Need port number for pop3 connect.") + '\n';
                    doContinue = false;
                } else {
                    pop3Port = pop3Port.trim();
                    try {
                        pop3PortNo = Integer.parseInt(pop3Port);
                        if (pop3PortNo < 0 || pop3PortNo > 65535) {
                            sessionObject.error += _t("POP3 port number is not in range 0..65535.") + '\n';
                            doContinue = false;
                        }
                    } catch(NumberFormatException nfe) {
                        sessionObject.error += _t("POP3 port number is invalid.") + '\n';
                        doContinue = false;
                    }
                }

                int smtpPortNo = 0;
                if (smtpPort == null || smtpPort.isEmpty()) {
                    sessionObject.error += _t("Need port number for smtp connect.") + '\n';
                    doContinue = false;
                } else {
                    smtpPort = smtpPort.trim();
                    try {
                        smtpPortNo = Integer.parseInt(smtpPort);
                        if (smtpPortNo < 0 || smtpPortNo > 65535) {
                            sessionObject.error += _t("SMTP port number is not in range 0..65535.") + '\n';
                            doContinue = false;
                        }
                    } catch(NumberFormatException nfe) {
                        sessionObject.error += _t("SMTP port number is invalid.") + '\n';
                        doContinue = false;
                    }
                }

                if (doContinue) {
                    sessionObject.smtpPort = smtpPortNo;
                    state = threadedStartup(sessionObject, offline, state, host, pop3PortNo, user, pass);
                }
            }
        }
        return state;
    }

    /**
     * <p>
     * Starts one thread to load the emails from disk, and in parallel starts a second thread to connect
     * to the POP3 server (unless user clicked the 'read mail offline' at login). Either could finish first,
     * but unless the local disk cache is really big, the loading will probably finish first.
     *
     * Once the POP3 connects, it waits for the disk loader to finish, and then does the fetching of new emails.
     *
     * The user may view the local folder once the first (loader) thread is done.
     *
     * @param sessionObject the session to initialize: caches, mailbox, and
     *                      credentials are stored here
     * @param offline true to skip the POP3 connection and read only the disk
     *                cache
     * @param state the current state; ignored, always replaced
     * @param host the mail server host name to connect to
     * @param pop3PortNo the POP3 port number, 0-65535
     * @param user the mailbox user name
     * @param pass the mailbox password
     * @return LOADING if the disk load is still running, LIST if it
     *         finished, AUTH if creating the disk cache failed
     * @since 0.9.34
     */
    private static State threadedStartup(SessionObject sessionObject, boolean offline, State state,
                                         String host, int pop3PortNo, String user, String pass) {
        POP3MailBox mailbox = new POP3MailBox(host, pop3PortNo, user, pass);
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        Log log = sessionObject.log;
        MailCache mc;
        try {
            mc = new MailCache(ctx, mailbox, DIR_FOLDER, host, pop3PortNo, user, pass);
            sessionObject.caches.put(DIR_FOLDER, mc);
            MailCache mc2 = new MailCache(ctx, null, DIR_DRAFTS, host, pop3PortNo, user, pass);
            sessionObject.caches.put(DIR_DRAFTS, mc2);
            mc2 = new MailCache(ctx, null, DIR_SENT, host, pop3PortNo, user, pass);
            sessionObject.caches.put(DIR_SENT, mc2);
            mc2 = new MailCache(ctx, null, DIR_TRASH, host, pop3PortNo, user, pass);
            sessionObject.caches.put(DIR_TRASH, mc2);
            mc2 = new MailCache(ctx, null, DIR_SPAM, host, pop3PortNo, user, pass);
            sessionObject.caches.put(DIR_SPAM, mc2);
        } catch (IOException ioe) {
            log.error("Error creating disk cache", ioe);
            sessionObject.error += ioe.toString() + '\n';
            return State.AUTH;
        }

        sessionObject.mailbox = mailbox;
        sessionObject.user = user;
        sessionObject.pass = pass;
        sessionObject.host = host;
        sessionObject.reallyDelete = false;
        // Keep a salted hash of the password this session signed in with, so a
        // settings rewrite can ask the operator for it back
        sessionObject.setLocalPassword(pass);
        // The login just proved the password, so the settings check starts over
        sessionObject.clearConfigFailures();

        // Thread the loading and the server connection - either could finish first.
        // We only load the inbox here. Others are loaded on-demand in processRequest()
        // With a mix of email (10KB median, 100KB average size), about 20 emails per second per thread loaded.

        // Thread 1: mc.loadFromDisk()
        boolean ok = mc.loadFromDisk(new LoadWaiter(sessionObject, mc));

        // Thread 2: mailbox.connectToServer()
        if (offline) {
            if (log.shouldDebug()) {log.debug("OFFLINE MODE");}
        } else {
            sessionObject.isFetching = true;
            if (!mailbox.connectToServer(new ConnectWaiter(sessionObject))) {
                sessionObject.error += _t("Cannot connect") + '\n';
                sessionObject.isFetching = false;
            }
        }

        // Wait a little while so we avoid the loading page if we can
        if (ok && mc.isLoading()) {
            try {sessionObject.wait(5000);}
            catch (InterruptedException ie) {
                if (log.shouldDebug()) {log.debug("Interrupted waiting for load", ie);}
            }
        }
        state = mc.isLoading() ? State.LOADING : State.LIST;
        return state;
    }

    /**
     * <p>Callback from {@link i2p.susi.webmail.MailCache#loadFromDisk}.
     * @since 0.9.34
     */
    private static class LoadWaiter implements NewMailListener {
        /** <p>The session rendering the page. */
        private final SessionObject _so;
        /** <p>The folder being listed. */
        private final MailCache _mc;

        /**
         * <p>Waits for the mailbox to load for this session.
         *
         * @param so the session waiting on the disk load, notified when it finishes
         * @param mc the cache supplying the UIDLs that just arrived on disk
         */
        public LoadWaiter(SessionObject so, MailCache mc) {_so = so; _mc = mc;}

        /**
         * <p>Merge any newly arrived UIDLs into the folder and wake the waiter.
         */
        @Override
        /**
         * <p>Handle new mail notification.
         */
        public void foundNewMail(boolean yes) {
            synchronized(_so) {
                // Get through cache so we have the disk-only ones too
                Folder<String> f = _mc.getFolder();
                String[] uidls = _mc.getUIDLs();
                f.addElements(Arrays.asList(uidls));

                _so.notifyAll();
            }
        }
    }

    /**
     * <p>Callback from {@link i2p.susi.webmail.pop3.POP3MailBox#connectToServer}.
     * @since 0.9.34
     */
    private static class ConnectWaiter implements NewMailListener, Runnable {
        /** <p>The session waiting for the fetch. */
        private final SessionObject _so;
        /** <p>The mailbox being fetched. */
        private final POP3MailBox _mb;

        /**
         * <p>Waits for the mailbox to connect for this session.
         *
         * @param so the session waiting on the mailbox connection attempt
         */
        public ConnectWaiter(SessionObject so) {_so = so; _mb = _so.mailbox;}

        @Override
        /** <p>Run this way if already connected. */
        public void run() {foundNewMail(true);}

        @Override
        /**
         * <p>Wake the waiting page when mail arrives.
         *
         * @param connected true if the connection to the server succeeded,
         *                  false to record the connection error instead
         */
        public void foundNewMail(boolean connected) {
            MailCache mc = null;
            boolean found = false;
            Log log = _so.log;
            if (connected) {
                // We do this whether new mail was found or not,
                // because we may already have UIDLs in the MailCache to fetch
                synchronized(_so) {
                    mc = _so.caches.get(DIR_FOLDER);
                    if (mc == null) {_so.error += "Internal error, no folder\n"; return;}
                    long end = System.currentTimeMillis() + 5000;
                    while (mc.isLoading() && System.currentTimeMillis() < end) {
                        try {_so.wait(end - System.currentTimeMillis());}
                        catch (InterruptedException ie) {
                            if (log.shouldDebug()) {
                                log.debug("Interrupted waiting for the folder to load", ie);
                            }
                            return;
                        }
                    }
                }
                if (log.shouldDebug()) {log.debug("Folder cache finished loading");}
                // fetch the mail outside the lock
                // TODO, would be better to add each email as we get it
                found = mc.getMail(MailCache.FetchMode.HEADER);
            }
            synchronized(_so) {
                if (!connected) {
                    String error = _mb.lastError();
                    if (error.isEmpty()) {error = _t("Error connecting to server");}
                    _so.connectError = error;
                    log.warnThrottled("pop3check", "Checking for new mail failed -> " + error);
                } else if (!found) {
                    if (log.shouldInfo()) log.info("No new emails");
                    _so.newMails = 0;
                    _so.connectError = null;
                } else if (mc != null) {
                    String[] uidls = mc.getUIDLs();
                    int added = mc.getFolder().addElements(Arrays.asList(uidls));
                    _so.newMails = added;
                    _so.connectError = null;
                    if (log.shouldInfo()) log.info("Added " + added + " new emails");
                } else {
                    if (log.shouldWarn())
                        log.warn("New mail was found but the mail cache is gone -> The messages cannot be listed");
                }
                _mb.setNewMailListener(_so);
                _so.isFetching = false;
                _so.notifyAll();
            }
        }
    }

    /**
     * <p>End the session and show the login page.
     *
     * @param sessionObject the session to invalidate and disconnect on logout
     * @param request the current HTTP request
     * @param isPOST true for a POST request; logout is only honored then
     * @param state the current state; replaced by AUTH on logout
     * @return the next state: AUTH after a logout, otherwise the incoming
     *         state unchanged
     */
    private static State processLogout(SessionObject sessionObject, RequestWrapper request, boolean isPOST, State state) {
        Log log = sessionObject.log;
        if (buttonPressed(request, LOGOUT) && isPOST) {
            if (log.shouldDebug()) log.debug("LOGOUT, REMOVING SESSION");
            HttpSession session = request.getSession();
            session.removeAttribute("sessionObject");
            session.invalidate();
            POP3MailBox mailbox = sessionObject.mailbox;
            if (mailbox != null) {
                mailbox.destroy();
                sessionObject.mailbox = null;
                sessionObject.caches.clear();
            }
            state = State.AUTH;
        } else if (state == State.AUTH  &&
            !buttonPressed(request, CANCEL) && !buttonPressed(request, SAVE) &&
            !buttonPressed(request, LOGIN) &&
            (isPOST || request.getParameter(CURRENT_FOLDER) != null ||
            request.getParameter(B64UIDL) != null ||
            request.getParameter(NEW_UIDL) != null ||
            request.getParameter(CUR_PAGE) != null)) {
            // AUTH will be passed in if mailbox is null
            // Check previous state
            if (log.shouldDebug()) {log.debug("Lost connection, previous state was " + request.getParameter(DEBUG_STATE));}
        }
        return state;
    }

    /**
     * <p>Process all buttons, which possibly change internal state.
     * Also processes ?show=x for a GET.
     *
     * @param sessionObject the current session with the mailbox and caches
     * @param request the current HTTP request
     * @param isPOST disallow button pushes if false
     * @param state the current state, replaced when a button changes it
     * @return the next state to render, never null
     */
    private static State processStateChangeButtons(SessionObject sessionObject, RequestWrapper request,
                                                   boolean isPOST, State state) {
        /*
         * LOGIN/LOGOUT
         */
        if (isPOST) {state = processLogin(sessionObject, request, state);}

        state = processLogout(sessionObject, request, isPOST, state);
        if (state == State.AUTH) {return state;}

        // if loading, we can't get to states LIST/SHOW or it will block
        for (MailCache mc : sessionObject.caches.values()) {
            if (mc.isLoading()) {return State.LOADING;}
        }
        Log log = sessionObject.log;

        /*
         * compose dialog
         * NEW_SUBJECT may be empty but will be non-null
         */
        if (isPOST && request.getParameter(NEW_SUBJECT) != null) {
            // We have to make sure to get the state right even if
            // the user hit the back button previously
            if (buttonPressed(request, SEND) || buttonPressed(request, SAVE_AS_DRAFT)) {
                // always save as draft before sending
                String uidl = Base64.decodeToString(request.getParameter(NEW_UIDL));
                if (uidl == null) {uidl = I2PAppContext.getGlobalContext().random().nextLong() + "drft";}
                StringBuilder draft = composeDraft(sessionObject, request);
                boolean ok = saveDraft(sessionObject, uidl, draft);
                if (ok) {sessionObject.deleteAttachments();}
                if (ok && buttonPressed(request, SAVE_AS_DRAFT)) {sessionObject.info += _t("Draft saved.") + '\n';}
                else if (ok && buttonPressed(request, SEND)) {
                    MailCache toMC = sessionObject.caches.get(DIR_DRAFTS);
                    Draft mail = toMC != null ? (Draft) toMC.getMail(uidl, MailCache.FetchMode.CACHE_ONLY) : null;
                    if (mail != null) {
                        if (log.shouldDebug()) log.debug("Send mail: " + uidl);
                        ok = sendMail(sessionObject, mail);
                    } else {
                        ok = false; // couldn't read it back in?
                        sessionObject.error += _t("Unable to save mail.") + '\n';
                        if (log.shouldDebug()) {log.debug("Draft readback fail: " + uidl);}
                    }
                }
                if (ok) {
                    // If we have a reference UIDL, go back to that
                    if (request.getParameter(B64UIDL) != null && buttonPressed(request, SEND)) {state = State.SHOW;}
                    else {state = State.LIST;}
                } else {state = State.NEW;}
                if (log.shouldDebug()) {log.debug("State after save as draft: " + state);}
            } else if (buttonPressed(request, CANCEL)) {
                // If we have a reference UIDL, go back to that
                if (request.getParameter(B64UIDL) != null) {state = State.SHOW;}
                else {state = State.LIST;}
                if (buttonPressed(request, DRAFT_EXISTS)) {sessionObject.clearAttachments();}
                else {sessionObject.deleteAttachments();}
            }
        }

        /*
         * message dialog or config
         * Do not go through here if we were originally in NEW (handled above)
         */
        else if (isPOST) {
            if (buttonPressed(request, LIST) ||
                buttonPressed(request, PREVPAGE) ||
                buttonPressed(request, NEXTPAGE) ||
                buttonPressed(request, FIRSTPAGE) ||
                buttonPressed(request, LASTPAGE) ||
                buttonPressed(request, SETPAGESIZE) ||
                buttonPressed(request, MARKALL) ||
                buttonPressed(request, CLEAR) ||
                buttonPressed(request, INVERT) ||
                buttonPressed(request, SORT) ||
                buttonPressed(request, REFRESH)) {
                state = State.LIST;
            } else if (buttonPressed(request, PREV) ||
                       buttonPressed(request, NEXT) ||
                       buttonPressed(request, SAVE_AS)) {
                state = State.SHOW;
            } else if (buttonPressed(request, DELETE) ||
                       buttonPressed(request, REALLYDELETE) ||
                       buttonPressed(request, MOVE_TO)) {
                if (request.getParameter(B64UIDL) != null) {state = State.SHOW;}
                else {state = State.LIST;}
            } else if (buttonPressed(request, CANCEL)) {
                if (request.getParameter(B64UIDL) != null) {state = State.SHOW;}
            } else if (buttonPressed(request, SWITCH_TO)) {
                    state = State.LIST;
                    sessionObject.reallyDelete = false;
            }
        } else if (buttonPressed(request, DOWNLOAD) ||
                   buttonPressed(request, RAW_ATTACHMENT) ||
                   buttonPressed(request, CID_ATTACHMENT)) {state = State.SHOW;} // GET params
        else if (buttonPressed(request, DRAFT_ATTACHMENT)) {state = State.NEW;} // GET params

        // buttons on both folder and message dialog
        if (isPOST && buttonPressed(request, NEW)) {state = State.NEW;}

        boolean reply = false;
        boolean replyAll = false;
        boolean forward = false;

        if (buttonPressed(request, REPLY)) {reply = true;}
        else if (buttonPressed(request, REPLYALL)) {replyAll = true;}
        else if (buttonPressed(request, FORWARD)) {forward = true;}
        if (reply || replyAll || forward) {
            state = State.NEW;
            // Try to find message. The state was set to NEW just above, so this is
            // never the list page and its checked items are not in this request:
            // the reply and forward buttons carry the message themselves.
            String uidl = Base64.decodeToString(request.getParameter(B64UIDL));

            if (uidl != null) {
                MailCache mc = getCurrentMailCache(sessionObject, request);
                Mail mail = (mc != null) ? mc.getMail(uidl, MailCache.FetchMode.ALL) : null;
                // Extract original sender from Reply-To: or From:
                MailPart part = mail != null ? mail.getPart() : null;
                if (part != null) {
                    StringBuilderWriter text = new StringBuilderWriter();
                    String to = null;
                    String cc = null;
                    String bcc = null;
                    String subject = null;
                    List<Attachment> attachments = null;
                    if (reply || replyAll) {
                        if (mail.reply != null && Mail.validateAddress(mail.reply)) {to = mail.reply;}
                        else if (mail.sender != null && Mail.validateAddress(mail.sender)) {to = mail.sender;}
                        else {to = "";}
                        subject = mail.subject;
                        if (!(subject.startsWith("Re:") || subject.startsWith("re:") ||
                              subject.startsWith("RE:") || subject.startsWith(_t("Re:")))) {
                            subject = _t("Re:") + ' ' + subject;
                        }
                        try (PrintWriter pw = new PrintWriter(text);
                             StringBuilderWriter text2 = new StringBuilderWriter();
                             PrintWriter pw2 = new PrintWriter(text2)) {
                            pw.println(_t("On {0} {1} wrote:", mail.formattedDate + " UTC", to));
                            showPart(pw2, part, 0, TEXT_ONLY, HtmlMode.NONE);
                            pw2.flush();
                            String[] lines = DataHelper.split(text2.toString(), "\r\n");
                            for (int i = 0; i < lines.length; i++) {pw.println("> " + lines[i]);}
                            pw.flush();
                        }
                    }
                    if (replyAll) {
                        /*
                         * extract additional recipients and dedup
                         */
                        String us = '<' + sessionObject.user + '@' + Config.getProperty(CONFIG_SENDER_DOMAIN, "mail.i2p") + '>';
                        StringBuilder buf = new StringBuilder();
                        if (mail.to != null) {
                            String pad = !to.isEmpty() ? ", " : "";
                            for (String s : mail.to) {
                                if (s.equals(us) || s.equals(to)) {continue;}
                                buf.append(pad).append(s);
                                pad = ", ";
                            }
                            if (buf.length() > 0) {to += buf.toString();}
                        }
                        if (mail.cc != null) {
                            buf.setLength(0);
                            String pad = "";
                            for (String s : mail.cc) {
                                if (s.equals(us)) {continue;}
                                buf.append(pad).append(s);
                                pad = ", ";
                            }
                            if (buf.length() > 0) {cc = buf.toString();}
                        }
                    }
                    I2PAppContext ctx = I2PAppContext.getGlobalContext();
                    if (forward) {
                        List<MailPart> parts = part.parts;
                        if (!parts.isEmpty()) {
                            // Copy each valid attachment from the mail to a file
                            // in Drafts/attachments and add to list
                            // This is similar to the add attachment code in processComposeButtons()
                            attachments = new ArrayList<>(parts.size());
                            MailCache drafts = sessionObject.caches.get(DIR_DRAFTS);
                            for (MailPart mp : parts) {
                                if (mp.name == null || mp.type == null) {
                                    if (log.shouldDebug()) {log.debug("Skipping forwarded attachment: " + mp);}
                                    continue;
                                }
                                String temp = "susimail-attachment-" + ctx.random().nextLong();
                                File f;
                                if (drafts != null) {f = new File(drafts.getAttachmentDir(), temp);}
                                else {f = new File(ctx.getTempDir(), temp);}
                                Buffer out = new FileBuffer(f);
                                boolean ok = false;
                                try {
                                    mp.decode(0, out);
                                    ok = true;
                                    attachments.add(new Attachment(mp.name, mp.type, mp.encoding, f));
                                } catch (IOException e) {
                                    sessionObject.error += _t("Error reading uploaded file: {0}", e.getMessage()) + '\n';
                                } finally {out.writeComplete(ok);}
                            }
                        } else if ("text/html".equals(part.type)) {
                            // HTML-only email, add as attachment
                            attachments = new ArrayList<>(1);
                            MailCache drafts = sessionObject.caches.get(DIR_DRAFTS);
                            String temp = "susimail-attachment-" + ctx.random().nextLong();
                            File f;
                            if (drafts != null) {f = new File(drafts.getAttachmentDir(), temp);}
                            else {f = new File(ctx.getTempDir(), temp);}
                            Buffer out = new FileBuffer(f);
                            boolean ok = false;
                            try {
                                part.decode(0, out);
                                ok = true;
                                attachments.add(new Attachment("email.html", part.type, part.encoding, f));
                            } catch (IOException e) {
                                sessionObject.error += _t("Error reading uploaded file: {0}", e.getMessage()) + '\n';
                            } finally {out.writeComplete(ok);}
                        }
                        subject = mail.subject;
                        if (!(subject.startsWith("Fwd:") ||
                              subject.startsWith("fwd:") ||
                              subject.startsWith("FWD:") ||
                              subject.startsWith("Fw:") ||
                              subject.startsWith("fw:") ||
                              subject.startsWith("FW:") ||
                              subject.startsWith(_t("Fwd:")))) {
                            subject = _t("Fwd:") + ' ' + subject;
                        }
                        String sender = null;
                        if (mail.reply != null && Mail.validateAddress(mail.reply)) {sender = Mail.getAddress(mail.reply);}
                        else if (mail.sender != null && Mail.validateAddress(mail.sender)) {sender = Mail.getAddress(mail.sender);}

                        try (PrintWriter pw = new PrintWriter(text)) {
                            pw.println();
                            pw.println();
                            pw.println();
                            pw.println("---- " + _t("begin forwarded mail") + " ----");
                            pw.println("From: " + sender);
                            if (mail.to != null && mail.to.length > 0) {Mail.appendRecipients(pw, mail.to, "To: ");}
                            if (mail.cc != null && mail.cc.length > 0) {Mail.appendRecipients(pw, mail.cc, "Cc: ");}
                            if (mail.dateString != null) {pw.print("Date: " + mail.dateString);}
                            pw.println();
                            showPart(pw, part, 0, TEXT_ONLY, HtmlMode.NONE);
                            pw.println("----  " + _t("end forwarded mail") + "  ----");
                            pw.flush();
                        }
                    }
                    // Store as draft here, put draft UIDL in sessionObject,
                    // then P-R-G in processRequest()
                    StringBuilder draft = composeDraft(sessionObject, null, to, cc, bcc, subject, text.toString(), attachments);
                    String draftuidl = ctx.random().nextLong() + "drft";
                    boolean ok = saveDraft(sessionObject, draftuidl, draft);
                    if (ok) {sessionObject.draftUIDL = draftuidl;}
                    else {
                        sessionObject.error += _t("Unable to save mail.") + '\n';
                        log.error("Unable to save as draft: " + draftuidl);
                    }
                    state = State.NEW;
                }
                else {sessionObject.error += _t("Could not fetch mail body.") + '\n';} // part != null
            } // uidl != null
        } // reply/fwd

        // Set state if unknown
        if (state == null) {
            if (request.getParameter(CONFIG_TEXT) != null || buttonPressed(request, CONFIGURE)) {
                // Reading the settings is open to every session, the login page's own
                // Settings link included; the save is what asks for proof.
                state = State.CONFIG;
            }
            else if (request.getParameter(SHOW) != null) {state = State.SHOW;}
            else if (request.getParameter(NEW_UIDL) != null) {state = State.NEW;}
            else {state = State.LIST;}
        }

        /*
         * folder view
         * SHOW is the one parameter that's a link, not a button, so we allow it for GET
         */
        if (state == State.LIST || state == State.SHOW) {
            /*
             * check if user wants to view a message
             */
            String show = request.getParameter(SHOW);
            if (show != null && !show.isEmpty()) {
                // This is the I2P Base64, not the encoder
                String uidl = Base64.decodeToString(show);
                if (uidl != null) {state = State.SHOW;}
                else {sessionObject.error += _t("Message id not valid.") + '\n';}
            }
        }
        return state;
    }

    /**
     * <p>Returns e.g. 3,5 for ?check3=1&amp;check5=1 (or POST equivalent).
     *
     * @param request the current HTTP request, scanned for checkN parameters
     *                set to 1
     * @return non-null List of Base64 UIDLs, or attachment numbers as Strings
     */
    private static List<String> getCheckedItems(RequestWrapper request) {
        return checkedItems(request.getParameterNames(), request::getParameter);
    }

    /**
     * <p>The checkN parameters that are set to 1, split out of the request so it can
     * be answered without one.
     * <p>
     * The value is compared with the constant on the left because a name can be
     * enumerated and still have no value: the XSS filter drops a value that fails
     * its character whitelist and returns null for it, while the name stays in the
     * list, and dereferencing that killed the page with a 500.
     *
     * @param names the parameter names, as the request enumerates them
     * @param values the value of one parameter, or null if it has none or its value
     *               was dropped
     * @return non-null List of Base64 UIDLs, or attachment numbers as Strings
     * @since 0.9.72+
     */
    static List<String> checkedItems(Enumeration<String> names, Function<String, String> values) {
        List<String> rv = new ArrayList<>(8);
        while (names.hasMoreElements()) {
            String parameter = names.nextElement();
            if (parameter.startsWith("check") && "1".equals(values.apply(parameter))) {
                String item = parameter.substring(5);
                rv.add(item);
            }
        }
        return rv;
    }

    /**
     * <p>Handle the common folder and message buttons.
     *
     * @param sessionObject the current session, whose mailbox is reconnected
     *                      on refresh
     * @param request the current HTTP request
     * @param state the current state, returned unless the connection is lost
     * @return the state to render next: {@link State#AUTH} if the connection
     *         was lost, otherwise the incoming state unchanged
     */
    private static State processGenericButtons(SessionObject sessionObject, RequestWrapper request, State state) {
        if (buttonPressed(request, REFRESH)) {
            POP3MailBox mailbox = sessionObject.mailbox;
            if (mailbox == null) {
                sessionObject.error += _t("Internal error, lost connection.") + '\n';
                return State.AUTH;
            }
            if (sessionObject.isFetching) {return state;} // shouldn't happen, button disabled
            Log log = sessionObject.log;
            sessionObject.isFetching = true;
            ConnectWaiter cw = new ConnectWaiter(sessionObject);
            if (mailbox.connectToServer(cw)) { /* ignored */ } // mailbox will callback to cw
            else {
                sessionObject.error += _t("Cannot connect") + '\n';
                sessionObject.isFetching = false;
            }
            try {sessionObject.wait(3000);} // wait if it's going to be quick
            catch (InterruptedException ie) {
                if (log.shouldDebug()) {log.debug("Interrupted waiting for connect", ie);}
            }
        }
        return state;
    }

    /**
     * <p>Process buttons of compose message dialog
     * This must be called BEFORE processStateChangeButtons so we can add the attachment before SEND.
     *
     * @param sessionObject the current session; uploaded attachments are
     *                      stored in its attachments list
     * @param request the current HTTP request, read for the uploaded file and
     *                the draft UIDL
     * @return NEW if an attachment was uploaded or deleted, null otherwise
     */
    private static State processComposeButtons(SessionObject sessionObject, RequestWrapper request) {
        State state = null;
        String filename = request.getFilename(NEW_FILENAME);
        // We handle an attachment whether sending or uploading
        if (filename != null && !filename.isEmpty() &&
            (buttonPressed(request, NEW_UPLOAD) || buttonPressed(request, SEND) || buttonPressed(request, SAVE_AS_DRAFT))) {
            int i = filename.lastIndexOf('/');
            if (i != - 1) {filename = filename.substring(i + 1);}
            i = filename.lastIndexOf('\\');
            if (i != -1) {filename = filename.substring(i + 1);}
            if (!filename.isEmpty()) {
                InputStream in = null;
                OutputStream out = null;
                I2PAppContext ctx = I2PAppContext.getGlobalContext();
                String temp = "susimail-attachment-" + ctx.random().nextLong();
                File f;
                MailCache drafts = sessionObject.caches.get(DIR_DRAFTS);
                if (drafts != null) {f = new File(drafts.getAttachmentDir(), temp);} // preferably save across restarts
                else {f = new File(ctx.getTempDir(), temp);}
                try {
                    in = request.getInputStream(NEW_FILENAME);
                    if (in == null) {throw new IOException("no stream");}
                    out = new SecureFileOutputStream(f);
                    DataHelper.copy(in, out);
                    // The browser names the part's type, and that value is stored in the
                    // draft record and sent as the part's Content-Type, so it has to be a
                    // type. A null (no part header at all) becomes the default binary type
                    // rather than a null pointer below.
                    String contentType = MailPart.sanitizeContentType(request.getContentType(NEW_FILENAME));
                    String encodeTo;
                    String ctlc = contentType.toLowerCase(Locale.US);
                    if (ctlc.startsWith("text/")) {
                        encodeTo = "quoted-printable";
                        // Is this a better guess than the platform encoding?
                        // Either is a better guess than letting the receiver interpret it as ISO-8859-1
                        if (!ctlc.contains("charset=")) {contentType += "; charset=utf-8";}
                    } else {encodeTo = "base64";}
                    Encoding encoding = EncodingFactory.getEncoding(encodeTo);
                    if (encoding != null) {
                        if (sessionObject.attachments == null) {sessionObject.attachments = new ArrayList<>();}
                        sessionObject.attachments.add(new Attachment(filename, contentType, encodeTo, f));
                        // Save the draft
                        String uidl = Base64.decodeToString(request.getParameter(NEW_UIDL));
                        if (uidl != null) {
                            StringBuilder draft = composeDraft(sessionObject, request);
                            saveDraft(sessionObject, uidl, draft);
                        }
                    } else {sessionObject.error += _t("No Encoding found for {0}", encodeTo) + '\n';}
                } catch (IOException e) {
                    sessionObject.error += _t("Error reading uploaded file: {0}", e.getMessage()) + '\n';
                    f.delete();
                } finally {
                    if (in != null) {
                        try {in.close();}
                        catch (IOException ioe) { /* ignored */ }
                    }
                    if (out != null) {
                        try {out.close();}
                        catch (IOException ioe) { /* ignored */ }
                    }
                }
            }
            state = State.NEW;
        }
        else if (sessionObject.attachments != null && buttonPressed(request, DELETE_ATTACHMENT)) {
            boolean deleted = false;
            for (String item : getCheckedItems(request)) {
                try {
                    int n = Integer.parseInt(item);
                    for (int i = 0; i < sessionObject.attachments.size(); i++) {
                        Attachment attachment = sessionObject.attachments.get(i);
                        if (attachment.id == n) {
                            sessionObject.attachments.remove(i);
                            attachment.deleteData();
                            deleted = true;
                            break;
                        }
                    }
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
            if (deleted) {// Save the draft or else the attachment comes back
                String uidl = Base64.decodeToString(request.getParameter(NEW_UIDL));
                if (uidl != null) {
                    StringBuilder draft = composeDraft(sessionObject, request);
                    saveDraft(sessionObject, uidl, draft);
                }
            }
            state = State.NEW;
        }
        return state;
    }

    /**
     * <p>Process buttons of message view.
     *
     * @param sessionObject the current session, used to locate the mail cache
     *                      for delete and move
     * @param showUIDL the UIDL of the message being shown, returned unchanged
     *                 when no button takes effect
     * @param request the current HTTP request
     * @return the next UIDL to see if PREV or NEXT was pushed, or null if
     *         REALLYDELETE was pushed, or showUIDL, or "delete" if DELETE was
     *         pushed. If null, next state should be LIST.
     */
    private static String processMessageButtons(SessionObject sessionObject, String showUIDL, RequestWrapper request) {
        if (buttonPressed(request, PREV)) {
            String b64UIDL = request.getParameter(PREV_B64UIDL);
            String uidl = Base64.decodeToString(b64UIDL);
            return uidl;
        }

        if (buttonPressed(request, NEXT)) {
            String b64UIDL = request.getParameter(NEXT_B64UIDL);
            String uidl = Base64.decodeToString(b64UIDL);
            return uidl;
        }

        if (buttonPressed(request, DELETE)) {
            MailCache mc = getCurrentMailCache(sessionObject, request);
            if (mc != null && mc.getFolderName().equals(DIR_TRASH)) {
                // Delete from Trash does not require confirmation
                mc.delete(showUIDL);
                mc.getFolder().removeElement(showUIDL);
                return null;
            }
            // processRequest() will P-R-G to &delete=1
            // We do not keep this indication in the session object.
            return DELETE;
        }

        if (buttonPressed(request, REALLYDELETE)) {
            MailCache mc = getCurrentMailCache(sessionObject, request);
            if (mc != null) {
                mc.delete(showUIDL);
                mc.getFolder().removeElement(showUIDL);
            }
            return null;
        }

        if (buttonPressed(request, MOVE_TO)) {
            String uidl = Base64.decodeToString(request.getParameter(B64UIDL));
            String from = request.getParameter(CURRENT_FOLDER);
            String to = request.getParameter(NEW_FOLDER);
            if (uidl != null && from != null && to != null) {
                MailCache fromMC = sessionObject.caches.get(from);
                MailCache toMC = sessionObject.caches.get(to);
                if (fromMC != null && toMC != null) {
                    waitForLoad(sessionObject, fromMC);
                    waitForLoad(sessionObject, toMC);
                    if (fromMC.moveTo(uidl, toMC)) {return null;} // success
                }
            }
            sessionObject.error += "Failed move to " + to + '\n';
        }
        return showUIDL;
    }

    /**
     * <p>Process download link in message view.
     *
     * @param sessionObject the current session, used to locate the mail cache
     * @param showUIDL the UIDL of the message whose attachment is requested
     * @param request the current HTTP request, read for the download or
     *                attachment parameter
     * @param response the response the attachment or the 404 error is written
     *                 to
     * @return If true, we sent an attachment or 404, do not send any other
     *         response
     */
    private static boolean processDownloadLink(SessionObject sessionObject, String showUIDL,
                                               RequestWrapper request, HttpServletResponse response) {
        String str = request.getParameter(DOWNLOAD);
        boolean isRaw = false;
        boolean isCID = false;
        if (str == null) {
            str = request.getParameter(RAW_ATTACHMENT);
            if (str == null) {
                str = request.getParameter(CID_ATTACHMENT);
                isCID = true;
            }
            isRaw = true;
        }
        if (str != null) {
            try {
                MailCache mc = getCurrentMailCache(sessionObject, request);
                Mail mail = (mc != null) ? mc.getMail(showUIDL, MailCache.FetchMode.ALL) : null;
                MailPart part = null;
                if (mail != null) {
                    if (isCID) {
                        // strip @ part, see RFC 2045
                        // https://stackoverflow.com/questions/39577386/the-precise-format-of-content-id-header
                        int idx = str.indexOf('@');
                        if (idx > 0) {str = str.substring(0, idx);}
                        part = getMailPartFromID(mail.getPart(), str);
                    } else {
                        int id = Integer.parseInt(str);
                        part = getMailPartFromID(mail.getPart(), id);
                    }
                }
                if (part != null && sendAttachment(sessionObject, part, response, isRaw)) {return true;}
            } catch(NumberFormatException nfe) { /* ignored */ }
            // error if we get here
            try {response.sendError(404, _t("Attachment not found."));}
            catch (IOException ioe) { /* ignored */ }
            return true;
        }
        return false;
    }

   /**
    * <p>Process thumbnail link in compose view
    * Draft attachments are stored in the SessionObject and identified by hashcode only.
    *
    * @param sessionObject the current session, whose attachment list is
    *                      searched for the id
    * @param request the current HTTP request, read for the draft attachment
    *                id
    * @param response the response the attachment bytes or the 404 error are
    *                 written to
    * @since 0.9.62
    */
    private static void processDraftAttachmentLink(SessionObject sessionObject,
                                                   RequestWrapper request, HttpServletResponse response) {
        String str = request.getParameter(DRAFT_ATTACHMENT);
        if (str != null) {
            InputStream in = null;
            OutputStream out = null;
            try {
                if (sessionObject.attachments != null) {
                    int hc = Integer.parseInt(str);
                    for (Attachment att : sessionObject.attachments) {
                        if (hc == att.id) {
                            String ct = att.getContentType();
                            if (ct != null) {response.setContentType(ct);}
                            response.setContentLength((int) att.getSize());
                            response.setHeader("Cache-Control", "private, max-age=3600");
                            in = att.getData();
                            out = response.getOutputStream();
                            DataHelper.copy(in, out);
                            return;
                        }
                    }
                }
            } catch (NumberFormatException nfe) { /* ignored */ }
            catch (IOException ioe) { /* ignored */ }
            finally {
                if (in != null) {
                    try {in.close();}
                    catch (IOException ioe) { /* ignored */ }
                }
                if (out != null) {
                    try {out.close();}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
        }
        try {response.sendError(404, _t("Attachment not found."));} // error if we get here
        catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Process save-as link in message view.
     *
     * @param sessionObject the current session, used to locate the mail cache
     * @param showUIDL the UIDL of the message to save
     * @param request the current HTTP request, read for the save-as parameter
     * @param response the response the file or the 404 error is written to
     * @return If true, we sent the file or 404, do not send any other
     *         response
     * @since 0.9.18
     */
    private static boolean processSaveAsLink(SessionObject sessionObject, String showUIDL,
                                             RequestWrapper request, HttpServletResponse response) {
        String str = request.getParameter(SAVE_AS);
        if (str == null) {return false;}
        MailCache mc = getCurrentMailCache(sessionObject, request);
        Mail mail = (mc != null) ? mc.getMail(showUIDL, MailCache.FetchMode.ALL) : null;
        if (mail != null) {
            if (sendMailSaveAs(sessionObject, mail, response)) {return true;}
        }
        // error if we get here
        sessionObject.error += _t("Message not found.");
        try {response.sendError(404, _t("Message not found."));}
        catch (IOException ioe) { /* ignored */ }
        return true;
    }

    /**
     * <p>Find the part with the given id, recursively.
     *
     * @param part the root part to search, may be null
     * @param id as retrieved from getID()
     * @return the part with that id, or null if part is null or no sub-part
     *         matches
     */
    private static MailPart getMailPartFromID(MailPart part, int id) {
        if (part == null) {return null;}
        if (part.getID() == id) {return part;}
        if (part.multipart || part.message) {
            for (MailPart p : part.parts) {
                MailPart subPart = getMailPartFromID(p, id);
                if (subPart != null) {return subPart;}
            }
        }
        return null;
    }

    /**
     * <p>Find the part with the given content-id, recursively.
     *
     * @param part the root part to search, may be null
     * @param id a content-id, without the surrounding &lt;&gt; or trailing @ part
     * @return the part with that content-id, or null if part is null or no
     *         sub-part matches
     * @since 0.9.62
     */
    private static MailPart getMailPartFromID(MailPart part, String id) {
        if (part == null) {return null;}
        if (id.equals(part.cid)) {return part;}
        if (part.cid != null) {
            // strip @ and try again,
            int idx = part.cid.indexOf('@');
            if (idx > 0) {
                if (id.equals(part.cid.substring(0, idx))) {return part;}
            }
        }
        if (part.multipart || part.message) {
            for (MailPart p : part.parts) {
                MailPart subPart = getMailPartFromID(p, id);
                if (subPart != null) {return subPart;}
            }
        }
        return null;
    }

    /**
     * <p>Process buttons of folder view.
     *
     * @param sessionObject the current session; error and info messages and
     *                      the reallyDelete flag are updated here
     * @param page the current page number, 1-based
     * @param request the current HTTP request
     * @return the page to display next, unchanged unless a paging button was
     *         pressed
     */
    private static int processFolderButtons(SessionObject sessionObject, int page, RequestWrapper request) {
        if (buttonPressed(request, PREVPAGE)) {
            String sp = request.getParameter(PREV_PAGE_NUM);
            if (sp != null) {
                try {
                    page = Integer.parseInt(sp);
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        }
        else if (buttonPressed(request, NEXTPAGE)) {
            String sp = request.getParameter(NEXT_PAGE_NUM);
            if (sp != null) {
                try {
                    page = Integer.parseInt(sp);
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        }
        else if (buttonPressed(request, FIRSTPAGE)) {
            page = 1;
        }
        else if (buttonPressed(request, LASTPAGE)) {
            Folder<String> folder = getCurrentFolder(sessionObject, request);
            page = (folder != null) ? folder.getPages() : 1;
        } else if (buttonPressed(request, DELETE) ||
                   buttonPressed(request, REALLYDELETE)) {
            List<String> b64uidls = getCheckedItems(request);
            int m = b64uidls.size();
            if (m > 0) {
                MailCache mc = getCurrentMailCache(sessionObject, request);
                if (mc == null) {
                    sessionObject.error += "Internal error, no folder\n";
                    sessionObject.reallyDelete = false;
                } else if (mc.getFolderName().equals(DIR_TRASH) || buttonPressed(request, REALLYDELETE)) {
                    // Delete from Trash does not require confirmation
                    List<String> toDelete = new ArrayList<>(m);
                    for (String b64UIDL : b64uidls) {
                        String uidl = Base64.decodeToString(b64UIDL); // This is the I2P Base64, not the encoder
                        if (uidl != null) {toDelete.add(uidl);}
                    }
                    int numberDeleted = toDelete.size();
                    if (numberDeleted > 0) {
                        mc.delete(toDelete);
                        mc.getFolder().removeElements(toDelete);
                        sessionObject.info += ' ' + ngettext("1 message deleted.", "{0} messages deleted.", numberDeleted);
                    } else {sessionObject.error += ' ' + _t("No messages marked for deletion.") + '\n';}
                    sessionObject.reallyDelete = false;
                } else {sessionObject.reallyDelete = true;} // show 'really delete' message
            } else {
                sessionObject.reallyDelete = false;
                sessionObject.error += ' ' + _t("No messages marked for deletion.") + '\n';
            }
        } else if (buttonPressed(request, CLEAR)) {sessionObject.reallyDelete = false;}

        return page;
    }

    /**
     * <p>Applies the sort buttons found in the request.
     *
     * @param sessionObject the session to update
     * @param request the request to read
     */
    private static void processSortingButtons(SessionObject sessionObject, RequestWrapper request) {
        String str = request.getParameter(SORT); // GET param
        if (str == null) {str = request.getParameter(CURRENT_SORT);} // POST param
        if (str != null && VALID_SORTS.contains(str)) {
            SortOrder order; // UP is reverse sort. DOWN is normal sort.
            if (str.startsWith("-")) {
                order = SortOrder.UP;
                str = str.substring(1);
            } else {order = SortOrder.DOWN;}
            // Store in session. processRequest() will re-sort if necessary.
            Folder<String> folder = getCurrentFolder(sessionObject, request);
            if (folder != null) {folder.setSortBy(str, order);}
        }
    }

    /**
     * <p>Processes the config buttons, both entering and exiting the page.
     *
     * @param sessionObject the session to update
     * @param request the request to read
     * @param isPOST disallow button pushes if false
     * @param state the state assumed so far
     * @return the new state, or null if unknown
     */
    private static State processConfigButtons(SessionObject sessionObject, RequestWrapper request, boolean isPOST, State state) {
        if (buttonPressed(request, CONFIGURE)) {
            return state.CONFIG;
        }
        // If no config text, we can't be on the config page, and we don't want to process
        // the CANCEL button which is also on the compose page.
        if (!isPOST || request.getParameter(CONFIG_TEXT) == null) {return state;}
        // Both of the buttons that follow rewrite the on-disk settings, which say where
        // mail goes and how it is treated for every session, not just this one.
        if (buttonPressed(request, SAVE) || buttonPressed(request, SETPAGESIZE)) {
            String why = authorizeConfigChange(sessionObject, request);
            if (why != null) {
                sessionObject.error += why + '\n';
                Folder<String> folder = getCurrentFolder(sessionObject, request);
                return folder != null ? State.LIST : State.AUTH;
            }
        }
        if (buttonPressed(request, SAVE)) {
            try {
                String raw = request.getParameter(CONFIG_TEXT);
                Properties props = new Properties();
                DataHelper.loadProps(props, new ByteArrayInputStream(DataHelper.getUTF8(raw)));
                // for safety, disallow changing host via UI
                File cfg = new File(I2PAppContext.getGlobalContext().getConfigDir(), "susimail.config");
                String oldHost = Config.getProperty(CONFIG_HOST, DEFAULT_HOST);
                String newHost = props.getProperty(CONFIG_HOST);
                if (newHost == null) {props.setProperty(CONFIG_HOST, oldHost);}
                else if (!newHost.equals(oldHost) && !newHost.equals("localhost")) {
                    props.setProperty(CONFIG_HOST, oldHost);
                    sessionObject.error += _t("Host unchanged. Edit configation file {0} to change host.", cfg.getAbsolutePath()) + '\n';
                }
                // and the same for where the cleartext login goes
                if (pinMailEndpoint(props, Config.getProperties())) {
                    sessionObject.error += _t("Mail ports unchanged. Edit the configuration file {0} to change them.",
                                              cfg.getAbsolutePath()) + '\n';
                }
                String ps = props.getProperty(Folder.PAGESIZE);
                Folder<String> folder = getCurrentFolder(sessionObject, request);
                if (folder != null && ps != null) {
                    try {
                        int pageSize = Integer.parseInt(request.getParameter(PAGESIZE));
                        int oldPageSize = folder.getPageSize();
                        if (pageSize != oldPageSize) {folder.setPageSize(pageSize);}
                    } catch(NumberFormatException nfe) { /* ignored */ }
                }

                Config.saveConfiguration(props);
                state = folder != null ? State.LIST : State.AUTH;
                sessionObject.info = _t("Configuration saved");
            } catch (IOException ioe) {sessionObject.error = ioe.toString();}
        } else if (buttonPressed(request, SETPAGESIZE)) {
            Folder<String> folder = getCurrentFolder(sessionObject, request);
            try {
                int pageSize = Integer.parseInt(request.getParameter(PAGESIZE));
                if (folder != null) {
                    int oldPageSize = folder.getPageSize();
                    if (pageSize != oldPageSize) {folder.setPageSize(pageSize);}
                    state = State.LIST;
                } else {state = State.AUTH;}
                Properties props = Config.getProperties();
                // Store what is in force, not what was typed, so the number in the
                // config file is one the folder will actually use
                props.setProperty(Folder.PAGESIZE, String.valueOf(Folder.clampPageSize(pageSize)));
                Config.saveConfiguration(props);
            } catch (IOException ioe) {sessionObject.error = ioe.toString();}
            catch(NumberFormatException nfe) {sessionObject.error += _t("Invalid pagesize number, the page size was not changed.") + '\n';}
        } else if (buttonPressed(request, CANCEL)) {
            Folder<String> folder = getCurrentFolder(sessionObject, request);
            state = (folder != null) ? State.LIST : State.AUTH;
        }
        return state;
    } // End state change and button processing

    /**
     * <p>The message for a session that may read the settings but has no mailbox in hand to
     * prove a save of them.
     *
     * @return the message to show
     * @since 0.9.72+
     */
    private static String noMailboxNotice() {
        return _t("Sign in to the mailbox before saving the settings");
    }

    /**
     * <p>Why this session may read the settings page but not save it, or null if the save is
     * open to it.
     *
     * The page is open to every session on purpose: an operator whose mailbox password
     * changed on the server cannot sign in, and the settings are what they need to read
     * and change. The page holds no secret - the mail host, the ports, the sender domain
     * and the display options - and the login page already shows the host and ports
     * whenever they are not fixed.
     *
     * @param haveMailbox true if this session has a mailbox signed into it
     * @param haveConfig true if the on-disk config file already exists; with no file to
     *                   protect the save is open, since it is what creates it
     * @return the message to show above the save button, null if the save is open
     * @since 0.9.72+
     */
    static String configSaveNotice(boolean haveMailbox, boolean haveConfig) {
        if (haveMailbox || !haveConfig)
            return null;
        return noMailboxNotice();
    }

    /**
     * <p>The notice shown above the settings save button, if there is one to show.
     *
     * @param notice why the save is closed to this session, null if it is open
     * @return the markup to render, empty if there is nothing to say
     * @since 0.9.72+
     */
    static String configSaveNoticeHTML(String notice) {
        if (notice == null)
            return "";
        return "<p class=error id=savenotice>" + quoteHTML(notice) + "</p>\n";
    }

    /**
     * <p>Why this request may not rewrite the on-disk settings, or null if it may.
     *
     * The settings are global: they say which host and ports mail goes to, whether the
     * sender address is pinned, and whether HTML messages are rendered at all, for every
     * session and across restarts. The form nonce the request carries proves the click
     * came from this webmail, not from another page; it does not prove the click came
     * from anyone entitled to move where the next cleartext login is sent. Two things
     * can: a mailbox this session has signed into, and for an account that has a mailbox
     * password, that password typed back again, the one secret a page that is not this
     * one cannot read off the form.
     *
     * @param haveMailbox true if this session has a mailbox signed into it
     * @param hasPassword true if that mailbox has a password to check against
     * @param supplied the password the request carried, null if it carried none
     * @param matches true if the supplied password is the one signed in with
     * @param failures changes refused for want of the password in this session
     * @param haveConfig true if the on-disk config file already exists
     * @return the message to show, null if the change may go ahead
     * @since 0.9.72+
     */
    static String configWriteRejection(boolean haveMailbox, boolean hasPassword, String supplied,
                                       boolean matches, int failures, boolean haveConfig) {
        if (failures >= MAX_CONFIG_ATTEMPTS)
            return _t("Too many failed attempts, sign in again before saving the settings");
        if (!haveMailbox)
            // A first run has no file on disk to protect yet, and no mailbox to sign
            // into with, so the save is what creates the file.
            return configSaveNotice(haveMailbox, haveConfig);
        if (!hasPassword)
            // An account signed into without a password has no secret to ask back. The
            // mailbox in hand is the proof, and a logout or an expired session takes it
            // away, which is what used to let either write the file with nothing at all.
            return null;
        if (supplied == null || supplied.isEmpty())
            return _t("Enter the mailbox password to save the settings");
        if (!matches)
            return _t("Wrong password, the settings were not saved");
        return null;
    }

    /**
     * <p>Ask the session to prove it still holds the mailbox password before it may
     * rewrite the settings, and count the attempt when it got one wrong.
     *
     * @param sessionObject the session asking
     * @param request the request carrying the password field
     * @return the message to show, null if the change may go ahead
     * @since 0.9.72+
     */
    private static String authorizeConfigChange(SessionObject sessionObject, RequestWrapper request) {
        String supplied = request.getParameter(CONFIG_PASSWORD);
        boolean matches = sessionObject.hasLocalPassword() && sessionObject.verifyLocalPassword(supplied);
        String why = configWriteRejection(sessionObject.mailbox != null, sessionObject.hasLocalPassword(),
                                          supplied, matches, sessionObject.getConfigFailures(),
                                          Config.hasConfigFile());
        if (why == null)
            return null;
        // Only a wrong password counts. A save that never offered one is the page being
        // used as it was before this check existed, not somebody guessing.
        boolean guessing = supplied != null && !supplied.isEmpty() && !matches;
        if (guessing)
            sessionObject.countConfigFailure();
        if (sessionObject.log.shouldWarn())
            sessionObject.log.warn(configRefusalRow(why, sessionObject.getConfigFailures()));
        return why;
    }

    /** <p>Columns an emitted log line may spend. */
    static final int REFUSAL_ROW_BUDGET = 100;

    /**
     * <p>Builds the WARN row for a settings change this session may not make.
     *
     * <p>The account is not named. The row fires precisely when somebody is
     * guessing at the mailbox password, and the account name is the login of a
     * real mailbox - the log a user pastes for help would name the address being
     * guessed at, and the reason and the count say everything the row can act on.
     *
     * <p>The reason is a translated UI string, so its length is not knowable
     * here: the attempt count rides the same line while the reason leaves room
     * for it, and a continuation line once it does not.
     *
     * @param why why the change was refused, the message shown to the user
     * @param attempts changes this session has been refused for want of the password
     * @return the log row, never null
     * @since 0.9.72+
     */
    static String configRefusalRow(String why, int attempts) {
        String head = "Settings change refused -> " + why;
        String tail = "Attempts: " + attempts;
        if (head.length() + 3 + tail.length() <= REFUSAL_ROW_BUDGET)
            return head + " * " + tail;
        return head + "\n* " + tail;
    }

    /**
     * <p>Keep the settings that decide where mail goes at the values they already have,
     * the way the host is kept. POP3 sends its login in clear, so a settings save that
     * moved the port moves where the next login's password goes.
     *
     * @param props the settings about to be written
     * @param current the settings in force, without the config prefix
     * @return true if a value was put back, so the operator can be told
     * @since 0.9.72+
     */
    static boolean pinMailEndpoint(Properties props, Properties current) {
        boolean pinned = false;
        for (String key : PINNED_SETTINGS) {
            String now = current.getProperty(key);
            String want = props.getProperty(key);
            if (want == null ? now != null : !want.equals(now)) {
                if (now != null)
                    props.setProperty(key, now);
                else
                    props.remove(key);
                pinned = true;
            }
        }
        return pinned;
    }

    /**
     * <p>The session's state, creating it if needed.
     *
     * @param httpSession the servlet session the state is stored in under the
     *                    "sessionObject" attribute
     * @return the session state, created and attached if absent, never null
     */
    private synchronized SessionObject getSessionObject(HttpSession httpSession) {
        SessionObject sessionObject = null;
        try {sessionObject = (SessionObject)httpSession.getAttribute("sessionObject");}
        catch (IllegalStateException ise) { /* ignored */ }
        if (sessionObject == null) {
            sessionObject = new SessionObject(_log);
            try {httpSession.setAttribute("sessionObject", sessionObject);}
            catch (IllegalStateException ise) { /* ignored */ }
            if (_log.shouldDebug()) {
                try {
                    _log.debug("New webmail session " + shortSessionId(httpSession.getId()));
                } catch (IllegalStateException ise) { /* ignored */ }
            }
        }
        return sessionObject;
    }

    /**
     * <p>Either mobile or text browser
     * Copied from net.i2p.router.web.CSSHelper.
     * @param ua null ok
     * @return true if the user agent is a small-screen or text browser, false
     * for a null agent or a full browser
     * @since 0.9.7
     */
    private static boolean isMobile(String ua) {
        if (ua == null) {return false;}
        return ServletUtil.isSmallBrowser(ua);
    }

    /**
     * <p>The mail cache for the requested folder.
     *
     * @param session the current session, holding the caches by folder name
     * @param request the current HTTP request, read for the folder name
     * @return the cache for the requested folder, falling back to the inbox,
     *         or null if none is available
     * @since 0.9.35
     */
    private static MailCache getCurrentMailCache(SessionObject session, RequestWrapper request) {
        String folderName = (buttonPressed(request, SWITCH_TO) || buttonPressed(request, MOVE_TO)) ?
                            request.getParameter(NEW_FOLDER) : null;
        if (folderName == null) {
            if (buttonPressed(request, SAVE_AS_DRAFT) || buttonPressed(request, NEW_UIDL) ||
                (buttonPressed(request, CANCEL) && request.getParameter(NEW_SUBJECT) != null)) {
                folderName = DIR_DRAFTS;
            } else {
                folderName = request.getParameter(CURRENT_FOLDER);
                if (folderName == null) {folderName = DIR_FOLDER;}
            }
        }
        MailCache rv = session.caches.get(folderName);
        if (rv == null) {
            // only show error if logged in
            if (DIR_FOLDER.equals(folderName)) {
                if (session.user != null) {session.error += "Cannot load Inbox\n";}
            } else {
                if (session.user != null) {session.error += "Folder not found: " + folderName + '\n';}
                rv = session.caches.get(DIR_FOLDER);
                if (rv == null && session.user != null) {session.error += "Cannot load Inbox\n";}
            }
        }
        return rv;
    }

    /**
     * <p>The folder selected in the request.
     *
     * @param session the current session, holding the caches by folder name
     * @param request the current HTTP request, read for the folder name
     * @return the folder of the current mail cache, or null if there is no
     *         cache
     * @since 0.9.35
     */
    private static Folder<String> getCurrentFolder(SessionObject session, RequestWrapper request) {
        MailCache mc = getCurrentMailCache(session, request);
        return (mc != null) ? mc.getFolder() : null;
    }

    /**
     * <p>Blocking wait, bounded to 5 seconds so a stuck loader cannot hang the
     * servlet thread indefinitely.
     *
     * @param sessionObject the session whose monitor is held while waiting
     *                      for the load notification
     * @param mc the cache to load; returns once it is loaded or the wait
     *           times out
     * @since 0.9.35
     */
    private static void waitForLoad(SessionObject sessionObject, MailCache mc) {
        if (!mc.isLoaded()) {
            boolean ok = true;
            if (!mc.isLoading()) {ok = mc.loadFromDisk(new LoadWaiter(sessionObject, mc));}
            if (ok) {
                synchronized (sessionObject) {
                    long end = System.currentTimeMillis() + 5000;
                    while (mc.isLoading() && System.currentTimeMillis() < end) {
                        try {sessionObject.wait(end - System.currentTimeMillis());}
                        catch (InterruptedException ie) {
                            Log log = sessionObject.log;
                            if (log.shouldDebug()) log.debug("Interrupted waiting for load", ie);
                            break;
                        }
                    }
                }
            }
        }
    } // Start request handling here

    /**
     * <p>Plain-language name of the page a state value leads to, for the request log.
     * <p>The state names are internal ({@code LIST}, {@code SHOW}, {@code NEW}),
     * and a log line that prints one says nothing to a reader trying to work out
     * why a page came up empty. This maps each to what the browser is about to
     * show. An unknown value falls back to the name itself so the log stays
     * greppable against the code.
     *
     * @param stateName the {@code State} name, as given by {@code state.name()}
     * @return the page description, never null
     * @since 0.9.72+
     */
    static String pageName(String stateName) {
        if (stateName == null) {return "no page chosen yet";}
        switch (stateName) {
            case "AUTH":
                return "the login page";
            case "LOADING":
                return "the loading page, while the mailbox is fetched";
            case "LIST":
                return "the message list";
            case "SHOW":
                return "one message";
            case "NEW":
                return "the compose form";
            case "CONFIG":
                return "the settings page";
            default:
                return stateName;
        }
    }

    /**
     * <p>Null-tolerant wrapper for the log call sites.
     * <p>{@code state} starts null and stays that way on a GET for a mailbox that
     * needs no login step, so the call sites cannot assume a value.
     *
     * @param state the state to describe, or null before any page is chosen
     * @return the page description, never null
     * @since 0.9.72+
     */
    private static String pageName(State state) {
        return pageName(state != null ? state.name() : null);
    }

    /**
     * <p>Whether this request has just opened a mailbox, so the session identifier
     * has to change. The page before the state-change buttons ran was the login
     * form and a mailbox exists now: that is the step from an anonymous session
     * to an authenticated one, and the identifier the browser already carried
     * must not carry over into it.
     *
     * @param oldstate the state before the state-change buttons were processed,
     *                 null for an already authenticated request
     * @param hasMailbox true if the session holds an open mailbox now
     * @return true to re-key the session identifier
     * @since 0.9.72+
     */
    static boolean rotatesSessionId(State oldstate, boolean hasMailbox) {
        return oldstate == State.AUTH && hasMailbox;
    }

    /**
     * <p>Re-keys the session identifier when this request has just opened a mailbox,
     * answering with the new identifier. The identifier the browser held before it
     * logged in must not be the one the signed-in mailbox answers on, or an
     * identifier fixed earlier - by an earlier request, or handed over already
     * set - becomes the authenticated session's. changeSessionId() re-keys only
     * the identifier on the wire, so the mailbox this session now holds survives
     * the change.
     *
     * @param httpRequest the request being served, whose session is re-keyed
     * @param oldstate the state before the state-change buttons were processed,
     *                 null for an already authenticated request
     * @param hasMailbox true if the session holds an open mailbox now
     * @return the new session identifier, or null when this transition asks for
     *         no change
     * @since 0.9.72+
     */
    static String rotateSessionIdIfNeeded(HttpServletRequest httpRequest, State oldstate,
                                          boolean hasMailbox) {
        return rotatesSessionId(oldstate, hasMailbox) ? httpRequest.changeSessionId() : null;
    }

    /**
     * <p>Whether this request has just left a mailbox for the login form - the
     * mirror of {@link #rotatesSessionId(State, boolean)}, and the reason the two
     * must not be confused: one re-keys the session, the other discards it.
     *
     * @param oldstate the state before the state-change buttons were processed,
     *                 null for an already authenticated request
     * @param state the state after them
     * @return true if the session has gone and a fresh one is needed
     * @since 0.9.72+
     */
    static boolean leavesMailbox(State oldstate, State state) {
        return oldstate != State.AUTH && state == State.AUTH;
    }

    /**
     * <p>A Jetty session id is a long hex blob that nothing in the log viewer
     * links, and it repeats on every request, so only its head is kept and
     * bracketed.
     *
     * @param id the http session id, may be null
     * @return the bracketed head of the id, never null
     * @since 0.9.72+
     */
    static String shortSessionId(String id) {
        if (id == null) {return "[unknown]";}
        return '[' + (id.length() <= 8 ? id : id.substring(0, 8)) + ']';
    }

    /**
     * <p>The frame an HTML message body is shown in.
     *
     * The sandbox attribute is the load-bearing part. The frame's document is the
     * message's own markup, served from this origin, so without a sandbox anything
     * the sender wrote runs as part of the mail session - it can read the form
     * nonce off the page and every other message that is loaded. Script is taken
     * away by the sandbox here, and forbidden by the response's
     * Content-Security-Policy in {@link #attachmentCsp}, so the two do not have to
     * agree for the message to stay inert. allow-same-origin is what lets this page
     * read the frame's contentDocument to do the styling, blocking and sizing the
     * message is no longer trusted to do itself.
     *
     * @param myself the URL of this servlet, the base of the frame's src
     * @param part the HTML part to show, non-null
     * @param theme the console theme name, written out for the frame's own CSS
     * @param darkMode whether the dark-mode stylesheet applies inside the frame
     * @param showBlocked whether blocked remote images are displayed instead of hidden
     * @return the iframe element, never null
     * @since 0.9.72+
     */
    static String mailFrame(String myself, MailPart part, String theme,
                            boolean darkMode, boolean showBlocked) {
        StringBuilder buf = new StringBuilder(512);
        buf.append("<iframe src=\"").append(myself).append('?').append(RAW_ATTACHMENT).append('=').append(part.getID())
           .append("&amp;").append(B64UIDL).append('=').append(Base64.encode(part.uidl))
           .append("\" name=\"mailhtmlframe").append(part.getID()).append("\" id=iframeSusiHtmlView ")
           .append("sandbox=\"allow-same-origin\" ")
           .append("width=100% height=100% scrolling=auto frameborder=0 border=0 allowtransparency=true data-theme=\"")
           .append(theme).append("\" class=\"").append(darkMode ? "darkModeActive" : "")
           .append(showBlocked ? " showBlockedImages" : "").append("\"></iframe>\n");
        return buf.toString();
    }

    /**
     * <p>The Content-Security-Policy for the response that carries a message's own
     * HTML, its cid: parts and a draft attachment.
     *
     * This is the one response in the webmail whose body is written by somebody
     * else, so it allows no script at all: default-src 'none' covers script-src
     * once the allowlist of our own helper scripts is gone, and there is no nonce
     * for a message's inline script to borrow. The frame carrying the response is
     * sandboxed to match, in {@link #mailFrame}; the sandbox and the header are two
     * independent ways of reaching the same result, and the header also says what
     * the frame is allowed to be, which only the response can say.
     *
     * @param me the host and port of this servlet as the request named it
     * @param myself the URL of this servlet
     * @return the header value, never null
     * @since 0.9.72+
     */
    static String attachmentCsp(String me, String myself) {
        return "default-src 'none'; style-src 'self' 'unsafe-inline'; " +
               "sandbox allow-same-origin; base-uri 'none'; " +
               "form-action 'none'; frame-ancestors " + me + myself + "; object-src 'none'; " +
               "media-src 'none'; img-src 'self' " + me + myself + " data:; font-src 'self'; " +
               "frame-src 'none'; worker-src 'none'";
    }

    /**
     * <p>The entry point for all web page loads.
     *
     * @param httpRequest the incoming request, read for parameters, headers,
     *                    and session
     * @param response the response the page, redirect, or attachment is
     *                 written to
     * @param isPOST disallow button pushes if false
     * @throws IOException if a redirect or attachment response cannot be
     *                     written
     * @throws ServletException declared for the servlet API contract, not
     *                          actually thrown by this method
     */
    private void processRequest(HttpServletRequest httpRequest, HttpServletResponse response, boolean isPOST)
    throws IOException, ServletException {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        // Fetch routerconsole theme (or use our default if it doesn't exist)
        String theme = ctx.getProperty(RC_PROP_THEME, DEFAULT_THEME);
        boolean universalTheming = ctx.getBooleanProperty(RC_PROP_UNIVERSAL_THEMING);
        if (universalTheming) {
            String[] themes = getThemes(ctx); // Ensure that theme exists
            boolean themeExists = false;
            for (int i = 0; i < themes.length; i++) {
                if (themes[i].equals(theme)) {
                    themeExists = true;
                    break;
                }
            }
            if (!themeExists) {theme = DEFAULT_THEME;}
        } else {theme = Config.getProperty(CONFIG_THEME, theme);}

        boolean forceMobileConsole = ctx.getBooleanProperty(RC_PROP_FORCE_MOBILE_CONSOLE);
        boolean enableSoraFont = ctx.getBooleanProperty(RC_PROP_ENABLE_SORA_FONT);
        boolean isMobile = (forceMobileConsole || isMobile(httpRequest.getHeader("User-Agent")));

        // we don't even let the iframe get to the console, it must be within /susimail/
        String host = "127.0.0.1";
        String me = "127.0.0.1:7657";
        String requrl = httpRequest.getRequestURL().toString();
        try {
            URI uri = new URI(requrl);
            host = uri.getHost();
            me = uri.getHost() + ':' + uri.getPort();
        } catch(URISyntaxException use) { /* ignored */ }

        httpRequest.setCharacterEncoding("UTF-8");

        // one nonce per response - the header here and the inline script tag
        // further down have to agree on it, and a value that outlives the
        // response is printed on every page and stops being a secret
        String cspNonce = ServletUtil.getCSPNonce();

        if (httpRequest.getParameter(RAW_ATTACHMENT) != null ||
            httpRequest.getParameter(CID_ATTACHMENT) != null ||
            httpRequest.getParameter(DRAFT_ATTACHMENT) != null) {
            // img-src allows for cid: urls that were fixed up by RegexOutputStream
            // character encoding will be set in sendAttachment()
            response.setHeader("Content-Security-Policy", attachmentCsp(me, myself));
        } else {
            response.setHeader("Content-Security-Policy", "default-src 'self' " + host + "; base-uri 'self' " + host +
                               "; style-src 'self' 'unsafe-inline'; script-src 'self' 'nonce-" + cspNonce + "'; " +
                               "form-action 'self'; frame-ancestors 'self' " + host + "; object-src 'none'; media-src 'none'; img-src 'self' data:;");
            response.setCharacterEncoding("UTF-8");
        }
        response.setHeader("X-XSS-Protection", "1; mode=block");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "accelerometer=(), ambient-light-sensor=(), autoplay=(), battery=(), camera=(), " +
                           "display-capture(), fullscreen=(self), geolocation=(), gyroscope=(), interest-cohort=(), magnetometer=(), " +
                           "microphone=(), midi=(), payment=(), usb=(), vibrate=(), vr=()");
        response.setHeader("Accept-Ranges", "none");
        RequestWrapper request = new RequestWrapper(httpRequest);
        SessionObject sessionObject = null;
        String subtitle = "";
        HttpSession httpSession = request.getSession(true);
        sessionObject = getSessionObject(httpSession);

        synchronized(sessionObject) {
            sessionObject.themePath = "/themes/susimail/" + theme + '/';
            sessionObject.imgPath = sessionObject.themePath + "images/";
            sessionObject.isMobile = isMobile;

            if (isPOST) {
                // TODO not perfect, but only clear on POST so they survive a P-R-G
                sessionObject.error = "";
                sessionObject.info = "";
                try {
                    String nonce = request.getParameter(SUSI_NONCE);
                    if (nonce == null || !sessionObject.isValidNonce(nonce)) {
                        // These two strings are already in the router console FormHandler, so translate with that bundle.
                        sessionObject.error += consoleGetString(
                            "Invalid form submission, probably because you used the 'back' or 'reload' button on your browser. Please resubmit.",
                            ctx) + '\n' + consoleGetString("If the problem persists, verify that you have cookies enabled in your browser.",
                            ctx) + '\n';
                        isPOST = false;
                    }
                } catch (IllegalStateException ise) {
                    // too big, can't get any parameters
                    sessionObject.error += ise.getMessage() + '\n';
                    isPOST = false;
                }
            }

            //// Start state determination and button processing

            State state = null;
            // If mailbox is null but we have a user, this means session expired or auth failed
            // (e.g., password changed on server). Drop the hashed password with it - the
            // settings check asks for the credential of the mailbox in hand, not an old one.
            if (sessionObject.mailbox == null && sessionObject.user != null) {
                sessionObject.clearLocalPassword();
            }
            if (sessionObject.mailbox == null) {state = State.AUTH;}
            else if (isPOST) {
                // This must be called to add the attachment before processStateChangeButtons() sends the message
                state = processComposeButtons(sessionObject, request);
            }
            // This calls processLogout() which processes the logout button and invalidates sessionobject
            State oldstate = state;
            state = processStateChangeButtons(sessionObject, request, isPOST, state);
            String newSessionId = rotateSessionIdIfNeeded(httpRequest, oldstate,
                                                          sessionObject.mailbox != null);
            if (newSessionId != null && _log.shouldDebug()) {
                _log.debug("Re-keying the session -> A mailbox was just opened"
                           + " * Session: " + shortSessionId(newSessionId));
            }
            if (leavesMailbox(oldstate, state)) {
                if (_log.shouldDebug()) {
                    _log.debug("Session invalidated: " + pageName(oldstate) + " -> the login page");
                }
                httpSession = request.getSession( true );
                // get new sessionObject so we can put the nonce in it below, otherwise
                // user will get nonce error on login
                sessionObject = getSessionObject( httpSession );
                sessionObject.themePath = "/themes/susimail/" + theme + '/';
                sessionObject.imgPath = sessionObject.themePath + "images/";
                sessionObject.isMobile = isMobile;
                // and now we're synched inside the old sessionObject, not the new one, oh well
            }
            state = processConfigButtons(sessionObject, request, isPOST, state);
            if (state == State.CONFIG && isPOST) {
                // P-R-G
                String q = '?' + CONFIGURE;
                sendRedirect(httpRequest, response, q);
                return;
            }
            if (state == State.LOADING) {
                if (isPOST) {
                    String q = null;
                    if (buttonPressed(request, SAVE_AS_DRAFT)) {q = '?' + CURRENT_FOLDER + '=' + DIR_DRAFTS;}
                    else {
                        String str = request.getParameter(NEW_FOLDER);
                        if (str == null) {
                            str = request.getParameter(CURRENT_FOLDER);
                            if (str != null && !str.equals(DIR_FOLDER) && (buttonPressed(request, SWITCH_TO) ||
                                buttonPressed(request, MOVE_TO))) {
                                q = '?' + CURRENT_FOLDER + '=' + str;
                            }
                        }
                    }
                    sendRedirect(httpRequest, response, q);
                    return;
                }
            }

            if (state != State.AUTH) {
                if (isPOST) {state = processGenericButtons(sessionObject, request, state);}
            }

            if (state == State.LIST) {
                if (isPOST) {
                    int page = 1;
                    String sp = request.getParameter(CUR_PAGE);
                    if (sp != null) {
                        try {page = Integer.parseInt(sp);}
                        catch (NumberFormatException nfe) { /* ignored */ }
                    }
                    int newPage = processFolderButtons(sessionObject, page, request);
                    // LIST is from SHOW page, SEND and CANCEL are from NEW page
                    // OFFLINE and LOGIN from login page
                    // REFRESH on list page
                    if (newPage != page || buttonPressed(request, LIST) ||
                        buttonPressed(request, SEND) || buttonPressed(request, CANCEL) ||
                        buttonPressed(request, REFRESH) ||
                        buttonPressed(request, SWITCH_TO) || buttonPressed(request, MOVE_TO) ||
                        buttonPressed(request, LOGIN) || buttonPressed(request, OFFLINE)) {
                        // P-R-G
                        String q = '?' + CUR_PAGE + '=' + newPage;
                        // CURRENT_SORT is only in page POSTs
                        String str = request.getParameter(CURRENT_SORT);
                        if (str != null && !str.equals(SORT_DEFAULT) && VALID_SORTS.contains(str)) {
                            q += '&' + SORT + '=' + str;
                        }
                        str = null;
                        if (buttonPressed(request, SWITCH_TO) || buttonPressed(request, MOVE_TO)) {
                            str = request.getParameter(NEW_FOLDER);
                        }
                        if (str == null) {str = request.getParameter(CURRENT_FOLDER);}
                        // always go to inbox after SEND
                        if (str != null && !str.equals(DIR_FOLDER) && !buttonPressed(request, SEND)) {
                            q += '&' + CURRENT_FOLDER + '=' + str;
                        }
                        sendRedirect(httpRequest, response, q);
                        return;
                    }
                }
            }

            if (state == State.NEW) {
                if (isPOST) {
                    String q = '?' + NEW_UIDL;
                    String newUIDL;
                    if (buttonPressed(request, REPLY) ||
                        buttonPressed(request, REPLYALL) ||
                        buttonPressed(request, FORWARD)) {
                        // stuffed in by PCSB
                        newUIDL = sessionObject.draftUIDL;
                        if (newUIDL != null) {
                            newUIDL = Base64.encode(newUIDL);
                            sessionObject.draftUIDL = null;
                        }
                    } else {newUIDL = request.getParameter(NEW_UIDL);}
                    if (newUIDL != null) {q += '=' + newUIDL;}
                    sendRedirect(httpRequest, response, q);
                    return;
                }
                if (request.getParameter(DRAFT_ATTACHMENT) != null) {
                    processDraftAttachmentLink(sessionObject, request, response);
                    return;
                }
            }

            // ?show= links - this forces State.SHOW
            String b64UIDL = request.getParameter(SHOW);
            // attachment links, images, next/prev/delete on show form
            if (b64UIDL == null) {b64UIDL = request.getParameter(B64UIDL);}
            String showUIDL = Base64.decodeToString(b64UIDL);
            if (state == State.SHOW) {
                if (isPOST) {
                    String newShowUIDL = processMessageButtons(sessionObject, showUIDL, request);
                    if (newShowUIDL == null) {
                        state = State.LIST;
                        showUIDL = null;
                    } else if (!newShowUIDL.equals(showUIDL) || buttonPressed(request, SEND) || buttonPressed(request, CANCEL)) {
                        // SEND and CANCEL are from NEW page
                        // P-R-G
                        String q;
                        if (newShowUIDL.equals(DELETE)) {q = '?' + DELETE + "=1&" + SHOW + '=' + Base64.encode(showUIDL);}
                        else {q = '?' + SHOW + '=' + Base64.encode(newShowUIDL);}
                        String str = request.getParameter(CURRENT_FOLDER);
                        if (str != null && !str.equals(DIR_FOLDER)) {q += '&' + CURRENT_FOLDER + '=' + str;}
                        sendRedirect(httpRequest, response, q);
                        return;
                    }
                }
                // ?download=nnn&amp;b64uidl link (same for ?att) should be valid in any state
                if (showUIDL != null && processDownloadLink(sessionObject, showUIDL, request, response)) {return;} // download or raw view sent, or 404
                if (isPOST && showUIDL != null && processSaveAsLink(sessionObject, showUIDL, request, response)) {return;} // download sent, or 404
                // If the last message has just been deleted then
                // state = State.LIST and
                // sessionObject.showUIDL = null
                if (showUIDL != null) {
                    MailCache mc = getCurrentMailCache(sessionObject, request);
                    Mail mail = (mc != null) ? mc.getMail(showUIDL, MailCache.FetchMode.ALL) : null;
                    if (mail != null && mail.error.length() > 0) {
                        sessionObject.error += mail.error;
                        mail.error = "";
                    }
                } else {
                    // can't SHOW without a UIDL
                    state = State.LIST;
                }
            }

            /*
             * update folder content
             * We need a valid and sorted folder for SHOW also, for the previous/next buttons
             */
            MailCache mc = getCurrentMailCache(sessionObject, request);
            // folder could be null after an error, we can't proceed if it is
            if (mc == null && (state == State.LIST || state == State.SHOW || state == State.NEW)) {
                sessionObject.error += "Internal error, no folder\n";
                state = State.AUTH;
            } else if (mc != null) {
                if (!mc.isLoaded() && !mc.isLoading()) {
                    boolean ok = mc.loadFromDisk(new LoadWaiter(sessionObject, mc));
                    // wait a little while so we avoid the loading page if we can
                    if (ok) {
                        try {sessionObject.wait(5000);}
                        catch (InterruptedException ie) {
                            if (_log.shouldDebug()) _log.debug("Interrupted waiting for load", ie);
                        }
                    }
                    if ((state == State.LIST || state == State.SHOW) && mc.isLoading()) {state = State.LOADING;}
                }
            }
            Folder<String> folder = mc != null ? mc.getFolder() : null;

            //// End state determination, state will not change after here
            // The page itself is not logged per request - the browser polls the
            // same page every few seconds, so a per-request line is 90% repeats.
            // Only a request that changed the page is worth a line.
            if (_log.shouldDebug() && state != oldstate) {
                _log.debug("Page changed while handling the request: " + pageName(oldstate) + " -> " + pageName(state));
            }

            if (state == State.LIST || state == State.SHOW) {
                // mc non-null
                // sort buttons are GETs
                String oldSort = folder.getCurrentSortBy();
                SortOrder oldOrder = folder.getCurrentSortingDirection();
                processSortingButtons(sessionObject, request);
                if (state == State.LIST) {
                    for (Iterator<String> it = folder.currentPageIterator(); it != null && it.hasNext();) {
                        String uidl = it.next();
                        Mail mail = mc.getMail(uidl, MailCache.FetchMode.HEADER_CACHE_ONLY);
                        if (mail != null && mail.error.length() > 0) {
                            sessionObject.error += mail.error;
                            mail.error = "";
                        }
                    }
                }

                // get through cache so we have the disk-only ones too
                String[] uidls = mc.getUIDLs();
                if (folder.addElements(Arrays.asList(uidls)) > 0) { /* ignored */ } // we added elements, so it got sorted
                else {
                    // check for changed sort
                    String curSort = folder.getCurrentSortBy();
                    SortOrder curOrder = folder.getCurrentSortingDirection();
                    if (oldOrder != curOrder || !oldSort.equals(curSort)) {folder.sort();}
                }
            }

            response.setHeader("Cache-Control","private, no-cache, max-age=3600");

            //// Begin output

            /*
             * build subtitle
             */
            if (state == State.AUTH) {subtitle = _t("Login");}
            else if (state == State.LOADING) {subtitle = _t("Loading messages, please wait...");}
            else if (state == State.LIST) {
                // mailbox.getNumMails() forces a connection, don't use it
                // Not only does it slow things down, but a failure causes all our messages to "vanish"
                int sz = folder.getSize();
                subtitle = mc.getTranslatedName() + " - ";
                if (sz > 0) {subtitle += ngettext("1 message", "{0} messages", folder.getSize());}
                else {subtitle += _t("No messages");}
            } else if (state == State.SHOW) {
                // mc non-null
                Mail mail = showUIDL != null ? mc.getMail(showUIDL, MailCache.FetchMode.HEADER) : null;
                if (mail != null && mail.hasHeader()) {
                    if (mail.shortSubject != null) {subtitle = mail.shortSubject;} // already HTML encoded
                    else {subtitle = _t("Show Message");}
                } else {subtitle = _t("Message not found.");}
            } else if (state == State.NEW) {subtitle = _t("New Message");}
            else if (state == State.CONFIG) {subtitle = _t("Configuration");}


            /*
             * write header
             */

            response.setContentType("text/html");
            StringBuilder buf = new StringBuilder(16*1024);

            buf.append("<!DOCTYPE HTML>\n<html lang=\"").append(Translate.getLanguage(I2PAppContext.getGlobalContext())).
                   append("\" class=\"").append(theme).append("\">\n")
               .append("<head>\n")
               .append("<script src=/js/setupIframe.js></script>\n")
               .append("<meta http-equiv=Content-Type content=text/html; charset=utf-8>\n")
               .append("<meta name=viewport content=\"width=device-width, initial-scale=1\">\n")
               .append("<title>").append(_t("I2PMail")).append(" - ").append(subtitle).append("</title>\n")
               .append("<link rel=preload as=style href=\"").append(sessionObject.themePath).append("../images/images.css?").append(CoreVersion.VERSION).append("\">\n")
               .append("<link rel=preload as=style href=\"").append(sessionObject.themePath).append("images/images.css?").append(CoreVersion.VERSION).append("\">\n")
               .append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("susimail.css?").append(CoreVersion.VERSION).append("\">\n")
               .append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("../shared.css?").append(CoreVersion.VERSION).append("\">\n")
               .append("<link rel=\"shortcut icon\" type=\"image/x-icon\" href=\"").append(sessionObject.themePath).append("images/favicon.svg\">\n");

            if (sessionObject.isMobile) {
                buf.append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("mobile.css?").append(CoreVersion.VERSION).append("\">\n");
            }

            if (enableSoraFont) {
                buf.append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("../../fonts/Sora.css\">\n");
            } else {
                buf.append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("../../fonts/OpenSans.css\">\n");
            }

            if (isOverrideCssActive()) {
               buf.append("<link rel=stylesheet href=\"").append(sessionObject.themePath).append("override.css?").append(CoreVersion.VERSION).append("\">\n");
            }

            if (state == State.LIST) {
                buf.append("<link rel=stylesheet href=\"/susimail/css/print.css?").append(CoreVersion.VERSION).append("\" media=print>\n");
            }

            if (state == State.NEW || state == State.CONFIG) {
                buf.append("<script src=\"/susimail/js/compose.js?").append(CoreVersion.VERSION).append("\"></script>\n");
            } else if (state == State.LIST) {
                buf.append("<script src=\"/susimail/js/folder.js?").append(CoreVersion.VERSION).append("\"></script>\n");
            } else if (state == State.LOADING) {
                buf.append("<noscript><meta http-equiv=refresh content=\"5;url=").append(myself).append("\"></noscript>\n");
            } else if (state == State.SHOW) {
                // the message frame is sandboxed and runs no script of its own, so the
                // page does its styling, blocking, counting and sizing from outside
                buf.append("<script src=\"/susimail/js/mailFrame.js?").append(CoreVersion.VERSION)
                   .append("\" type=module></script>\n");
            }

            // setup noscript style so we can hide js buttons when js is disabled
            buf.append("<noscript><style>.script{display:none!important}</style></noscript>\n")
               .append("<script src=/js/iframeResizer/iframeResizer.contentWindow.js></script>\n")
               .append("<script src=\"/js/iframeResizer/updatedEvent.js\"></script>\n")
               .append("<script src=\"/susimail/js/notifications.js?").append(CoreVersion.VERSION).append("\"></script>\n")
               .append(ServletUtil.scriptOpen(cspNonce, "")).append("const theme = \"").append(Escapes.jsString(theme)).append("\";</script>\n")
               .append("<script src=/js/detectPageZoom.js></script>\n")
               .append("<script src=/js/autologout.js></script>\n")
               .append("<style>body{display:none;pointer-events:none}</style>\n")
               .append("</head>\n");

            PrintWriter out = response.getWriter();
            out.print(buf.toString());
            out.flush();
            buf.setLength(0);

            if (state == State.LIST) {buf.append("<body id=main>\n");}
            else {buf.append("<body>\n");}
            String nonce = Long.toString(ctx.random().nextLong());
            sessionObject.addNonce(nonce);
            // TODO we don't need the form below
            buf.append("<div id=page>\n<span class=header></span>\n")
                .append("<form method=POST enctype=\"multipart/form-data\" action=\"" + myself + "\" accept-charset=utf-8>\n")
                .append("<input type=hidden name=\"" + SUSI_NONCE + "\" value=\"" + nonce + "\">\n")
                .append("<input type=hidden name=\"" + DEBUG_STATE + "\" value=\"" + state + "\">\n"); // is the user logged in?
            if (state == State.NEW) {
                String newUIDL = newUIDL(request.getParameter(NEW_UIDL), ctx);
                buf.append("<input type=hidden name=\"").append(NEW_UIDL).append("\" value=\"").append(newUIDL).append("\">\n");
            }
            if (state == State.SHOW || state == State.NEW) {
                // Store the reference UIDL on the compose form also
                if (showUIDL != null) {
                    // reencode, as showUIDL may have changed, and also for XSS
                    b64UIDL = Base64.encode(showUIDL);
                    buf.append("<input type=hidden name=\"").append(B64UIDL).append("\" value=\"").append(b64UIDL).append("\">\n");
                } else if (state == State.NEW) {
                    int page = 1; // for NEW, try to get back to the current page if we weren't replying
                    String sp = request.getParameter(CUR_PAGE);
                    if (sp != null) {
                        try {page = Integer.parseInt(sp);}
                        catch (NumberFormatException nfe) { /* ignored */ }
                    }
                    buf.append("<input type=hidden name=\"").append(CUR_PAGE).append("\" value=\"").append(page).append("\">\n");
                }
            }
            if (state == State.SHOW || state == State.NEW || state == State.LIST) {
                // Save sort order in case it changes later
                String curSort = folder.getCurrentSortBy();
                SortOrder curOrder = folder.getCurrentSortingDirection();
                // UP is reverse (descending) sort. DOWN is normal (ascending) sort.
                String fullSort = curOrder == SortOrder.UP ? '-' + curSort : curSort;
                buf.append("<input type=hidden name=\"").append(CURRENT_SORT).append("\" value=\"").append(fullSort).append("\">\n");
                buf.append("<input type=hidden name=\"").append(CURRENT_FOLDER).append("\" value=\"").append(mc.getFolderName()).append("\">\n");
            }

            boolean showRefresh = false;
            if ((mc != null && mc.isLoading()) || sessionObject.isFetching) {showRefresh = true;}
            else if (state != State.LOADING && state != State.AUTH && state != State.CONFIG) {
                String error = sessionObject.connectError;
                if (error != null && !error.isEmpty()) {
                    sessionObject.error += error + '\n';
                    sessionObject.connectError = null;
                }
                int added = sessionObject.newMails;
                if (added > 0) {
                    sessionObject.info += ngettext("{0} new message", "{0} new messages", added) + '\n';
                    sessionObject.newMails = -1;
                } else if (added == 0) {
                    sessionObject.info += _t("No new messages") + '\n';
                    sessionObject.newMails = -1;
                }
            }

            renderNotifications(buf, showRefresh, sessionObject);
            out.print(buf.toString());
            out.flush();
            buf.setLength(0);

            /* now write body */
            boolean isLogin = state == State.AUTH;
            boolean isList = state == State.LIST;
            if (isLogin) {showLogin(out);}
            else if (state == State.LOADING) {showLoading(out, sessionObject, request);}
            else if (isList) {showFolder(out, sessionObject, mc, request);}
            else if (state == State.SHOW) {
                // Determine what HtmlMode we're going to show the mail in
                boolean disable = isMobile || !CSPDetector.supportsCSP(httpRequest.getHeader("User-Agent"));
                boolean link = !disable;
                String hp = httpRequest.getParameter(HTML);
                boolean allow = link && ("1".equals(hp)) || (!"0".equals(hp) && Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_ALLOWED, "true")));
                boolean prefer = allow && ("1".equals(hp)) || (!"0".equals(hp) && Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_PREFERRED, "true")));
                HtmlMode allowHTML = prefer ? HtmlMode.PREFER : allow ? HtmlMode.ALLOW : link ? HtmlMode.LINK : HtmlMode.NONE;
                showMessage(out, sessionObject, mc, showUIDL, buttonPressed(request, DELETE), allowHTML);
                buf.append("<script src=\"/susimail/js/toggleHeaders.js?").append(CoreVersion.VERSION).append("\"></script>\n")
                   .append("<script src=/susimail/js/htmlView.js></script>\n")
                   .append("<script src=\"/susimail/js/HtmlSanitizer.js?").append(CoreVersion.VERSION).append("\"></script>\n")
                   .append("<script src=\"/susimail/js/markdown.js?").append(CoreVersion.VERSION).append("\"></script>\n");
            } else if (state == State.NEW) {showCompose(out, sessionObject, request);}
            else if (state == State.CONFIG) {
                showConfig(out, folder, configSaveNotice(sessionObject.mailbox != null,
                                                        Config.hasConfigFile()));
            }

            if (isLogin) {
                buf.append("\n<div class=footer>\n<script src=/js/togglePassword.js></script>\n<p class=footer>")
                   .append(_t("{0} is an I2P-exclusive service provided by {1}.", "<b>I2PMail</b>",
                           "<a href=\"http://hq.postman.i2p/\" target=_blank rel=noreferrer>Postman</a>")).append(' ')
                   .append(_t("{0} webmail client &copy; Susi 2004-2005.", "<b>SusiMail</b>"))
                   .append("</p>\n</div>\n");
            }
            buf.append("</form>\n</div>\n<span data-iframe-height></span>\n");
            if (sessionObject.isFetching) {
                buf.append("<script id=autorefresh type=module src=\"/susimail/js/refreshInbox.js?")
                   .append(CoreVersion.VERSION).append("\"></script>\n");
            }
            if (!isLogin) {
                buf.append("<script src=/susimail/js/deleteMail.js></script>\n");
            }
            if (isList) {
                boolean showPreviews = Boolean.parseBoolean(Config.getProperty(CONFIG_ENABLE_MAIL_PREVIEWS));
                if (showPreviews) {
                    buf.append("<script src=/susimail/js/previewMail.js type=module></script>\n");
                }
            }
            buf.append("<style>body{display:block;pointer-events:auto}</style>\n");
            buf.append("</body>\n</html>");

            out.print(buf.toString());
            out.flush();
            buf.setLength(0);
        } // sync sessionObject
    }

    /**
     * <p>Renders the notification banners if needed.
     *
     * This separates errors and info/notes so that each type is handled independently,
     * and at most one of each is shown.
     *
     * @param buf The StringBuilder to append markup to.
     * @param showRefresh Whether a refresh indicator should be shown.
     * @param sessionObject The current session context.
     * @since 0.9.68+
     */
    private static void renderNotifications(StringBuilder buf, boolean showRefresh,
                                            SessionObject sessionObject) {

        String currentError = (sessionObject != null) ? sessionObject.error : null;
        String currentInfo  = (sessionObject != null) ? sessionObject.info  : null;

        // Normalize for stable comparison
        if (currentError != null) currentError = currentError.trim();
        if (currentInfo  != null) currentInfo  = currentInfo.trim();

        boolean errorChanged = sessionObject != null &&
                               !safeEquals(sessionObject.lastError, currentError);
        boolean infoChanged  = sessionObject != null &&
                               (!safeEquals(sessionObject.lastInfo, currentInfo) || showRefresh);

        boolean hasError = currentError != null && !currentError.isEmpty();
        boolean hasInfo  = (currentInfo != null && !currentInfo.isEmpty()) || showRefresh;

        if (!(hasError || hasInfo)) return;

        // Build wrapper once
        buf.append("<div id=notify class=\"notifications");
        if (hasError) buf.append(" msgerror");
        if (hasInfo)  buf.append(" ").append("msginfo");
        buf.append("\">");

        // Emit error block only on change
        if (hasError && errorChanged) {
            buf.append("<p class=error>")
               .append(quoteHTML(currentError).replace("\n", "<br>"))
               .append("</p>");
            if (sessionObject != null) sessionObject.lastError = currentError;
        }

        // Emit info block only on change
        if (hasInfo && infoChanged) {
            StringBuilder info = new StringBuilder();
            info.append("<p class=info><b>");
            if (sessionObject != null && sessionObject.isFetching) {
                info.append(_t("Loading messages, please wait...").replace("...", "&hellip;"))
                    .append("<br>");
            }
            if (sessionObject != null && sessionObject.isFetching) {
                info.append(_t("Checking for new messages on server")).append("&hellip;<br>");
            }
            // A mailbox bigger than one refresh can fetch says so, rather than
            // presenting a short list as the whole folder
            MailCache inbox = sessionObject != null ? sessionObject.caches.get(DIR_FOLDER) : null;
            String fetchNote = inbox != null ? inbox.getFetchNote() : null;
            if (fetchNote != null && !fetchNote.isEmpty())
                info.append(quoteHTML(fetchNote)).append("<br>");
            if (showRefresh) {
                info.append("<noscript>").append(_t("Refresh the page for updates"))
                    .append("<br></noscript>");
            }
            if (currentInfo != null && !currentInfo.isEmpty()) {
                info.append(quoteHTML(currentInfo).replace("\n", "<br>"));
            }
            info.append("</b></p>");
            buf.append(info);
            if (sessionObject != null) sessionObject.lastInfo = currentInfo;
        }

        buf.append("</div>");
    }

    /**
     * <p>Determine if a user-provided override.css file is active.
     *
     * @return true if an override.css exists in the current theme's
     * susimail directory
     * @since 0.9.65+
     */
    public boolean isOverrideCssActive() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        String theme = ctx.getProperty(RC_PROP_THEME, DEFAULT_THEME);
        String slash = String.valueOf(java.io.File.separatorChar);
        String themeBase = ctx.getBaseDir().getAbsolutePath() + slash + "docs" + slash + "themes" +
                           slash + "susimail" + slash + theme + slash;
        File overrideCss = new File(themeBase + "override.css");
        return overrideCss.exists();
    }

    /**
     * <p>Redirect a POST to a GET (P-R-G), replacing the query string.
     *
     * @param req the current request, source of the redirect URL
     * @param resp the response the 303 status and Location header are set on
     * @param q starting with '?' or null
     * @throws IOException if the response output stream cannot be opened
     * @since 0.9.33 adapted from I2PSnarkServlet
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    private void sendRedirect(HttpServletRequest req, HttpServletResponse resp, String q) throws IOException {
        String url = req.getRequestURL().toString();
        StringBuilder buf = new StringBuilder(128);
        int qq = url.indexOf('?');
        if (qq >= 0)
            url = url.substring(0, qq);
        buf.append(url);
        if (q != null && !q.isEmpty() && q.indexOf('\n') < 0 && q.indexOf('\r') < 0)
            buf.append(q.replace("&amp;", "&"));  // no you don't html escape the redirect header
        resp.setHeader("Location", buf.toString());
        resp.setStatus(303);
        resp.getOutputStream().close();
        if (_log.shouldDebug()) _log.debug("Redirecting the form POST to a GET: " + q);
    }

    /**
     * <p>Translate with the console bundle.
     *
     * @param s the English string to look up
     * @param ctx the app context supplying the translation
     * @return the translated string, or the original if untranslated
     * @since 0.9.27
     */
    private static String consoleGetString(String s, I2PAppContext ctx) {
        return Translate.getString(s, ctx, CONSOLE_BUNDLE_NAME);
    }

    /**
     * <p>The name of the file inside a downloaded attachment's ZIP archive. That name
     * comes straight out of the message's Content-Disposition header, so it can
     * carry a path: an entry named ../../evil.sh lands outside the directory the
     * user chose to extract into. The sanitizer the HTTP header already uses maps
     * every path separator to an underscore, and the entry has to be named with
     * the same result. A name the sanitizer leaves empty, or as a bare dot, becomes
     * a placeholder, because no extractor can name an entry that.
     *
     * @param raw the filename as the message header gave it, never null
     * @return one path segment, never empty and never a bare dot
     * @since 0.9.72+
     */
    static String zipEntryName(String raw) {
        String name = FilenameUtil.sanitizeFilename(raw);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            return "attachment";
        }
        return name;
    }

    /**
     * <p>Stream one attachment part to the browser.
     *
     * @param sessionObject the current session, used for logging
     * @param part the MIME part to stream, or null for nothing to send
     * @param response the response the attachment is written to, zipped
     *                 unless isRaw
     * @param isRaw if true, don't zip it
     * @return true if the part was written to the response, false if the part
     *         was null or the write threw an IOException
     */
    private static boolean sendAttachment(SessionObject sessionObject, MailPart part, HttpServletResponse response, boolean isRaw) {
        boolean shown = false;
        if (part != null) {
            Log log = sessionObject.log;
            String name = part.filename;
            if (name == null) {
                name = part.name;
                if (name == null) {
                    name = part.description;
                    if (name == null)
                        name = "part" + part.getID();
                }
            }
            String name2 = zipEntryName(name);
            String name3 = FilenameUtil.encodeFilenameRFC5987(name);
            response.setHeader("Cache-Control", "no-cache, private, max-age=604800");
            if (isRaw) {
                OutputStream out = null;
                try {
                    response.addHeader("Content-Disposition", "inline; filename=\"" + name2 + "\"; " + "filename*=" + name3);
                    if (part.type != null) {response.setContentType(part.type);}
                    if (part.charset != null) {response.setCharacterEncoding(part.charset);}
                    out = response.getOutputStream();
                    if ("text/html".equals(part.type)) {
                        I2PAppContext ctx = I2PAppContext.getGlobalContext();
                        String theme = ctx.getProperty(RC_PROP_THEME, DEFAULT_THEME);
                        // mark where the message ends, so the page holding the frame can
                        // size it; no script is injected, the frame runs none
                        String frameEnd = "\n<span id=endOfPage data-iframe-height></span>\n";
                        // inject dark mode theme into iframe if dark/midnight theme active
                        boolean enableDarkMode = Boolean.parseBoolean(Config.getProperty(CONFIG_HTML_ENABLE_DARKMODE, "true"));
                        if ((theme.contains("dark") || theme.contains("night")) && enableDarkMode) {
                            frameEnd += "<link rel=stylesheet href=/themes/susimail/darkModeHTML.css>";
                        }
                        String webBug = "<span class=webBug title=\"" + _t("Removed tracking image placeholder") + "\" hidden></span>";
                        out = new RegexOutputStream(out, "src=\"http", "data-src-blocked=\"http", ""); // defang remote images
                        out = new RegexOutputStream(out, "src=\"//", "data-src-blocked=\"//", ""); // defang remote images
                        out = new RegexOutputStream(out, "src=http", "data-src-blocked=http", ""); // defang remote images
                        out = new RegexOutputStream(out, "src=//", "data-src-blocked=//", ""); // defang remote images
                        out = new RegexOutputStream(out, "<img*height: 1px *>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*height: 1px\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*height:1px *>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*height:1px\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*height=\"1\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*height=1 *>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width: 1px*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width: 1px\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width:1px*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width:1px\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width=\"1\"*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "<img*width=1*>", webBug, ""); // remove tracking images
                        out = new RegexOutputStream(out, "</body>", frameEnd + "</body>", frameEnd);
                        // convert cid: urls to /susimail/?cid= urls
                        out = new RegexOutputStream(out, " src=\"cid:", " src=\"/susimail/?msg=" + Base64.encode(part.uidl) + "&amp;cid=", null);
                        // don't set content length, as it may change due to replacements
                    } else {
                        if (part.decodedLength >= 0) {response.setContentLength(part.decodedLength);}
                    }
                    if (log.shouldDebug()) {log.debug("Sending raw attachment " + name + " length " + part.decodedLength);}
                    part.decode(0, new OutputStreamBuffer(out));
                    shown = true;
                } catch (IOException e) {
                    log.error("Error sending raw attachment " + name + " length " + part.decodedLength, e);
                } finally {
                    if (out != null)
                        try {out.close();} catch (IOException ioe) { /* ignored */ }
                }
            } else {
                ZipOutputStream zip = null;
                try {
                    zip = new ZipOutputStream(response.getOutputStream());
                    response.setContentType("application/zip; name=\"" + name2 + ".zip\"");
                    response.addHeader("Content-Disposition", "attachment; filename=\"" + name2 + ".zip\"; " +
                                       "filename*=" + name3 + ".zip");
                    ZipEntry entry = new ZipEntry(name2);
                    zip.putNextEntry(entry);
                    // was 2
                    part.decode(0, new OutputStreamBuffer(zip));
                    zip.closeEntry();
                    zip.finish();
                    shown = true;
                } catch (IOException e) {
                    log.error("Error sending zip attachment " + name + " length " + part.decodedLength, e);
                } finally {
                    if (zip != null)
                        try {zip.close();} catch (IOException ioe) { /* ignored */ }
                }
            }
        }
        return shown;
    }

    /**
     * <p>Send the mail to be saved by the browser.
     *
     * @param sessionObject the current session, used for logging a failed
     *                      copy
     * @param mail the message whose raw body is copied out
     * @param response the response the .eml file is written to
     * @return true if the message was copied to the response, false if it has
     *         no body or the copy threw an IOException
     * @since 0.9.18
     */
    private static boolean sendMailSaveAs(SessionObject sessionObject, Mail mail,
                         HttpServletResponse response) {
        Buffer content = mail.getBody();
        if (content == null)
            return false;
        String name;
        if (mail.subject.length() > 0)
            name = mail.subject.trim() + ".eml";
        else
            name = "message.eml";
        String name2 = FilenameUtil.sanitizeFilename(name);
        String name3 = FilenameUtil.encodeFilenameRFC5987(name);
        InputStream in = null;
        try {
            response.setContentType("message/rfc822");
            long sz = mail.getSize();
            if (sz > 0 && sz <= Integer.MAX_VALUE)
                response.setContentLength((int) sz);
            response.setHeader("Cache-Control", "no-cache, private, max-age=604800");
            response.addHeader("Content-Disposition", "attachment; filename=\"" + name2 + "\"; " +
                               "filename*=" + name3);
            in = content.getInputStream();
            DataHelper.copy(in, response.getOutputStream());
            return true;
        } catch (IOException e) {
            Log log = sessionObject.log;
            if (log.shouldDebug()) log.debug("Save-As", e);
            return false;
        } finally {
            if (in != null) try {in.close();} catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Take the data from the request, and put it in a StringBuilder
     * suitable for writing out as a Draft.
     *
     * We do no validation of recipients, total length, sender, etc. here.
     *
     * @param sessionObject only for error messages and attachments. All other data is in the request.
     * @param request the current HTTP request, read for the compose form
     *                fields
     * @return null on error
     * @since 0.9.35
     */
    private static StringBuilder composeDraft(SessionObject sessionObject, RequestWrapper request) {
        String from = request.getParameter(NEW_FROM);
        String to = request.getParameter(NEW_TO);
        String cc = request.getParameter(NEW_CC);
        String bcc = request.getParameter(NEW_BCC);
        String subject = request.getParameter(NEW_SUBJECT);
        String text = request.getParameter(NEW_TEXT, "");
        List<Attachment> attachments = sessionObject.attachments;
        return composeDraft(sessionObject, from, to, cc, bcc, subject, text, attachments);
    }

    /**
     * <p>Take the data from the parameters, and put it in a StringBuilder
     * suitable for writing out as a Draft.
     *
     * We do no validation of recipients, total length, sender, etc. here.
     * All params except session may be null.
     *
     * @param sessionObject only for error messages. All data is in the parameters.
     * @param from the From header value, replaced by the default sender when
     *             the sender is fixed in the config
     * @param to the To recipients, a comma-separated list
     * @param cc the Cc recipients, a comma-separated list
     * @param bcc the Bcc recipients, kept only in the draft
     * @param subject the subject line, "no subject" when blank
     * @param text the message body, quoted-printable encoded
     * @param attachments the files to attach, null for none
     * @return null on error, with the reason appended to the session's error
     *         field
     * @since 0.9.35
     */
    private static StringBuilder composeDraft(SessionObject sessionObject,
                                              String from, String to, String cc, String bcc,
                                              String subject, String text, List<Attachment> attachments) {
        boolean ok = true;
        if (subject == null || subject.trim().length() <= 0)
            subject = _t("no subject");
        else
            subject = subject.trim();

        boolean fixed = Boolean.parseBoolean(Config.getProperty(CONFIG_SENDER_FIXED, "true"));
        if (fixed) {
            from = getDefaultSender(sessionObject);
        }
        ArrayList<String> toList = new ArrayList<>();
        ArrayList<String> ccList = new ArrayList<>();
        ArrayList<String> bccList = new ArrayList<>();

        // no validation
        Mail.getRecipientsFromList(toList, to, ok);
        Mail.getRecipientsFromList(ccList, cc, ok);
        Mail.getRecipientsFromList(bccList, bcc, ok);

        Encoding qp = EncodingFactory.getEncoding("quoted-printable");
        Encoding hl = EncodingFactory.getEncoding("HEADERLINE");

        StringBuilder body = null;
        if (ok) {
            boolean multipart = attachments != null && !attachments.isEmpty();
            if (multipart) {
                // use Draft just to write out attachment headers
                Draft draft = new Draft("");
                for (Attachment a : attachments) {
                    draft.addAttachment(a);
                }
                body = draft.encodeAttachments();
            } else {
                body = new StringBuilder(1024);
            }
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            body.append("Date: ").append(RFC822Date.to822Date(ctx.clock().now())).append("\r\n");
            // todo include real names, and headerline encode them
            if (from != null)
                body.append("From: ").append(from).append("\r\n");
            Mail.appendRecipients(body, toList, "To: ");
            Mail.appendRecipients(body, ccList, "Cc: ");
            // only for draft
            Mail.appendRecipients(body, bccList, Draft.HDR_BCC);
            Log log = sessionObject.log;
            try {
                body.append(hl.encode("Subject: " + subject));
            } catch (EncodingException e) {
                ok = false;
                sessionObject.error += e.getMessage() + '\n';
                if (log.shouldDebug()) log.debug("Draft subj", e);
            }
            body.append("MIME-Version: 1.0\r\nContent-type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n");
            try {
                body.append(qp.encode(text));
                int len = body.length();
                if (body.charAt(len - 2) != '\r' && body.charAt(len - 1) != '\n')
                    body.append("\r\n");
            } catch (EncodingException e) {
                ok = false;
                sessionObject.error += e.getMessage() + '\n';
                if (log.shouldDebug()) log.debug("Draft body", e);
            }
        }
        return ok ? body : null;
    }

    /**
     * <p>Write out the draft.
     *
     * @param sessionObject only for error messages.
     * @param uidl the UIDL identifying the draft in the Drafts folder
     * @param draft the composed draft text to write out
     * @return true if the draft was written to the Drafts folder, false if there is
     *         no Drafts folder or the write failed
     * @since 0.9.35
     */
    private static boolean saveDraft(SessionObject sessionObject, String uidl, StringBuilder draft) {
        Log log = sessionObject.log;
        if (log.shouldDebug()) log.debug("Save as draft: " + uidl);
        MailCache toMC = sessionObject.caches.get(DIR_DRAFTS);
        if (toMC == null) {
            sessionObject.error += _t("Unable to save mail.") + ' ' + _t("No Drafts folder?") + '\n';
            return false;
        }
        // serialize draft/sent writes against each other (SM-L2)
        synchronized(toMC.getWriteLock()) {
            return saveDraftLocked(log, sessionObject, toMC, uidl, draft);
        }
    }

    /**
     * <p>Caller must hold the MailCache write lock.
     *
     * @param log the session log, used for debug messages
     * @param sessionObject the current session; the failure reason is
     *                      appended to its error field
     * @param toMC the Drafts cache to write into
     * @param uidl the UIDL identifying the draft in that cache
     * @param draft the composed draft text, null if composing failed
     * @return true if the draft was written, false on any error
     */
    private static boolean saveDraftLocked(Log log, SessionObject sessionObject, MailCache toMC,
                                           String uidl, StringBuilder draft) {
        Writer wout = null;
        boolean ok = false;
        Buffer buffer = null;
        try {
            waitForLoad(sessionObject, toMC);
            if (draft == null)
                throw new IOException("Draft compose error");  // composeDraft added error messages
            buffer = toMC.getFullWriteBuffer(uidl);
            wout = new BufferedWriter(new OutputStreamWriter(buffer.getOutputStream(), StandardCharsets.ISO_8859_1));
            SMTPClient.writeMail(wout, draft, null, null);
            if (log.shouldDebug()) log.debug("Saved as draft: " + uidl);
            ok = true;
        } catch (IOException ioe) {
            sessionObject.error += _t("Unable to save mail.") + ' ' + ioe.getMessage() + '\n';
            if (log.shouldDebug()) log.debug("Unable to save as draft: " + uidl, ioe);
        } finally {
            if (wout != null) try {wout.close();} catch (IOException ioe) { /* ignored */ }
            if (buffer != null)
                toMC.writeComplete(uidl, buffer, ok);
        }
        return ok;
    }

    /**
     * <p>Take the data from the request, and put it in a StringBuilder
     * suitable for writing out as a Draft.
     *
     * @param sessionObject only for error messages. All data is in the draft.
     * @param draft the saved draft message to send, read for sender,
     *              recipients, subject, and attachments
     * @return true if the message passed validation and was handed to the SMTP
     *         client, false if any check failed and no send was attempted
     */
    private static boolean sendMail(SessionObject sessionObject, Draft draft) {
        boolean ok = true;

        String from = draft.sender;
        String[] to = draft.to;
        String[] cc = draft.cc;
        String[] bcc = draft.getBcc();
        String subject = draft.subject;
        List<Attachment> attachments = draft.getAttachments();

        ArrayList<String> toList = new ArrayList<>();
        ArrayList<String> ccList = new ArrayList<>();
        ArrayList<String> bccList = new ArrayList<>();
        ArrayList<String> recipients = new ArrayList<>();

        String sender = null;

        if (from == null || !Mail.validateAddress(from)) {
            ok = false;
            sessionObject.error += _t("Found no valid sender address.") + '\n';
        }
        else {
            sender = Mail.getAddress(from);
            if (sender == null || sender.isEmpty()) {
                ok = false;
                sessionObject.error += _t("Found no valid address in \\''{0}\\''.", quoteHTML(from)) + '\n';
            }
        }

        ok = Mail.getRecipientsFromList(toList, to, ok);
        ok = Mail.getRecipientsFromList(ccList, cc, ok);
        ok = Mail.getRecipientsFromList(bccList, bcc, ok);

        recipients.addAll(toList);
        recipients.addAll(ccList);
        recipients.addAll(bccList);

        if (toList.isEmpty()) {
            ok = false;
            sessionObject.error += _t("No recipients found.") + '\n';
        }
        Encoding hl = EncodingFactory.getEncoding("HEADERLINE");

        // Not perfectly accurate but close
        long total = draft.getSize();
        boolean multipart = attachments != null && !attachments.isEmpty();
        if (multipart) {
            for(Attachment a : attachments) {
                total += a.getSize();
            }
        }
        if (total > SMTPClient.BINARY_MAX_SIZE) {
            ok = false;
            sessionObject.error += _t("Email is too large, max is {0}",
                                      DataHelper.formatSize2(SMTPClient.BINARY_MAX_SIZE, false) + 'B') + '\n';
        }

        if (ok) {
            StringBuilder body = new StringBuilder(1024);
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            body.append("Date: ").append(RFC822Date.to822Date(ctx.clock().now())).append("\r\n");
            // todo include real names, and headerline encode them
            body.append("From: ").append(from).append("\r\n");
            Mail.appendRecipients(body, toList, "To: ");
            Mail.appendRecipients(body, ccList, "Cc: ");
            try {
                body.append(hl.encode("Subject: " + subject.trim()));
            } catch (EncodingException e) {
                ok = false;
                sessionObject.error += e.getMessage();
            }

            String boundary = "_=" + ctx.random().nextLong();
            if (multipart) {
                body.append("MIME-Version: 1.0\r\n" +
                                 "Content-type: multipart/mixed; boundary=\"" + boundary + "\"\r\n\r\n");
            }
            else {
                body.append("MIME-Version: 1.0\r\nContent-type: text/plain; charset=utf-8\r\n" +
                                 "Content-Transfer-Encoding: quoted-printable\r\n\r\n");
            }
            // TODO pass the text separately to SMTP and let it pick the encoding
            if (multipart)
                body.append("--" + boundary + "\r\nContent-type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n");
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
                writeDraftBody(draft, baos);
                body.append(baos.toString("ISO-8859-1"));
            } catch (IOException ioe) {
                ok = false;
                sessionObject.error += ioe.getMessage() + '\n';
            }

            if (ok) {
                Runnable es = new EmailSender(sessionObject, draft, sender, recipients, body, attachments, boundary);
                Thread t = new I2PAppThread(es, "EmailSender");
                sessionObject.info += _t("Sending mail.") + '\n';
                t.start();
            }
        }
        if (!ok)
            sessionObject.error = _t("Error sending mail") + '\n' + sessionObject.error;
        return ok;
    }

    /**
     * <p>Threaded sending.
     * @since 0.9.35
     */
    private static class EmailSender implements Runnable {
        /** <p>The session sending the mail. */
        private final SessionObject sessionObject;
        /** <p>The draft being sent. */
        private final Draft draft;
        /** <p>The SMTP host to connect to. */
        private final String host;
        /** <p>The SMTP login user. */
        private final String user;
        /** <p>The SMTP login password. */
        private final String pass;
        /** <p>The sender address to announce. */
        private final String sender;
        /** <p>The MIME boundary separating the parts. */
        private final String boundary;
        /** <p>The SMTP port to connect to. */
        private final int port;
        /** <p>The addresses to send to. */
        private final List<String> recipients;
        /** <p>The message body text. */
        private final StringBuilder body;
        /** <p>The attachments to include. */
        private final List<Attachment> attachments;

        /**
         * <p>Prepares to send one draft through SMTP.
         *
         * @param so the session sending the mail
         * @param d the draft to send
         * @param s the sender address
         * @param recip the addresses to send to
         * @param bod the body text
         * @param att the attachments to include
         * @param b the MIME boundary
         */
        public EmailSender(SessionObject so, Draft d, String s, List<String> recip,
                           StringBuilder bod, List<Attachment> att, String b) {
            sessionObject = so; draft = d;
            host = so.host; port = so.smtpPort; user = so.user; pass = so.pass;
            sender = s; boundary = b;
            recipients = recip; body = bod; attachments = att;
        }

        /**
         * <p>Hands the queued draft to the SMTP relay and records the outcome.
         */
        @Override
        /**
         * <p>Execute the task.
         */
        public void run() {
            Log log = sessionObject.log;
            if (log.shouldDebug()) log.debug("Sending email through the relay");
            SMTPClient relay = new SMTPClient();
            boolean ok = relay.sendMail(host, port, user, pass, sender, recipients, body,
                                        attachments, boundary);
            if (log.shouldDebug())
                log.debug("Email relay send finished -> " + (ok ? "Sent" : "Failed"));
            synchronized(sessionObject) {
                if (ok) {
                    sessionObject.info += _t("Mail sent.") + '\n';
                    // now delete from drafts
                    draft.clearAttachments();
                    MailCache mc = sessionObject.caches.get(DIR_DRAFTS);
                    if (mc != null) {
                        waitForLoad(sessionObject, mc);
                        mc.delete(draft.uidl);
                        mc.getFolder().removeElement(draft.uidl);
                        if (log.shouldDebug()) log.debug("Sent email deleted from drafts");
                    }
                    // now store to sent
                    // if configured (default true)
                    if (Boolean.parseBoolean(Config.getProperty(CONFIG_COPY_TO_SENT, "true"))) {
                        mc = sessionObject.caches.get(DIR_SENT);
                        if (mc != null) {
                            waitForLoad(sessionObject, mc);
                            I2PAppContext ctx = I2PAppContext.getGlobalContext();
                            String uidl = ctx.random().nextLong() + "sent";
                            Writer wout = null;
                            boolean copyOK = false;
                            Buffer buffer = null;
                            try {
                                buffer = mc.getFullWriteBuffer(uidl);
                                wout = new BufferedWriter(new OutputStreamWriter(buffer.getOutputStream(), StandardCharsets.ISO_8859_1));
                                SMTPClient.writeMail(wout, body,
                                                     attachments, boundary);
                                if (log.shouldDebug()) log.debug("Sent email saved to Sent");
                                copyOK = true;
                            } catch (IOException ioe) {
                                sessionObject.error += _t("Unable to save mail.") + ' ' + ioe.getMessage() + '\n';
                                if (log.shouldDebug()) log.debug("Sent email saved error", ioe);
                            } finally {
                                if (wout != null) try {wout.close();} catch (IOException ioe) { /* ignored */ }
                                if (buffer != null)
                                    mc.writeComplete(uidl, buffer, copyOK);
                            }
                        }
                    }
                } else {
                    sessionObject.error += relay.error;
                    if (log.shouldWarn()) log.warn("Error sending mail: " + relay.error);
                }
                sessionObject.info = sessionObject.info.replace(_t("Sending mail.") + '\n', "");
            }
        }
    }

    @Override
    public void doGet(HttpServletRequest request, HttpServletResponse response)
    throws IOException, ServletException {
        processRequest(request, response, false);
    }

    @Override
    public void doPost(HttpServletRequest request, HttpServletResponse response)
    throws IOException, ServletException {
        if (!allowOrigin(request)) {
            OriginCheck.logDenial(request);
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "Invalid Origin header for POST request");
            return;
        }
        processRequest(request, response, true);
    }

    /**
     * <p>Validate Origin header for POST requests.
     * Allows requests with matching Origin (same-origin), or no Origin header.
     * Rejects cross-origin POST requests to prevent CSRF attacks.
     * <p>
     * The rule is {@link OriginCheck}'s, shared with the console and the other
     * webapps. This copy differed from the console's in two ways that both matter
     * for a mail client: it accepted {@code Origin: null}, the value a sandboxed
     * frame or a data: URL sends, and it waved through an Origin it could not
     * parse.
     *
     * @param request the POST request, read for the Origin and Host headers
     * @return true if the request's Origin is acceptable for its Host
     */
    private boolean allowOrigin(HttpServletRequest request) {
        return OriginCheck.isAllowed(request);
    }

    /**
     * <p>Join the array elements into a comma-separated string.
     *
     * @param arr the values to join, may be null
     * @return the joined string, empty if arr is null
     * @since 0.9.35
     */
    private static String arrayToCSV(String[] arr) {
        StringBuilder buf = new StringBuilder(64);
        if (arr != null) {
            for (int i = 0; i < arr.length; i++) {
                buf.append(arr[i]);
                if (i < arr.length - 1) {buf.append(", ");}
            }
        }
        return buf.toString();
    }

    /**
     * <p>The compose form's message body box, with the text it is showing already
     * escaped. A reply quotes the message it answers, so the text in here is
     * attacker-authored, and written raw a body containing &lt;/textarea&gt;
     * closes the element early and everything after it is markup the browser
     * parses inside susimail's own form. The size comes from the configuration,
     * where either value can be 0 or negative, so both are floored to what a
     * browser will still draw as a box.
     *
     * @param name the form field name the text is posted back under
     * @param cols the configured width in characters, floored at one
     * @param rows the configured height in lines, floored at one
     * @param text the body to show, null for an empty box
     * @return the textarea element, with the body escaped inside it
     * @since 0.9.72+
     */
    static String composeTextarea(String name, int cols, int rows, String text) {
        return "<textarea cols=\"" + Math.max(MIN_COMPOSER_COLS, cols) + "\" rows=\"" +
               Math.max(MIN_COMPOSER_ROWS, rows) + "\" name=\"" + name + "\">" +
               quoteHTML(text) + "</textarea>";
    }

    /**
     * <p>Writes the draft's body bytes, doing nothing for a draft that has no
     * body to write.
     * <p>A draft read back out of the drafts folder can have no part: the cache
     * reader says a draft file always has the body suffix but may hold no body at
     * all, and it parses one anyway so the draft is still listed. Both the send
     * path and the compose form dereferenced {@link Mail#getPart()} without
     * asking, so such a draft threw a NullPointerException the surrounding
     * {@code IOException} handler could not take - the send died on the compose
     * page and the page failed to draw at all. A draft with no body is sent and
     * shown with an empty one.
     *
     * @param draft the draft to take the body from, not null
     * @param out where the body bytes are written, not closed
     * @throws IOException if the body cannot be written out
     * @since 0.9.72+
     */
    static void writeDraftBody(Mail draft, OutputStream out) throws IOException {
        if (!draft.hasPart()) {return;}
        draft.getPart().outputRaw(out);
    }

    /**
     * <p>Decodes the draft's body into the writer as text, doing nothing for a
     * draft that has no body to decode.
     * <p>The same missing-part case as {@link #writeDraftBody(Mail, OutputStream)}:
     * the compose form reads the draft it is showing out of the drafts cache, and
     * a draft with no part is shown with an empty box rather than a failed page.
     * A body that fails partway through decoding is written as far as it got, so
     * a damaged draft stays readable.
     *
     * @param draft the draft to take the body from, not null
     * @param out where the decoded text is written, not closed
     * @throws IOException if the body cannot be decoded
     * @since 0.9.72+
     */
    static void decodeDraftBody(Mail draft, Writer out) throws IOException {
        if (!draft.hasPart()) {return;}
        Buffer ob = new OutputStreamBuffer(new DecodingOutputStream(out, "UTF-8"));
        draft.getPart().decode(0, ob);
    }

    /**
     * <p>Show the compose form.
     *
     * @param out where the form is written
     * @param sessionObject the current session; supplies the Drafts cache and
     *                      pending attachments, errors are appended to it
     * @param request the current HTTP request, read for the draft UIDL and
     *                form values
     */
    private static void showCompose(PrintWriter out, SessionObject sessionObject, RequestWrapper request) {
        StringBuilder buf = new StringBuilder(1024);

        buf.append("<div class=topbuttons>")
           .append(button(SEND, _t("Send"))).append(button(SAVE_AS_DRAFT, _t("Save as Draft"))).append(button(CANCEL, _t("Cancel")))
           .append("</div>\n");

        Draft draft = null;
        String from = "";
        String to = "";
        String cc = "";
        String bcc = "";
        String subject = "";
        String text = "";
        // Rejected and regenerated if it is not base64, the same rule the hidden field
        // written by processRequest() uses, so this page and that field agree
        String b64UIDL = newUIDL(request.getParameter(NEW_UIDL), I2PAppContext.getGlobalContext());

        MailCache drafts = sessionObject.caches.get(DIR_DRAFTS);
        if (drafts == null) {
            sessionObject.error += "No Drafts folder?\n";
            return;
        }

        String newUIDL = Base64.decodeToString(b64UIDL);
        Log log = sessionObject.log;
        if (log.shouldDebug()) log.debug("Show draft: " + newUIDL);
        if (newUIDL != null) {draft = (Draft) drafts.getMail(newUIDL, MailCache.FetchMode.CACHE_ONLY);}
        if (draft != null) {
            // populate from saved draft
            from = draft.sender;
            subject = draft.subject;
            to = arrayToCSV(draft.to);
            cc = arrayToCSV(draft.cc);
            bcc = arrayToCSV(draft.getBcc());
            StringBuilderWriter body = new StringBuilderWriter(1024);
            try {
                decodeDraftBody(draft, body);
            } catch (IOException ioe) {sessionObject.error += "Draft decode error: " + ioe.getMessage() + '\n';}
            text = body.toString();
            List<Attachment> a = draft.getAttachments();
            if (!a.isEmpty()) {
                if (sessionObject.attachments == null) {
                    sessionObject.attachments = new ArrayList<>(a.size());
                } else {sessionObject.attachments.clear();}
                sessionObject.attachments.addAll(a);
            } else if (sessionObject.attachments != null) {sessionObject.attachments.clear();}

            // needed when processing the CANCEL button
            buf.append("<input type=hidden name=\"" + DRAFT_EXISTS + "\" value=1>");
        }

        boolean fixed = Boolean.parseBoolean(Config.getProperty(CONFIG_SENDER_FIXED, "true"));

        if (from.length() <= 0 || !fixed) {from = getDefaultSender(sessionObject);}

        buf.append("<div id=composemail>")
           .append("<table id=newmail width=100%>\n<tr><td colspan=2><hr></td></tr>\n")
           .append("<tr><td class=right>").append(_t("From")).append("</td><td><input type=text size=80 name=\"")
           .append(NEW_FROM).append("\" value=\"").append(quoteDisplay(from)).append("\" ").append((fixed ? "disabled" : ""))
           .append("\"></td></tr>\n")
           .append("<tr><td class=right>").append(_t("To")).append("</td><td><input type=text size=80 name=\"")
           .append(NEW_TO).append("\" value=\"").append(quoteDisplay(to)).append("\"></td></tr>\n")
           .append("<tr><td class=right>").append(_t("Cc")).append("</td><td><input type=text size=80 name=\"")
           .append(NEW_CC).append("\" value=\"").append(quoteDisplay(cc)).append("\"></td></tr>\n")
           .append("<tr><td class=right>").append(_t("Bcc")).append("</td><td><input type=text size=80 name=\"")
           .append(NEW_BCC).append("\" value=\"").append(quoteDisplay(bcc)).append("\"></td></tr>\n")
           .append("<tr><td class=right>").append(_t("Subject")).append("</td>")
           .append("<td><input type=text size=80 name=\"")
           .append(NEW_SUBJECT).append("\" value=\"").append(quoteDisplay(subject)).append("\"></td></tr>\n")
           .append("<tr><td></td><td>")
           .append(composeTextarea(NEW_TEXT,
                                   Config.getProperty(CONFIG_COMPOSER_COLS, DEFAULT_COMPOSER_COLS),
                                   Config.getProperty(CONFIG_COMPOSER_ROWS, DEFAULT_COMPOSER_ROWS),
                                   text))
           .append("</td></tr>\n")
           .append("<tr class=\"bottombuttons spacer\"><td colspan=7><hr></td></tr>\n")
           .append("<tr class=bottombuttons id=addattachment><td class=right>").append(_t("Add Attachment")).append("</td>")
           .append("<td class=left><input type=file size=50% name=\"").append(NEW_FILENAME).append("\" value=\"\">&nbsp;")
           .append(button(NEW_UPLOAD, _t("Add attachment"))).append("</td></tr>\n");
        // TODO: reset button label to "add attachment" when no attachments are visible (currently counts attachments added per session)

        if (sessionObject.attachments != null && !sessionObject.attachments.isEmpty()) {
            boolean wroteHeader = false;
            for(Attachment attachment : sessionObject.attachments) {
                String attachSize = DataHelper.formatSize2(attachment.getSize());
                attachSize = attachSize.replace("i", "");
                if (!wroteHeader) {
                    buf.append("<tr><td class=right>").append(_t("Attachments")).append("</td>");
                    wroteHeader = true;
                } else {buf.append("<tr><td>&nbsp;</td>");}
                buf.append("<td id=attachedfile class=left><label><input type=checkbox class=optbox name=\"check")
                   .append(attachment.id).append("\" value=1>&nbsp;").append(quoteDisplay(attachment.getFileName()));
                buf.append(" <span class=attachSize>(").append(attachSize).append(")</span></label>");
                String type = attachment.getContentType();
                String iconDir = "/themes/susimail/images/";
                if (type != null) {
                    buf.append("<span class=thumbnail><img alt=\"\" src=\"");
                    if (type.startsWith("image/")) {buf.append(myself).append('?').append(DRAFT_ATTACHMENT).append('=').append(attachment.id);}
                    else if (type.startsWith("audio/")) {buf.append(iconDir).append("audio.svg");}
                    else if (type.startsWith("text/")) {buf.append(iconDir).append("text.svg");}
                    else if (type.startsWith("video/")) {buf.append(iconDir).append("video.svg");}
                    else if (type.contains("pgp")) {buf.append(iconDir).append("sig.svg");}
                    else if (type.equals("application/zip") || type.equals("application/x-gtar") ||
                               type.equals("application/x-zip-compressed") || type.equals("application/compress") ||
                               type.equals("application/gzip") || type.equals("application/x-7z-compressed") ||
                               type.equals("application/x-rar-compressed") || type.equals("application/x-tar") ||
                               type.equals("application/x-bzip2")) {
                        buf.append(iconDir).append("compress.svg");
                    } else if (type.equals("application/pdf")) {buf.append(iconDir).append("pdf.svg");}
                    else {buf.append(iconDir).append("generic.svg");}
                    buf.append("\" hidden></span>");
                }
                buf.append("</td></tr>\n");
            }
            // TODO disable in JS if none selected
            buf.append("<tr class=bottombuttons><td>&nbsp;</td><td id=deleteattached class=left>" +
                        button(DELETE_ATTACHMENT, _t("Delete selected attachments")) + "</td></tr>");
        }
        buf.append("</table>\n</div>");
        out.print(buf.toString());
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>The sender string.
     *
     * @param sessionObject the current session, supplying the logged-in user
     * @return the sender as an RFC 822 personal name plus angle-addr, e.g.
     *         Name &lt;user@mail.i2p&gt;, never null
     * @since 0.9.63 pulled out of
     *         {@link #showCompose(PrintWriter, SessionObject, RequestWrapper)}
     */
    private static String getDefaultSender(SessionObject sessionObject) {
        String from;
        String user = sessionObject.user;
        String name = Config.getProperty(CONFIG_SENDER_NAME);
        if (name != null && !name.isEmpty()) {
            name = name.trim();
            if (name.contains(" ")) {from = '"' + name + "\" ";}
            else {from = name + ' ';}
        } else {
            from = "";
        }
        if (user.contains("@")) {
            from += '<' + user + '>';
        } else {
            String domain = Config.getProperty(CONFIG_SENDER_DOMAIN, "mail.i2p");
            if (from.isEmpty()) {
                from = user + ' ';
            }
            from += '<' + user + '@' + domain + '>';
        }
        return from;
    }

    /**
     * <p>Show the login form.
     *
     * @param out where the form is written
     */
    private static void showLogin(PrintWriter out) {
        boolean fixed = Boolean.parseBoolean(Config.getProperty(CONFIG_PORTS_FIXED, "true"));
        String host = Config.getProperty(CONFIG_HOST, DEFAULT_HOST);
        String pop3 = Config.getProperty(CONFIG_PORTS_POP3, Integer.toString(DEFAULT_POP3PORT));
        String smtp = Config.getProperty(CONFIG_PORTS_SMTP, Integer.toString(DEFAULT_SMTPPORT));

        StringBuilder buf = new StringBuilder(3*1024);

        // current postman hq length limits 16/12, new postman version 32/32
        buf.append("<div id=dologin>\n").append("<h1>").append(_t("I2PMail Login")).append("</h1>\n")
           .append("<table width=100%>\n").append("<tr>")
           .append("<td width=30% class=right>").append(_t("User")).append("</td>")
           .append("<td width=40% class=left><input type=text required placeholder=\"").append(_t("Username"))
           .append("\" size=32 autocomplete=\"username\" name=\"").append(USER).append("\" value=\"").append("\"> @mail.i2p</td></tr>\n")
           .append("<tr><td width=30% class=right>").append(_t("Password")).append("</td>")
           .append("<td width=40% class=left><input type=password id=password required placeholder=\"").append(_t("Password"))
           .append("\" size=32 autocomplete=\"current-password\" name=\"pass\" value=\"").append("\">\n")
           .append("<button type=\"button\" class=script id=toggle").append(" title=\"").append(_t("Toggle password visibility"))
           .append("\">Show password</button></td>").append("</tr>\n");
        if (!fixed) {
            buf.append("<tr>").append("<td width=30%>").append(_t("Host")).append("</td>")
               .append("<td width=40%><input type=text size=32 name=\"").append(HOST).append("\" value=\"")
               .append(quoteHTML(host)).append("\"></td></tr>\n")
               .append("<tr>").append("<td width=30%>").append(_t("POP3 Port")).append("</td>")
               .append("<td width=40%><input type=text style=text-align:right size=5 name=\"").append(POP3).append("\" value=\"")
               .append(quoteHTML(pop3)).append("\"></td></tr>\n")
               .append("<tr>").append("<td width=30%>").append(_t("SMTP Port")).append("</td>")
               .append("<td width=40%><input type=text style=text-align:right size=5 name=\"").append(SMTP).append("\" value=\"")
               .append(quoteHTML(smtp)).append("\"></td></tr>\n");
        }
        buf.append("<tr><td colspan=2><hr></td></tr>\n<tr><td colspan=2>").append(button(LOGIN, _t("Login")))
           .append(spacer).append(button(OFFLINE, _t("Read Mail Offline")))
           .append(spacer).append("<a href=\"/susimail/?configure\" id=settings class=fakebutton>").append(_t("Settings"))
           .append("</a></td></tr>\n<tr><td colspan=2><hr>")
           .append("<a href=\"http://hq.postman.i2p/?page_id=14\" target=_blank rel=noreferrer>").append(_t("Learn about I2PMail")).append("</a> | ")
           .append("<a href=\"http://hq.postman.i2p/?page_id=16\" target=_blank rel=noreferrer>").append(_t("Create Account")).append("</a></td>")
           .append("</tr>\n</table>\n</div>\n");

        out.print(buf.toString());
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Show the loading page, refreshed by meta tag.
     *
     * @param out where the page is written
     * @param sessionObject the current session, unused by the current page
     * @param request the current HTTP request, unused by the current page
     * @since 0.9.34
     */
    private static void showLoading(PrintWriter out, SessionObject sessionObject, RequestWrapper request) {
        out.println("<p id=loading><span id=loadbar><b>");
        out.println(_t("Loading messages, please wait..."));
        out.println("</b></span>");
    }

    /**
     * <p>Show the message list for a folder.
     *
     * @param out where the list is written
     * @param sessionObject the current session, supplying the fetch state and
     *                      error output
     * @param mc the cache of the folder to display, supplying the folder and
     *           its pages
     * @param request the current HTTP request, read for paging and sorting
     */
    private static void showFolder(PrintWriter out, SessionObject sessionObject, MailCache mc, RequestWrapper request) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("<div class=topbuttons>\n<div id=mailboxcontrols>");
        sb.append(button(NEW, _t("New"))).append(spacer);

        String folderName = mc.getFolderName();
        String floc = "";

        boolean isFetching = sessionObject.isFetching;
        if (!isFetching) {
            if (folderName.equals(DIR_FOLDER)) {
                sb.append(button(REFRESH, _t("Check Mail"))).append(spacer);
                floc = "";
            } else if (folderName.equals(DIR_DRAFTS)) {
                floc = "";
            } else {
                floc = '&' + CURRENT_FOLDER + '=' + folderName;
            }
        } else {
            sb.append("<a id=pageRefresh class=fakebutton href=/susimail>")
              .append(_t("Refresh Page"))
              .append("</a>");
        }

        boolean isSpamFolder = folderName.equals(DIR_SPAM);
        boolean showToColumn = folderName.equals(DIR_DRAFTS) || folderName.equals(DIR_SENT);


        String domain = Config.getProperty(CONFIG_SENDER_DOMAIN, "mail.i2p");
        String name = folderName.equals(DIR_FOLDER) ? "Inbox" : folderName;
        Folder<String> folder = mc.getFolder();

        // Folder switcher
        sb.append("<div class=folders>")
          .append(button(SWITCH_TO, _t("Change to Folder") + ':'))
          .append(showFolderSelect(folderName, false))
          .append("</div>\n</div>\n");

        // info line
        sb.append("<span id=info><span id=infoUser>")
          .append(sessionObject.user).append("@").append(domain)
          .append("</span> <span id=folderName>").append(name).append("</span>: ")
          .append("<span id=msgcount>").append(ngettext("1 Message", "{0} Messages", folder.getSize()))
          .append("</span>").append(button(LOGOUT, _t("Logout"))).append("</span>");

        // A folder that loaded short says so. The messages are on disk but would not
        // open, usually because the mailbox password changed while the router was
        // stopped, and an inbox that is simply empty reads as lost mail.
        int unreadable = mc.getUnreadableMessages();
        if (unreadable > 0) {
            sb.append("<p class=error id=unreadable>")
              .append(ngettext("One cached message could not be opened and is not listed. It is still on disk.",
                               "{0} cached messages could not be opened and are not listed. They are still on disk.",
                               unreadable))
              .append("</p>\n");
        }

        int page = 1;
        if (folder.getPages() > 1) {
            String sp = request.getParameter(CUR_PAGE);
            if (sp != null) {
                try {page = Integer.parseInt(sp);}
                catch (NumberFormatException nfe) { /* ignored */ }
            }
            folder.setCurrentPage(page);
        }
        renderPageNav(out, folderName, page, folder.getPages(), true);

        String curSort = folder.getCurrentSortBy();
        SortOrder curOrder = folder.getCurrentSortingDirection();

        sb.append("</div>\n<table id=mailbox width=100%>\n<tr class=spacer><td colspan=7><hr></td></tr>\n<tr>\n<th class=\"mailListDate left\">")
          .append(sortHeader(SORT_DATE, _t("Date"), sessionObject.imgPath, curSort, curOrder, page, folderName))
          .append("</th><th class=\"mailListSender left\">")
          .append(sortHeader(SORT_SENDER, showToColumn ? _t("To") : _t("From"), sessionObject.imgPath, curSort, curOrder, page, folderName))
          .append("</th><th class=\"mailListAttachment center\"></th><th class=\"mailListSubject left\">")
          .append(sortHeader(SORT_SUBJECT, _t("Subject"), sessionObject.imgPath, curSort, curOrder, page, folderName))
          .append("</th><th class=\"mailListFlagged center\"></th><th class=\"mailListSize right\">")
          .append(sortHeader(SORT_SIZE, _t("Size"), sessionObject.imgPath, curSort, curOrder, page, folderName))
          .append("</th><th class=\"mailListDelete center\" title=\"")
          .append(_t("Mark for deletion"))
          .append("\"></th></tr>\n");

        int i = 0;

        for (Iterator<String> it = folder.currentPageIterator(); it != null && it.hasNext();) {
            String uidl = it.next();
            Mail mail = mc.getMail(uidl, MailCache.FetchMode.HEADER_CACHE_ONLY);
            if (mail == null || !mail.hasHeader()) {continue;}

            String b64UIDL = Base64.encode(uidl);
            String loc = myself + '?' + (folderName.equals(DIR_DRAFTS) ? NEW_UIDL : SHOW) + '=' + b64UIDL + floc;
            String jslink = "tdclick\" data-url=\"" + loc + "\"";

            String rowHtml = renderMailRow(mail, b64UIDL, loc, jslink, isSpamFolder, showToColumn);

            sb.append(rowHtml);
            i++;
        }
        if (i == 0) {
            sb.append("<tr><td colspan=7>\n<div id=emptymailbox><i>")
              .append(_t("No messages"))
              .append("</i>\n</div>\n</td></tr>\n");
        }

        sb.append("<tr class=\"bottombuttons spacer\"><td colspan=7></td></tr>\n");
        if (folder.getPages() > 1 && i > 30) {
            sb.append("<tr id=pagenavbottom><td colspan=7>");
            renderPageNav(out, folderName, page, folder.getPages(), false);
            sb.append("</td></tr>");
        }

        if (i > 0) {
            if (sessionObject.reallyDelete) {
                if (i > 25) {sb.append("<tr class=\"bottombuttons floating\" ");}
                else {sb.append("<tr class=bottombuttons ");}
                sb.append("id=confirmdelete><td colspan=7>");
                if (i > 25) {sb.append("<p class=\"error floating\" ");}
                else {sb.append("<p class=error ");}
                sb.append("id=nukemail><span>")
                  .append(_t("Really delete the marked messages?"))
                  .append("</span><br>")
                  .append(button(REALLYDELETE, _t("Yes, really delete them!")))
                  .append("&nbsp;")
                  .append(button(CLEAR, _t("Cancel")))
                  .append("</p></td>");
            } else {
                sb.append("<tr class=bottombuttons><td class=left colspan=3>")
                  .append(button(CONFIGURE, _t("Settings")))
                  .append("</td><td class=right colspan=4>")
                  .append(button(DELETE, _t("Delete Selected")))
                  .append("<span class=script>")
                  .append(button(MARKALL, _t("Mark All")))
                  .append("&nbsp;")
                  .append(button(CLEAR, _t("Clear All")))
                  .append("</span></td>");
            }
        }

        sb.append("</tr>\n</table>\n");
        out.print(sb.toString());
    }

    /**
     * <p>Renders a single mail row for the mailbox list.
     *
     * This method encapsulates all per-row HTML construction for a given mail item.
     * It returns the row markup as a String so the caller can append it to the
     * overall page builder. The caller is responsible for providing the correct
     * state (spam status, whether to show "To" vs "From", sorting context, etc.).
     *
     * @param mail the message to render, read for its flags, date, subject,
     *             sender, and recipients
     * @param b64UIDL the Base64-encoded UIDL of the mail used for identifiers
     * @param loc the URL that the row should link to when opened
     * @param jslink the CSS class string that enables JavaScript-driven row
     *               interactions
     * @param isSpamFolder true if the current folder is the spam folder,
     *                     rendering its rows in spam style
     * @param showToColumn true to show the "To" column, false to show "From"
     * @return the HTML markup for a single &lt;tr&gt; representing the mail
     *         row, never null
     */
    private static String renderMailRow(Mail mail, String b64UIDL, String loc, String jslink, boolean isSpamFolder,
                                        boolean showToColumn) {
        // Determine row type
        String type;
        if (mail.isSpam()) {type = "linkspam";}
        else if (mail.isNew()) {type = "linknew";}
        else if (isSpamFolder) {type = "linkspam";}
        else {type = "linkold";}

        String link = "<a href=\"" + loc + "\" class=" + type + ">";

        // Checkbox state (simplified: caller can adapt if they need exact parity with original logic)
        boolean idChecked = false;
        // The original flow derives idChecked from request parameters and session flags.
        // If you need exact parity, pass an already-computed idChecked or the RequestWrapper
        // to compute it here. For a drop-in helper, we'll rely on caller-supplied idChecked.
        // To keep this method self-contained, idChecked remains false by default.

        String subj = escapeHtml(mail.shortSubject);
        if (subj.length() <= 0) {subj = "<i>" + _t("no subject") + "</i>";}

        StringBuilder sb = new StringBuilder(2048);
        sb.append("<tr class=mailEntry>").append(renderDateCell(mail, jslink));

        if (showToColumn) {
            if (mail.to != null) {
                StringBuilder buf = new StringBuilder(mail.to.length * 16);
                for (int j = 0; j < mail.to.length; j++) {
                    buf.append(mail.to[j]);
                    if (j < mail.to.length - 1) {buf.append(", ");}
                    if (buf.length() > 45) {break;}
                }
                String to = escapeHtml(buf.toString().replaceAll("@.*", ""));
                if (to.contains("(")) {
                    int index = to.indexOf("(");
                    to = to.substring(0, index);
                }
                boolean trim = to.length() > 45;
                if (trim) {to = ServletUtil.truncate(to, 42);}
                to = quoteDisplay(to);
                sb.append("<td class=\"mailListSender ")
                  .append(jslink)
                  .append(" title=\"")
                   .append(buildRecipientLine(mail.to).replace("\"", "")).append("\">")
                  .append(link).append(to);
                if (trim) {sb.append("…");}
                sb.append("</a></td>");
            } else {
                sb.append("<td class=\"mailListSender ").append(jslink).append("></td>");
            }
        } else {
            sb.append("<td class=\"mailListSender ").append(jslink).append(" title=\"")
              .append(mail.sender.replace("\"", "")).append("\">");
            String shortSender = mail.shortSender;
            if (shortSender.contains("(")) {
                int index = shortSender.indexOf("(");
                shortSender = escapeHtml(shortSender.substring(0, index));
            }
            sb.append(link).append(shortSender.replaceAll("@.*", "").replace("&lt;", "").replace("&gt;", ""))
              .append("</a></td>");
        }

        boolean isHTML = mail.getAttachmentType().equals("html");
        sb.append("<td ").append(isHTML ? "title=\"" + _t("Message contains HTML") + "\"" : "")
          .append(" class=\"mailListAttachment ")
          .append(mail.hasAttachment() || mail.getAttachmentType().equals("html") ? "isAttached " : "")
          .append(isHTML ? "htmlMessage " : "")
          .append(jslink)
          .append("></td><td class=\"mailListSubject ")
          .append(jslink)
          .append(">")
          .append(link)
          .append(subj)
          .append("</a></td><td class=\"mailListFlagged ");
        if (mail.isNew() && !mail.isSpam()) {sb.append("new ");}
        else if (mail.isSpam()) {sb.append("spam ");}
        sb.append(jslink).append(">");
        if (mail.isNew() && !mail.isSpam()) {
            sb.append("<img src=/susimail/icons/flag_green.png alt=\"\" title=\"")
              .append(_t("Message is new"))
              .append("\">");
        } else if (isSpamFolder || mail.isSpam()) {
            sb.append("<img src=/susimail/icons/flag_red.png alt=\"\" title=\"")
              .append(_t("Message is spam"))
              .append("\">");
        }

        sb.append("<td class=\"mailListSize ").append(jslink).append("><span class=listSize>");
        String mailSize = mail.getSize() > 0 ? DataHelper.formatSize2(mail.getSize()) + "B" : "???";
        if (mail.getSize() > 0) {mailSize = mailSize.replace("&#8239;", "<span class=listSizeUnit>").replace("iB", "");}
        else {mailSize = "<span class=unknown title=\"" + _t("Message body not downloaded") + "\">???";}
        sb.append(mailSize)
          .append("</span></span></td><td class=mailListDelete><input type=checkbox class=\"optbox delete1\" name=\"check")
          .append(b64UIDL)
          .append("\" value=1 ")
          .append(idChecked ? "checked" : "")
          .append("></td></tr>\n");

        return sb.toString();
    }

    /**
     * <p>Builds the HTML for the date cell of a mail row.
     * @param mail The Mail object for which the date cell is being rendered
     * @param jslink The string used to enable JavaScript-driven row interactions
     * @return the date cell markup, empty if mail is null
     * @since 0.9.68+
     */
    private static String renderDateCell(Mail mail, String jslink) {
        if (mail == null) {
            return "";
        }
        String dateOnly = (mail.dateOnly != null) ? mail.dateOnly : "";
        String formatted = mail.localFormattedDate;
        formatted = formatted.replace(",", "")
                             .replace("/", "</span>&#8239;/&#8239;<span>")
                             .replace(":", "&#8239;:&#8239;")
                             .replaceFirst(" ", "</span></span>&nbsp;<span class=listTime>")
                             .replace(" AM", "&#8239;<span class=listClock>AM</span>")
                             .replace(" PM", "&#8239;<span class=listClock>PM</span>");

        return "<td class=\"mailListDate "
            + jslink
            + " title=\""
            + dateOnly
            + "\"><span class=listDate title=\""
            + mail.dateOnly
            + "\"><span>"
            + formatted
            + "</span></td>";
    }

    /**
     * <p>HTML escaping helper.
     *
     * @param s the text to escape, may be null
     * @return the escaped text, empty if s is null or empty
     * @since 0.9.68+
     */
    private static String escapeHtml(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&#39;"); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * <p>Render pagination controls for a given page.
     * @param out          writer to emit HTML
     * @param folderName   folder being listed, unused by the current markup
     * @param page         current page number (1-based)
     * @param pages        total number of pages
     * @param outputHidden whether to emit hidden inputs to preserve state
     */
    private static void renderPageNav(PrintWriter out, String folderName, int page, int pages, boolean outputHidden) {
        StringBuilder sb = new StringBuilder();

        sb.append("<div class=pagenavcontainer")
          .append(outputHidden ? " hidden" : "")
          .append("><div class=pagenav>");

        if (pages > 1) {
            if (outputHidden) {
                sb.append("<input type=hidden name=\"")
                  .append(CUR_PAGE)
                  .append("\" value=\"")
                  .append(page)
                  .append("\">");
            }

            String firstLabel = _t("First");
            String prevLabel  = _t("Previous");
            if (page <= 1) {
                sb.append(button2(FIRSTPAGE, firstLabel))
                  .append("&nbsp;")
                  .append(button2(PREVPAGE, prevLabel));
            } else {
                if (outputHidden) {
                    sb.append("<input type=hidden name=\"")
                      .append(PREV_PAGE_NUM)
                      .append("\" value=\"")
                      .append(page - 1)
                      .append("\">");
                }
                sb.append(button(FIRSTPAGE, firstLabel))
                  .append("&nbsp;")
                  .append(button(PREVPAGE, prevLabel));
            }

            sb.append("</div><div class=pagenum>")
              .append(page)
              .append("&nbsp;/&nbsp;")
              .append(pages)
              .append("</div><div class=pagenav>");

            String nextLabel = _t("Next");
            String lastLabel = _t("Last");
            if (page >= pages) {
                sb.append(button2(NEXTPAGE, nextLabel))
                  .append("&nbsp;")
                  .append(button2(LASTPAGE, lastLabel));
            } else {
                if (outputHidden) {
                    sb.append("<input type=hidden name=\"")
                      .append(NEXT_PAGE_NUM)
                      .append("\" value=\"")
                      .append(page + 1)
                      .append("\">");
                }
                sb.append(button(NEXTPAGE, nextLabel))
                  .append("&nbsp;")
                  .append(button(LASTPAGE, lastLabel));
            }
        }

        sb.append("</div></div>\n");
        out.print(sb.toString());
    }

    /**
     * <p>HTML select control listing the folders.
     *
     * @param currentName the folder being viewed, left out of the list since
     *                    one cannot move or switch to the current folder
     * @param disableCurrent true for move to folder, false for select folder
     * @return the HTML for the select element, non-null
     * @since 0.9.35
     */
    private static String showFolderSelect(String currentName, boolean disableCurrent) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("<select name=\"")
          .append(NEW_FOLDER)
          .append("\" class=\"")
          .append(disableCurrent ? "moveToFolder" : "switchFolder")
          .append("\">\n");

        for (int i = 0; i < DIRS.length; i++) {
            String dir = DIRS[i];
            if (currentName.equals(dir)) { continue; } // can't move or switch to self
            if (disableCurrent && DIR_DRAFTS.equals(dir)) { continue; } // can't move to drafts

            sb.append("<option value=\"")
              .append(dir)
              .append("\"");
            if (currentName.equals(dir)) { sb.append(" selected"); }
            sb.append(">")
              .append(_t(DISPLAY_DIRS[i]))
              .append("</option>\n");
        }

        sb.append("</select>");
        return sb.toString();
    }

    /**
     * <p>Show one message with its parts.
     *
     * @param out where the rendered message is written
     * @param sessionObject the session holding the mailbox and the view settings
     * @param mc the cache the message is fetched from
     * @param showUIDL the UIDL of the message to show
     * @param reallyDelete was the delete button pushed, if so, show the really delete? message
     * @param allowHTML allow display of text/html parts
     */
    private static void showMessage(PrintWriter out, SessionObject sessionObject, MailCache mc,
                                    String showUIDL, boolean reallyDelete, HtmlMode allowHTML) {
        StringBuilder buf = new StringBuilder(8*1024);

        if (reallyDelete) {
            buf.append("<p class=error id=nukemail>")
               .append("<span>").append(_t("Really delete this message?")).append("</span><br>")
               .append(button(REALLYDELETE, _t("Yes, really delete it!"))).append("&nbsp;")
               .append(button(CANCEL, _t("Cancel"))).append("</p>");
        }
        Mail mail = mc.getMail(showUIDL, MailCache.FetchMode.ALL);
        buf.append("<div class=topbuttons id=readmail>").append(button(NEW, _t("New")) + spacer);
        boolean hasHeader = mail != null && mail.hasHeader();
        if (hasHeader) {
            buf.append(button(REPLY, _t("Reply")));
            // dedup sender/to/cc/us to get a true count of recipients
            Set<String> rep = new HashSet<>();
            if (mail.to != null) {rep.addAll(Arrays.asList(mail.to));}
            if (mail.cc != null) {rep.addAll(Arrays.asList(mail.cc));}
            if (mail.reply == null) {rep.remove(mail.sender);}
            rep.remove('<' + sessionObject.user + '@' + Config.getProperty(CONFIG_SENDER_DOMAIN, "mail.i2p") + '>');
            if (!rep.isEmpty()) {buf.append(button(REPLYALL, _t("Reply All")));}
            buf.append(button(FORWARD, _t("Forward"))).append(button(SAVE_AS, _t("Save As")));
            if (sessionObject.reallyDelete) {
                buf.append(button2(DELETE, _t("Delete")));
            } else {
                buf.append(button(DELETE, _t("Delete")));
            }
        }
        buf.append(button(LOGOUT, _t("Logout")));

        // processRequest() will P-R-G the PREV and NEXT so we have a consistent URL
        buf.append("<div id=messagenav>");
        Folder<String> folder = mc.getFolder();
        if (hasHeader) {
            String uidl = folder.getPreviousElement(showUIDL);
            String text = _t("Previous");
            if (uidl == null || folder.isFirstElement(showUIDL)) {buf.append(button2(PREV, text));}
            else {
                String b64UIDL = Base64.encode(uidl);
                buf.append("<input type=hidden name=\"").append(PREV_B64UIDL).append("\" value=\"").append(b64UIDL).append("\">")
                   .append(button(PREV, text));
            }
            buf.append(spacer);
        }
        int page = folder.getPageOf(showUIDL);
        buf.append("<input type=hidden name=\"").append(CUR_PAGE).append("\" value=\"").append(page).append("\">");
        buf.append(button(LIST, _t("Back to Folder"))).append(spacer);
        if (hasHeader) {
            String uidl = folder.getNextElement(showUIDL);
            String text = _t("Next");
            if (uidl == null || folder.isLastElement(showUIDL)) {
                buf.append(button2(NEXT, text));
            } else {
                String b64UIDL = Base64.encode(uidl);
                buf.append("<input type=hidden name=\"").append(NEXT_B64UIDL).append("\" value=\"").append(b64UIDL).append("\">")
                .append(button(NEXT, text));
            }
            buf.append(spacer);
        }
        buf.append("</div>\n</div>\n").append("<div id=viewmail>");
        // can't move unless has body
        // can't move from drafts
        if (mail != null && mail.hasBody() && mc.getFolderName() != null && !mc.getFolderName().equals(DIR_DRAFTS)) {
            buf.append("<div class=folders>")
               .append(button(MOVE_TO, _t("Move to Folder")))
               .append(showFolderSelect(mc.getFolderName(), true))
               .append("</div>\n");
        }

        buf.append("<table id=message_full>\n");
        if (hasHeader) {
            String subj = mail.subject;
            if (!subj.isEmpty()) {subj = quoteHTML(subj);}
            else {subj = "<i>" + _t("no subject") + "</i>";}
            buf.append("<tr><td colspan=2>\n<table id=mailhead>\n")
               .append("<tr><td colspan=2><hr></td></tr>\n")
               .append("<tr><td class=right>").append(_t("Date")).append(":</td>")
               .append("<td class=left title=\"").append(mail.dateOnly).append("\">").append(mail.quotedDate).append("</td></tr>\n")
               .append("<tr><td class=right>").append(_t("From")).append(":</td>")
               .append("<td class=left>").append(quoteHTML(mail.sender)).append("</td></tr>\n");
            if (mail.to != null) {
                buf.append("<tr><td class=right>").append(_t("To")).append(":</td><td class=left>").append(buildRecipientLine(mail.to)).append("</td></tr>\n");
            }
            if (mail.cc != null) {
                buf.append("<tr><td class=right>").append(_t("Cc")).append(":</td><td class=left>").append(buildRecipientLine(mail.cc)).append("</td></tr>\n");
            }
            buf.append("<tr><td class=right>").append(_t("Subject")).append(":</td>")
               .append("<td class=left>").append(subj).append("<span id=toggleViewMode class=script style=float:right hidden>")
               .append("<a id=switchViewMode></a><a id=newTabHtmlView hidden>").append(_t("View message in new tab")).append("</a></span> ")
               .append("<span id=toggleHeaders class=script style=float:right>")
               .append("<a href=\"#\" class=\"script fakebutton\" id=expand>Show Headers</a> ")
               .append("<a href=\"#\" class=\"script fakebutton\" id=collapse style=display:none>Hide Headers</a> ")
               .append("</span></td></tr>\n<tr><td colspan=2 class=spacer><hr></td></tr>\n</table>\n</td></tr>\n");
            if (mail.hasPart()) {
                mail.setNew(false);
                StringWriter writer = new StringWriter(8*1024);
                PrintWriter printWriter = new PrintWriter(writer);
                showPart(printWriter, mail.getPart(), 0, SHOW_HTML, allowHTML);
                printWriter.close();
                buf.append(writer.toString());
            }
            else {
                buf.append("<tr class=mailbody><td> class=center colspan=2>")
                   .append("<p class=error>").append(_t("Could not fetch mail body.")).append("</p>")
                   .append("</td></tr>\n");
            }
        } else {
            buf.append("<tr class=mailbody><td> class=center colspan=2>")
               .append("<p class=error>").append(_t("Message not found.")).append("</p>")
               .append("</td></tr>\n");
        }
        buf.append("</table>\n</div>\n");

        out.print(buf.toString());
        buf.setLength(0);
    }

    /**
     * <p>Build a comma-separated recipient line from the addresses.
     *
     * @param to the addresses, null yields an empty line
     * @return the HTML-quoted CSV line, never null
     * @since 0.9.33
     */
    private static String buildRecipientLine(String[] to) {
        // TODO this is addresses only, we don't save the full line in Mail
        if (to != null) {
            StringBuilder buf = new StringBuilder(to.length * 16);
            for (int i = 0; i < to.length; i++) {
                buf.append(to[i]);
                if (i < to.length - 1)
                    buf.append(", ");
            }
            return quoteDisplay(buf.toString());
        } else {
            return "";
        }
    }

    /**
     * <p>The settings page: the whole on-disk configuration in a text area, the folder page
     * size control, and the save that rewrites the file.
     *
     * @param out where the page is written
     * @param folder the folder whose page size is shown, null before login
     * @param saveNotice why this session may not save, shown above the button so the
     *                   operator is not left to lose what they typed, null if it may
     * @since 0.9.13
     */
    private static void showConfig(PrintWriter out, Folder<String> folder, String saveNotice) {
        int sz;
        if (folder != null)
            sz = folder.getPageSize();
        else
            sz = Folder.clampPageSize(Config.getProperty(Folder.PAGESIZE, Folder.DEFAULT_PAGESIZE));
        out.print("<div class=topbuttons id=pagesize><b>");
        out.print(_t("Folder Page Size") + ":</b>&nbsp;<input type=text name=\"" + PAGESIZE +
                    "\" size=4 value=\"" +  sz + "\">&nbsp;" + button(SETPAGESIZE, _t("Set")) + "</div>\n");
        out.print("<h3 id=config>");
        out.print(_t("Advanced Configuration"));
        Properties config = Config.getProperties();
        out.print("</h3>\n<textarea cols=80 rows=\"" + Math.max(8, config.size() + 2) + "\" spellcheck=false name=\"" + CONFIG_TEXT + "\">\n");
        for (Map.Entry<Object, Object> e : config.entrySet()) {
            out.print(quoteHTML(e.getKey().toString()));
            out.print('=');
            out.println(quoteHTML(e.getValue().toString()));
        }
        out.print("\n</textarea>\n");
        out.print("<div id=prefsave>");
        out.print(configSaveNoticeHTML(saveNotice));
        // The settings say where every session's mail goes, so saving them asks again
        // for the secret a page that is not this one cannot read off the form
        out.print("<b>" + _t("Mailbox password") + ":</b>&nbsp;<input type=password name=\"" + CONFIG_PASSWORD +
                  "\" size=20 autocomplete=off>&nbsp;");
        out.print(button(CANCEL, _t("Cancel")));
        out.print(button(SAVE, _t("Save Configuration")));
        if (folder != null)
            out.print(spacer + button(LOGOUT, _t("Logout")));
        out.print("</div>\n");
    }

    /**
     * <p>Tag for translation.
     *
     * @param s the English string to mark for extraction
     * @return the same string, unchanged
     */
    private static String _x(String s) {
        return s;
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the message key
     * @return the localized string
     */
    private static String _t(String s) {
        return Messages.getString(s);
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the message key
     * @param o the value substituted for {0}
     * @return the localized string
     */
    private static String _t(String s, Object o) {
        return Messages.getString(s, o);
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the message key
     * @param o the value substituted for {0}
     * @param o2 the value substituted for {1}
     * @return the localized string
     */
    private static String _t(String s, Object o, Object o2) {
        return Messages.getString(s, o, o2);
    }

    /**
     * <p>Looks up the localized plural form for n items.
     *
     * @param s the singular form
     * @param p the plural form
     * @param n the item count selecting the form
     * @return the localized singular or plural form
     */
    private static String ngettext(String s, String p, int n) {
        return Messages.getString(n, s, p);
    }

    /**
     * <p>Find all themes installed under docs/themes/susimail.
     *
     * @param ctx the app context supplying the base directory
     * @return array of all the theme directory names found, empty if the
     *         theme directory is missing
     */
    private static String[] getThemes(I2PAppContext ctx) {
        String[] themes;
        File dir = new File(ctx.getBaseDir(), "docs/themes/susimail");
        FileFilter fileFilter = new FileFilter() {public boolean accept(File file) {return file.isDirectory();} };
        File[] dirnames = dir.listFiles(fileFilter);
        if (dirnames != null) {
            List<String> th = new ArrayList<>(dirnames.length);
            for (int i = 0; i < dirnames.length; i++) {
                String name = dirnames[i].getName();
                th.add(name);
            }
            themes = th.toArray(new String[th.size()]);
        } else {themes = new String[0];}
        return themes;
    }

}
