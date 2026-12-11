package org.klomp.snark;

import java.io.File;
import java.net.URI;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.crypto.TrustedUpdate;
import net.i2p.data.DataHelper;
import net.i2p.update.*;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import org.klomp.snark.comments.CommentSet;

/**
 * <p>The downloader for router signed updates.
 *
 * @since 0.9.4
 */
class UpdateRunner implements UpdateTask, CompleteListener {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the plugin update. */
    private final Log _log;
    /** <p>The update manager that started us. */
    private final UpdateManager _umgr;
    /** <p>The snark manager being updated. */
    private final SnarkManager _smgr;
    /** <p>The type of update being run. */
    private final UpdateType _type;
    /** <p>The URLs to download from. */
    private final List<URI> _urls;
    /** <p>True while the runner is running. */
    private volatile boolean _isRunning;
    /** <p>True once the metainfo has been fetched. */
    private volatile boolean _hasMetaInfo;
    /** <p>True once the download is complete. */
    private volatile boolean _isComplete;
    /** <p>The new version string being fetched. */
    private final String _newVersion;
    /** <p>The URL being fetched now. */
    private URI _currentURI;
    /** <p>The download doing the work. */
    private Snark _snark;

    /** <p>Largest update download accepted, in bytes. */
    private static final long MAX_LENGTH = 128 * (long) 1024 * 1024;
    /** <p>Time allowed to fetch the metainfo. */
    private static final long METAINFO_TIMEOUT = 60 * (long) 60 * 1000;
    /** <p>Time allowed for the download to complete. */
    private static final long COMPLETE_TIMEOUT = 12 * 60 * (long) 60 * 1000;
    /** <p>Interval between progress checks. */
    private static final long CHECK_INTERVAL = 3 * (long) 60 * 1000;

