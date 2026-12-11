package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.StringWriter;
import java.util.Set;
import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.router.web.HelperBase;
import net.i2p.servlet.util.WriterOutputStream;
import net.i2p.util.Log;

/**
 * <p>Helper for statistics page rendering and form processing.
 * @since 0.9.33
 */
public class StatHelper extends HelperBase {
    /**
     * <p>No peer selected, no filter, and no export format; the setters below fill those in
     * from the form parameters before anything is rendered.
     */
    public StatHelper() {}

    /** <p>Peer whose stats are shown, if filtered. */
    private String _peer;
    /** <p>True to show every stat, not just the summary. */
    private boolean _full;
    /** <p>Only stats containing this are shown. */
    private String _statFilter;
    /** <p>Format asked for when exporting the stats. */
    private String _export;

    /**
     * <p>Caller should strip HTML (XSS).
     * @param peer the base64 hash selecting a single peer to report on, or null to report on all peers
     */
    public void setPeer(String peer) {
        _peer = peer;
    }

    /**
     * <p>Set full flag for stats generation.
     * @param f any non-empty value to generate the full stat set; null or empty leaves the flag off
     */
    public void setFull(String f) {
        _full = f != null && !f.isEmpty();
    }

    /**
     * <p>Optional stat name filter (substring match, case-insensitive).
     * Only stats whose name contains this string will be rendered.
     * @param filter the case-insensitive substring that stat names must contain to be rendered; null or empty clears the filter
     * @since 0.9.70+
     */
    public void setStatFilter(String filter) {
        if (filter != null && !filter.isEmpty())
            _statFilter = filter;
    }

    /**
     * <p>Export format (csv or xml).
     * @param export the requested format, accepted only as "csv" or "xml"; any other value leaves the export unset
     * @since 0.9.70+
     */
    public void setExport(String export) {
        if (export != null && ("csv".equals(export) || "xml".equals(export)))
            _export = export;
    }

    /**
     * <p>Export data as CSV or XML.
     * @return the export data
     */
    public String getExportData() {
        if (_export == null) return "";
        try {
            StatsGenerator gen = new StatsGenerator(_context);
            if (_out != null) {
                gen.generateCSV(_out, _statFilter);
                return "";
            } else {
                java.io.StringWriter sw = new java.io.StringWriter(32 * 1024);
                gen.generateCSV(sw, _statFilter);
                return sw.toString();
            }
        } catch (IOException ioe) {
            return "Error exporting stats: " + ioe.getMessage();
        }
    }

    /**
     * <p>Retrieve peer profile or stats based on usage.
     * @return the HTML for the requested peer's profile: the "No peer
     * specified" notice if none was given, the full profile for a
     * complete destination hash, the first profile whose hash starts
     * with the given prefix, or a "Peer profile unavailable" message
     */
    public String getProfile() {
        if (_peer == null || _peer.length() <= 0) {
            return "<p class=infohelp id=nopeer>No peer specified</p>";
        }
        if (_peer.length() >= 44) {
            return outputProfile();
        }
        Set<Hash> peers = _context.profileOrganizer().selectAllPeers();
        for (Hash peer : peers) {
            if (peer.toBase64().startsWith(_peer)) {
                return dumpProfile(peer);
            }
        }
        return "Peer profile unavailable";
    }

    /**
     * <p>Get stats page as string or write to output stream.
     * @return the rendered stats page, or an empty string when an output
     * stream was supplied and the page was written there instead; an
     * error message if generation failed
     */
    public String getStats() {
        StatsGenerator gen = new StatsGenerator(_context);
        try {
            if (_out != null) {
                gen.generateStatsPage(_out, _full, _statFilter);
                return "";
            } else {
                StringWriter sw = new StringWriter(32 * 1024);
                gen.generateStatsPage(sw, _full, _statFilter);
                return sw.toString();
            }
        } catch (IOException ioe) {
            return "<b>Error displaying the console.</b>";
        }
    }

    /**
     * <p>Look up based on the full b64 - efficient.
     *
     * @return the dumped profile, or an error message for a bad peer hash
     * @since 0.8.5
     */
    private String outputProfile() {
        Hash peer = new Hash();
        try {
            peer.fromBase64(_peer);
            return dumpProfile(peer);
        } catch (DataFormatException dfe) {
            return "Bad peer hash " + _peer;
        }
    }

    /**
     * <p>Dump the profile.
     *
     * @param peer the peer whose profile to dump
     * @return empty string if the profile was written to the output,
     *         otherwise an error message
     * @since 0.8.5
     */
    private String dumpProfile(Hash peer) {
        try {
            WriterOutputStream wos = new WriterOutputStream(_out);
            boolean success = _context.profileOrganizer().exportProfile(peer, wos);
            if (success) {
                wos.flush();
                _out.flush();
                return "";
            } else {
                return "Peer profile unavailable for: " + _peer;
            }
        } catch (IOException e) {
            _log.error("Error dumping peer profile", e);
            return "IO Error " + e;
        }
    }
}