    /**
     * <p>Update runner.
     *
     * @param ctx the application context, whose log manager supplies the log
     * @param umgr the update manager, told when the download completes or fails
     * @param smgr the SnarkManager, which installs and starts the downloaded torrents
     * @param type the update category to fetch, e.g. NEWS or PLUGIN
     * @param uris the mirrors to try in turn when none are configured
     * @param newVersion the version string the downloaded file must report
     */
    public UpdateRunner(
            I2PAppContext ctx,
            UpdateManager umgr,
            SnarkManager smgr,
            UpdateType type,
            List<URI> uris,
            String newVersion) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _umgr = umgr;
        _smgr = smgr;
        _type = type;
        _urls = uris;
        _newVersion = newVersion;
    }


    /**
     * <p>Whether the runner is running.
     *
     * @return true while the update task is in progress, false once it has
     *         finished or been shut down
     */
    @Override
    public boolean isRunning() {
        return _isRunning;
    }

    /**
     * <p>Shut down the runner.
     */
    @Override
    public void shutdown() {
        _isRunning = false;
        if (_snark != null) { /* ignored */ }
    }

    /**
     * <p>The type.
     *
     * @return the {@link UpdateType} this runner was created for, telling the
     *         manager which kind of update the torrent delivers
     */
    @Override
    public UpdateType getType() {
        return _type;
    }

    /**
     * <p>The method.
     *
     * @return {@link UpdateMethod#TORRENT}, the only method this runner uses
     */
    @Override
    public UpdateMethod getMethod() {
        return UpdateMethod.TORRENT;
    }

    /**
     * <p>The URI.
     *
     * @return the u r i
     */
    @Override
    public URI getURI() {
        return _currentURI;
    }

    /**
     * <p>The ID.
     *
     * @return the i d
     */
    @Override
    public String getID() {
        return "";
    }


    /**
     * <p>Start the runner.
     */
    @Override
    public void start() {
        _isRunning = true;
        update();
    }

    /**
     * <p>Loop through the entire list of update URLs. For each one, first get the version from the
     * first 56 bytes and see if it is newer than what we are running now. If it is, get the whole
     * thing.
     */
    private void update() {
        for (URI uri : _urls) {
            _currentURI = uri;
            String updateURL = uri.toString();
            try {
                MagnetURI magnet = new MagnetURI(_smgr.util(), updateURL);
                byte[] ih = magnet.getInfoHash();
                // do we already have it?
                _snark = _smgr.getTorrentByInfoHash(ih);
                if (_snark != null) {
                    if (_snark.getMetaInfo() != null) {
                        _hasMetaInfo = true;
                        Storage storage = _snark.getStorage();
                        if (storage != null && storage.complete()) processComplete(_snark);
                    }
                    if (!_isComplete) {
                        if (_snark.isStopped() && !_snark.isStarting()) _snark.startTorrent();
                        // we aren't a listener so we must poll
                        new Watcher();
                    }
                    break;
                }
                String name = magnet.getName();
                String trackerURL = magnet.getTrackerURL();
                if (trackerURL == null
                        && !_smgr.util().shouldUseDHT()
                        && !_smgr.util().shouldUseOpenTrackers()) {
                    // but won't we use OT as a failsafe even if disabled?
                    _umgr.notifyAttemptFailed(this, "No tracker, no DHT, no OT", null);
                    continue;
                }
                _snark = _smgr.addMagnet(name, ih, trackerURL, true, true, null, this);
                if (_snark != null) {
                    updateStatus(
                            "<b>"
                                    + _smgr.util()
                                            .getString("Updating from {0}", linkify(updateURL))
                                    + "</b>");
                    new Timeout();
                    break;
                }
            } catch (IllegalArgumentException iae) {
                _log.error("Invalid update URL", iae);
            }
        }
        if (_snark == null) fatal("No valid URLs");
    }

    /**
     * <p>Timeout timer for metainfo and complete deadlines.
     * Runs twice, once at the metainfo timeout and once at the complete timeout.
     */
    private class Timeout extends SimpleTimer2.TimedEvent {
        /** <p>When the timer was created. */
        private final long _start = _context.clock().now();

        /** <p>Builds the update timeout event. */
        public Timeout() {
            super(_context.simpleTimer2(), METAINFO_TIMEOUT);
        }

        public void timeReached() {
            if (_isComplete || !_isRunning) return;
            if (!_hasMetaInfo) {
                fatal("Metainfo timeout");
                return;
            }
            if (_context.clock().now() - _start >= COMPLETE_TIMEOUT) {
                fatal("Complete timeout");
                return;
            }
            reschedule(COMPLETE_TIMEOUT - METAINFO_TIMEOUT);
        }
    }

    /**
     * <p>Periodic watcher for torrent completion.
     * Rarely used - only if the user added the torrent, so we aren't a complete listener.
     */
    private class Watcher extends SimpleTimer2.TimedEvent {
        /** <p>When the timer was created. */
        private final long _start = _context.clock().now();

        /** <p>Builds the update progress watcher. */
        public Watcher() {
            super(_context.simpleTimer2(), CHECK_INTERVAL);
        }

        public void timeReached() {
            if (_hasMetaInfo && _snark.getRemainingLength() == 0 && !_isComplete)
                processComplete(_snark);
            if (_isComplete || !_isRunning) return;
            if (_context.clock().now() - _start >= METAINFO_TIMEOUT && !_hasMetaInfo) {
                fatal("Metainfo timeout");
                return;
            }
            if (_context.clock().now() - _start >= COMPLETE_TIMEOUT) {
                fatal("Complete timeout");
                return;
            }
            notifyProgress();
            reschedule(CHECK_INTERVAL);
        }
    }

    /**
     * <p>Marks the update as failed.
     *
     * @param error the error message to show
     */
    private void fatal(String error) {
        if (_snark != null) {
            if (_hasMetaInfo) {
                // avoid loop stopTorrent() ... updateStatus() ... fatal() ...
                if (!_snark.isStopped()) _smgr.stopTorrent(_snark, true);
                String file = _snark.getName();
                _smgr.removeTorrent(file);
                // delete torrent file
                File f = new File(_smgr.getDataDir(), file);
                f.delete();
                // delete data
                file = _snark.getBaseName();
                f = new File(_smgr.getDataDir(), file);
                f.delete();
            } else {
                _smgr.deleteMagnet(_snark);
            }
        }
        _umgr.notifyTaskFailed(this, error, null);
        _log.error(error);
        _isRunning = false;
        // stop the tunnel if we were the only one running
        if (_smgr.util().connected() && !_smgr.util().isConnecting()) {
            for (Snark s : _smgr.getTorrents()) {
                if (!s.isStopped()) return;
            }
            _smgr.util().disconnect();
        }
    }

    /**
     * <p>Handles a completed update download.
     *
     * @param snark the finished download
     */
    private void processComplete(Snark snark) {
        String dataFile = snark.getBaseName();
        File f = new File(_smgr.getDataDir(), dataFile);
        String sudVersion = TrustedUpdate.getVersionString(f);
        if (_newVersion.equals(sudVersion)) _umgr.notifyComplete(this, _newVersion, f);
        else fatal("version mismatch");
        _isComplete = true;
    }

    /** <p>Reports the download progress to the manager. */
    private void notifyProgress() {
        if (_hasMetaInfo) {
            long total = _snark.getTotalLength();
            long remaining = _snark.getRemainingLength();
            String status = "<b>" + _smgr.util().getString("Updating") + "</b>";
            _umgr.notifyProgress(this, status, total - remaining, total);
        }
    }


    /**
     * <p>Handle torrent completion.
     */
    @Override
    public void torrentComplete(Snark snark) {
        processComplete(snark);
        _smgr.torrentComplete(snark);
    }

    /** <p>This is called by stopTorrent() among others. */
    @Override
    public void updateStatus(Snark snark) {
        if (snark.isStopped() && !_isComplete) fatal("stopped by user");
        _smgr.updateStatus(snark);
    }

    /**
     * <p>Handle received metainfo.
     */
    @Override
    public String gotMetaInfo(Snark snark) {
        MetaInfo info = snark.getMetaInfo();
        if (info.getFiles() != null) {
            fatal("more than 1 file");
            return null;
        }
        if (info.isPrivate()) {
            fatal("private torrent");
            return null;
        }
        if (info.getTotalLength() > MAX_LENGTH) {
            fatal("too big");
            return null;
        }
        _hasMetaInfo = true;
        notifyProgress();
        snark.setAutoStoppable(true);
        return _smgr.gotMetaInfo(snark);
    }

    /**
     * <p>Handle a fatal error.
     */
    @Override
    public void fatal(Snark snark, String error) {
        fatal(error);
        _smgr.fatal(snark, error);
    }

    /**
     * <p>Add a message to the console.
     */
    @Override
    public void addMessage(Snark snark, String message) {
        _smgr.addMessage(snark, message);
    }

    /**
     * <p>Handle a received piece.
     */
    @Override
    public void gotPiece(Snark snark) {
        notifyProgress();
        _smgr.gotPiece(snark);
    }

    /**
     * <p>The saved torrent time.
     *
     * @return the last saved torrent time, ms since epoch
     */
    @Override
    public long getSavedTorrentTime(Snark snark) {
        return _smgr.getSavedTorrentTime(snark);
    }

    /**
     * <p>The saved torrent bit field.
     *
     * @return the saved completion state, or null if none
     */
    @Override
    public BitField getSavedTorrentBitField(Snark snark) {
        return _smgr.getSavedTorrentBitField(snark);
    }

    /**
     * <p>The saved uploaded bytes.
     *
     * @return the saved uploaded
     */
    @Override
    public long getSavedUploaded(Snark snark) {
        return _smgr.getSavedUploaded(snark);
    }

    /**
     * <p>Add a message from the torrent to the console.
     *
     * @param snark the Snark instance whose saved comments are returned
     */
    @Override
    public CommentSet getSavedComments(Snark snark) {
        return _smgr.getSavedComments(snark);
    }

    /**
     * <p>Save comments for the torrent.
     *
     * @param snark the Snark instance whose torrent lock is held
     * @param comments the comment set to write out while the lock is held
     */
    @Override
    public void locked_saveComments(Snark snark, CommentSet comments) {
        _smgr.locked_saveComments(snark, comments);
    }

    /** <p>Whether to auto-start. */
    @Override
    public boolean shouldAutoStart() {
        return _smgr.shouldAutoStart();
    }

    /** <p>The bandwidth listener. */
    @Override
    public BandwidthListener getBandwidthListener() {
        return _smgr.getBandwidthListener();
    }


    /**
     * <p>Convert a URL to an HTML link.
     *
     * @param url the address to link to, escaped for the href and shown in full if 28 characters or shorter
     * @return the HTML link
     */
    private static String linkify(String url) {
        String durl =
                url.length() <= 28
                        ? DataHelper.escapeHTML(url)
                        : DataHelper.escapeHTML(url.substring(0, 25)) + "&hellip;";
        // TODO urlEncode instead
        return "<a target=_blank href=\"" + DataHelper.escapeHTML(url) + "\"/>" + durl + "</a>";
    }

    /**
     * <p>Updates the status message shown in the console.
     *
     * @param s the status text
     */
    private void updateStatus(String s) {
        _umgr.notifyProgress(this, s);
    }

    /**
     * <p>String form of the runner.
     */
    @Override
    public String toString() {
        return getClass().getName()
                + ' '
                + getType()
                + ' '
                + getID()
                + ' '
                + getMethod()
                + ' '
                + getURI();
    }
}
