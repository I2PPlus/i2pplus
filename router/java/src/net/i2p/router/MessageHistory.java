package net.i2p.router;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;

/**
 * <p>
 * Logs router message traffic for debugging and network analysis. Records inbound and outbound messages with timestamps when enabled, providing detailed traffic history for troubleshooting.
 * <p>This is always instantiated in context and WriteJob runs every minute,
 * (except on Android, we don't set up the WriteJob)
 * but unless {@code router.keepHistory}=true it does nothing.
 * It generates a LARGE log file.</p>
 */
public class MessageHistory {
    /** <p>Logger for the message history. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The entries not yet written to the file. */
    private final Queue<String> _unwrittenEntries; // list of raw entries (strings) yet to be written
    /** <p>The file the entries are written to. */
    private String _historyFile; // where to write
    /** <p>The router hash, written into each entry. */
    private String _localIdent; // placed in each entry to uniquely identify the local router
    /** <p>True while logging is enabled. */
    private volatile boolean _doLog; // true == we want to log
    /** <p>True to pause the writes briefly. */
    private volatile boolean _doPause; // true == briefly stop writing data to the log (used while submitting it)
    /** <p>Job reopening the history file. */
    private final ReinitializeJob _reinitializeJob;
    /** <p>Job writing the queued entries. */
    private final WriteJob _writeJob;
    /** <p>True until the first write completes. */
    private volatile boolean _firstPass;

    /** <p>The platform line separator bytes. */
    private static final byte[] NL = DataHelper.getUTF8(System.getProperty("line.separator"));
    /** <p>Entries forcing a write to the file. */
    private static final int FLUSH_SIZE = 1000; // write out at least once every 1000 entries

    /** <p>Config property determining whether we want to debug with the message history - default false. */
    public static final String PROP_KEEP_MESSAGE_HISTORY = "router.keepHistory";
    /** <p>Config property determining where we want to log the message history, if we're keeping one. */
    public static final String PROP_MESSAGE_HISTORY_FILENAME = "router.historyFilename";
    /** <p>Default file name for the message history log. */
    public static final String DEFAULT_MESSAGE_HISTORY_FILENAME = "messageHistory.txt";

    /**
     * <p>Message history for the given context.
     *
     * @param context the router context
     */
    public MessageHistory(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(getClass());
        _unwrittenEntries = new LinkedBlockingQueue<>();
        _reinitializeJob = new ReinitializeJob();
        _writeJob = new WriteJob();
        _firstPass = true;
        initialize(true);
    }

    /**
     * <p>Shutdown the message history.
     *
     * @since 0.8.12
     */
    public synchronized void shutdown() {
        if (_doLog)
            addEntry(getPrefix() + "** Router shutdown");
        _doPause = false;
        flushEntries();
        _doLog = false;
    }

    /**
     * <p>Whether the history logging is turned on.
     *
     * @return true if the entries are being logged
     */
    public boolean getDoLog() { return _doLog; }

    /**
     * <p>History file name.
     *
     * @return the path of the history log file
     */
    String getFilename() { return _historyFile; }

    /** <p>Reads the logging settings from the config. */
    private void updateSettings() {
        _doLog = _context.getBooleanProperty(PROP_KEEP_MESSAGE_HISTORY);
        _historyFile = _context.getProperty(PROP_MESSAGE_HISTORY_FILENAME, DEFAULT_MESSAGE_HISTORY_FILENAME);
    }

    /**
     * <p>Initialize the message history according to the router's configuration.
     * Call this whenever the router identity changes.
     *
     * @param forceReinitialize whether to force reinit
     */
    public synchronized void initialize(boolean forceReinitialize) {
        if (SystemVersion.isAndroid())
            return;
        if (!forceReinitialize) return;
        Router router = _context.router();
        if (router == null) {
            // unit testing, presumably
            return;
        }

        if (router.getRouterInfo() == null) {
            _reinitializeJob.getTiming().setStartAfter(_context.clock().now() + 15*1000L);
            _context.jobQueue().addJob(_reinitializeJob);
        } else {
            _localIdent = getName(_context.routerHash());
            updateSettings();
            // clear the history file on startup
            if (_firstPass) {
                File f = new File(_historyFile);
                if (!f.isAbsolute())
                    f = new File(_context.getLogDir(), _historyFile);
                // A file that is not there is not a failed delete: a fresh log dir has no
                // history file at all, and delete() answers false for it. Measured on a
                // live router, this row was written at every startup and no history file
                // existed in the log directory or the data directory's logs/ - the router
                // was warning about a delete it had never been refused.
                if (f.exists() && !f.delete()) {
                    if (_log.shouldWarn())
                        _log.warn("Clearing the message history at startup -> Delete refused," +
                                  " the file is kept" +
                                  "\n* File: " + f.getName() +
                                  " * New entries are appended to what is left");
                }
                _writeJob.getTiming().setStartAfter(_context.clock().now() + WRITE_DELAY);
                _context.jobQueue().addJob(_writeJob);
                _firstPass = false;
            }
            if (_doLog)
                addEntry(getPrefix() + "** Router initialized (started up or changed identities)");
        }
    }

    /** <p>Job reopening the history file. */
    private final class ReinitializeJob extends JobImpl {
        /** <p>Builds the reinitialize job. */
        private ReinitializeJob() {
            super(MessageHistory.this._context);
        }
        /**
         * <p>Reinitialize the message history when the router identity changes.
         */
        public void runJob() {
            initialize(true);
        }
        /**
         * <p>The name of this job.
         *
         * @return the job name shown in job queue listings and logs
         */
        public String getName() { return "Reinitialize Message History"; }
    }

    /**
     * <p>The local router has joined the given tunnel operating in the given state.
     *
     * @param state {"free inbound", "allocated inbound", "inactive inbound", "outbound", "participant", "pending"}
     * @param tunnel the tunnel that was joined; a null value logs nothing
     */
    public void tunnelJoined(String state, TunnelInfo tunnel) {
        if (!_doLog) return;
        if (tunnel == null) return;
        addEntry(getPrefix() + "joining as [" + state + "] to tunnel: " + tunnel.toString());
    }

    /**
     * <p>The local router has joined the given tunnel operating in the given state.
     *
     * @param state {"free inbound", "allocated inbound", "inactive inbound", "outbound", "participant", "pending"}
     * @param tunnel the tunnel that was joined; a null value logs nothing
     */
    public void tunnelJoined(String state, HopConfig tunnel) {
        if (!_doLog) return;
        if (tunnel == null) return;
        addEntry(getPrefix() + "joining as [" + state + "] to tunnel: " + tunnel.toString());
    }

    /**
     * <p>Note that a message was dispatched to a tunnel.
     *
     * @param info description of what was dispatched, logged verbatim
     */
    public void tunnelDispatched(String info) {
        if (!_doLog) return;
        if (info == null) return;
        addEntry(getPrefix() + "tunnel dispatched: " + info);
    }

    /**
     * <p>Note that a message was dispatched to a tunnel.
     *
     * @param messageId the message ID
     * @param tunnelId the tunnel ID
     * @param type the message type being sent
     */
    public void tunnelDispatched(long messageId, long tunnelId, String type) {
        if (!_doLog) return;
        addEntry(getPrefix() + "message " + messageId + " on tunnel " + tunnelId + " as " + type);
    }

    /**
     * <p>Note that a message was dispatched to a tunnel.
     *
     * @param messageId the message ID
     * @param tunnelId the tunnel ID
     * @param toTunnel the ID of the tunnel the message is being forwarded to
     * @param toPeer the gateway peer, which may be null for a null-hop tunnel
     * @param type the message type being sent
     */
    public void tunnelDispatched(long messageId, long tunnelId, long toTunnel, Hash toPeer, String type) {
        if (!_doLog) return;
        if (toPeer != null)
            addEntry(getPrefix() + "message " + messageId + " on tunnel " + tunnelId + " / " + toTunnel + " to " + toPeer.toBase64() + " as " + type);
        else
            addEntry(getPrefix() + "message " + messageId + " on tunnel " + tunnelId + " / " + toTunnel + " as " + type);
    }

    /**
     * <p>Note that a message was dispatched to a tunnel.
     *
     * @param messageId the message ID
     * @param innerMessageId the inner message ID
     * @param tunnelId the tunnel ID
     * @param type the message type being sent
     */
    public void tunnelDispatched(long messageId, long innerMessageId, long tunnelId, String type) {
        if (!_doLog) return;
        addEntry(getPrefix() + "message " + messageId + "/" + innerMessageId + " on " + tunnelId + " as " + type);
    }

    /**
     * <p>The local router has detected a failure in the given tunnel.
     *
     * @param tunnel the tunnel that failed; a null value logs nothing
     */
    public void tunnelFailed(TunnelId tunnel) {
        if (!_doLog) return;
        if (tunnel == null) return;
        addEntry(getPrefix() + "failing tunnel [" + tunnel.getTunnelId() + "]");
    }

    /**
     * <p>
     * Note that we have reason to believe that the given tunnel is valid, since we could do something
     * through it in the given amount of time.
     *
     * @param tunnel tunnel in question
     * @param timeToTest milliseconds to verify the tunnel
     */
    public void tunnelValid(TunnelInfo tunnel, long timeToTest) {
        if (!_doLog) return;
        if (tunnel == null) return;
        addEntry(getPrefix() + "tunnel " + tunnel + " tested ok after " + timeToTest + "ms");
    }

    /**
     * <p>The peer did not accept the tunnel join for the given reason.
     *
     * @param peer the router that rejected the join
     * @param tunnel the tunnel whose join was refused
     * @param replyThrough the reply-through router
     * @param reason the reason reported by the rejecting router
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void tunnelRejected(Hash peer, TunnelId tunnel, Hash replyThrough, String reason) {
        if (!_doLog) return;
        if ( (tunnel == null) || (peer == null) ) return;
        StringBuilder buf = new StringBuilder(128);
        buf.append(getPrefix());
        buf.append("tunnel [").append(tunnel.getTunnelId()).append("] was rejected by [");
        buf.append(getName(peer)).append("] for [").append(reason).append("]");
        if (replyThrough != null)
            buf.append(" with their reply intended to come through [").append(getName(replyThrough)).append("]");
        addEntry(buf.toString());
    }

    /**
     * <p>Note that a router rejected our request to participate in a tunnel.
     *
     * @param peer the router that refused to take part
     * @param msg the rejection message reported by the peer
     */
    public void tunnelParticipantRejected(Hash peer, String msg) {
        if (!_doLog) return;
        if (peer == null) return;
        addEntry(getPrefix() + "tunnel participation rejected by [" + getName(peer) + "]: " + msg);
    }

    /**
     * <p>The peer did not accept the tunnel join for the given reason (this may be because
     * of a timeout or an explicit refusal).
     *
     * @param peer the peer we tried to build the tunnel with
     * @param tunnel the tunnel the peer refused to join
     */
    public void tunnelRequestTimedOut(Hash peer, TunnelId tunnel) {
        if (!_doLog) return;
        if ( (tunnel == null) || (peer == null) ) return;
        addEntry(getPrefix() + "tunnel [" + tunnel.getTunnelId() + "] timed out on [" + getName(peer) + "]");
    }

    /**
     * <p>We don't know about the given tunnel, so we are dropping a message sent to us by the
     * given router.
     *
     * @param id tunnel ID we received a message for
     * @param msgId the ID of the dropped message
     * @param expiration the absolute time the dropped message was due to expire
     * @param from peer that sent us this message (if known)
     */
    public void droppedTunnelMessage(TunnelId id, long msgId, Date expiration, Hash from) {
        if (!_doLog) return;
        addEntry(getPrefix() + "dropped message " + msgId + " for unknown tunnel [" + id.getTunnelId() + "] from [" + getName(from) + "] expires " + getTime(expiration.getTime()));
    }

    /**
     * <p>We received another message we weren't waiting for and don't know how to handle.
     *
     * @param message the unexpected message that arrived
     * @param from the peer that sent it, or null if the sender is unknown
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void droppedOtherMessage(I2NPMessage message, Hash from) {
        if (!_doLog) return;
        if (message == null) return;
        StringBuilder buf = new StringBuilder(512);
        buf.append(getPrefix());
        buf.append("dropped [").append(message.getClass().getName()).append("] ").append(message.getUniqueId());
        buf.append(" [").append(message.toString()).append("] from [");
        if (from != null)
            buf.append(from.toBase64());
        else
            buf.append("UNKNOWN");
        buf.append("] expiring in ").append(message.getMessageExpiration()-_context.clock().now()).append("ms");
        addEntry(buf.toString());
    }

    /**
     * <p>Note that an inbound message was dropped.
     *
     * @param messageId message ID dropped
     * @param from peer that sent the message (if known)
     * @param info the reason the message was dropped
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void droppedInboundMessage(long messageId, Hash from, String info) {
        if (!_doLog) return;
        StringBuilder buf = new StringBuilder(512);
        buf.append(getPrefix());
        buf.append("dropped inbound message ").append(messageId);
        buf.append(" from ");
        if (from != null)
            buf.append(from.toBase64());
        else
            buf.append("UNKNOWN");
        buf.append(": ").append(info);
        addEntry(buf.toString());
    }

    /**
     * <p>The message wanted a reply but no reply came in the time expected.
     *
     * @param sentMessage message sent that didn't receive a reply
     */
    public void replyTimedOut(OutNetMessage sentMessage) {
        if (!_doLog) return;
        if (sentMessage == null) return;
        addEntry(getPrefix() + "timed out waiting for a reply to [" + sentMessage.getMessageType() + "] [" + sentMessage.getMessageId() + "] expiring on [" + getTime(sentMessage.getReplySelector().getExpiration()) + "] " + sentMessage.getReplySelector().toString());
    }

    /**
     * <p>There was an error processing the given message that was received.
     *
     * @param messageId the ID of the message whose processing failed
     * @param messageType type of message received
     * @param error error message related to the processing of the message
     */
    public void messageProcessingError(long messageId, String messageType, String error) {
        if (!_doLog) return;
        addEntry(getPrefix() + "Error processing [" + messageType + "] [" + messageId + "] failed with [" + error + "]");
    }

    /**
     * <p>We banlisted the peer.
     *
     * @param peer the peer added to the banlist
     * @param reason the ban reason recorded alongside the peer
     */
    public void banlist(Hash peer, String reason) {
        if (!_doLog) return;
        if (peer == null) return;
        addEntry("Banlist " + peer.toBase64() + ": " + reason);
    }

    /**
     * <p>We unbanlisted the peer.
     *
     * @param peer the peer removed from the banlist
     */
    public void unbanlist(Hash peer) {
        if (!_doLog) return;
        if (peer == null) return;
        addEntry("Unbanlist " + peer.toBase64());
    }

    /**
     * <p>We just sent a message to the peer.
     *
     * @param messageType class name for the message object (e.g. DatabaseFindNearestMessage, TunnelMessage, etc)
     * @param messageId the unique message id of the message being sent (not including any tunnel or garlic wrapped
     * message ids)
     *
     * @param expiration the expiration for the message sent
     * @param peer router that the message was sent to
     * @param sentOk whether the message was sent successfully
     * @param info extra detail appended to the log line
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void sendMessage(String messageType, long messageId, long expiration, Hash peer, boolean sentOk, String info) {
        if (!_doLog) return;
        StringBuilder buf = new StringBuilder(256);
        buf.append(getPrefix());
        buf.append("send [").append(messageType).append("] message [").append(messageId).append("] ");
        buf.append("to [").append(getName(peer)).append("] ");
        buf.append("expiring on [").append(getTime(expiration)).append("] ");
        if (sentOk)
            buf.append("successfully");
        else
            buf.append("failed");
        if (info != null)
            buf.append(info);
        addEntry(buf.toString());
    }

    /**
     * <p>Note that we just received a message from the peer.
     *
     * @param messageType class name for the message object (e.g. DatabaseFindNearestMessage, TunnelMessage, etc)
     * @param messageId the unique message id of the message received (not including any tunnel or garlic wrapped
     *                  message ids)
     *
     * @param expiration the expiration for the message received
     * @param from router that the message was sent from (or null if we don't know)
     * @param isValid whether the message is valid (non duplicates, etc)
     *
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void receiveMessage(String messageType, long messageId, long expiration, Hash from, boolean isValid) {
        if (!_doLog) return;
        StringBuilder buf = new StringBuilder(256);
        buf.append(getPrefix());
        buf.append("receive [").append(messageType).append("] with id [").append(messageId).append("] ");
        if (from != null)
            buf.append("from [").append(getName(from)).append("] ");
        buf.append("expiring on [").append(getTime(expiration)).append("] valid? ").append(isValid);
        addEntry(buf.toString());
    }
    /**
     * <p>Note that we just received a message with no known origin.
     *
     * @param messageType class name for the message object (e.g. DatabaseFindNearestMessage, TunnelMessage, etc)
     * @param messageId the unique message id of the message received
     * @param expiration the expiration for the message received
     * @param isValid whether the message is valid (non duplicates, etc)
     */
    public void receiveMessage(String messageType, long messageId, long expiration, boolean isValid) {
        receiveMessage(messageType, messageId, expiration, null, isValid);
    }

    /**
     * <p>Note that we're wrapping the given message within another message (via tunnel/garlic).
     *
     * @param bodyMessageType class name for the message contained (e.g. DatabaseFindNearestMessage, DataMessage, etc)
     * @param bodyMessageId the unique message id of the message
     * @param containerMessageType class name for the message containing the body message (e.g. TunnelMessage, GarlicMessage, etc)
     * @param containerMessageId the unique message id of the message
     */
    public void wrap(String bodyMessageType, long bodyMessageId, String containerMessageType, long containerMessageId) {
        if (!_doLog) return;
        addEntry(getPrefix() + "Wrap message [" + bodyMessageType + "] id [" + bodyMessageId + "] " + "in [" + containerMessageType + "] id [" + containerMessageId + "]");
    }

    /**
     * <p>Receive a payload message to distribute to a client.
     *
     * @param messageId the ID of the payload message received
     */
    public void receivePayloadMessage(long messageId) {
        if (!_doLog) return;
        addEntry(getPrefix() + "Received payload message [" + messageId + "]");
    }

    /**
     * <p>Note that the sending of a payload message completed (successfully or as a failure).
     *
     * @param messageId message that the payload message was sent in
     * @param successfullySent whether the message was delivered to the peer successfully
     * @param timeToSend how long it took to send the message
     */
    public void sendPayloadMessage(long messageId, boolean successfullySent, long timeToSend) {
        if (!_doLog) return;
        addEntry(getPrefix() + "Sent payload message in [" + messageId + "] in [" + timeToSend + "] successfully? " + successfullySent);
    }

    /**
     * <p>Note that we received a fragment of a tunneled message.
     *
     * @param messageId message ID the fragment belongs to
     * @param fragmentId the index of this fragment within the message, not a message ID
     * @param status status object for the fragment
     */
    public void receiveTunnelFragment(long messageId, int fragmentId, Object status) {
        if (!_doLog) return;
        if (messageId == -1) throw new IllegalArgumentException("why are you -1?");
        addEntry(getPrefix() + "Received fragment " + fragmentId + " in " + messageId + " Status: " + status.toString());
    }
    /**
     * <p>Note that all fragments of a tunneled message were received.
     *
     * @param messageId message ID that completed
     */
    public void receiveTunnelFragmentComplete(long messageId) {
        if (!_doLog) return;
        if (messageId == -1) throw new IllegalArgumentException("why are you -1?");
        addEntry(getPrefix() + "Received fragmented message completely: " + messageId);
    }
    /**
     * <p>Note that a fragmented message was dropped.
     *
     * @param messageId message ID dropped
     * @param status the reason it was dropped
     */
    public void droppedFragmentedMessage(long messageId, String status) {
        if (!_doLog) return;
        if (messageId == -1) throw new IllegalArgumentException("why are you -1?");
        addEntry(getPrefix() + "Fragmented message dropped: " + messageId + " " + status);
    }
    /**
     * <p>Note that a message was split into fragments.
     *
     * @param messageId message ID fragmented
     * @param numFragments number of fragments
     * @param totalLength total length of the message
     * @param messageIds the fragment message IDs
     * @param msg extra text appended to the entry, or null to omit it
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void fragmentMessage(long messageId, int numFragments, int totalLength, List<Long> messageIds, String msg) {
        if (!_doLog) return;
        StringBuilder buf = new StringBuilder(48);
        buf.append(getPrefix());
        buf.append("Break message ").append(messageId).append(" into fragments: ").append(numFragments);
        buf.append(" total size ").append(totalLength);
        buf.append(" contained in ").append(messageIds);
        if (msg != null)
            buf.append(": ").append(msg);
        addEntry(buf.toString());
    }
    /**
     * <p>Note that a message was split into fragments.
     *
     * @param messageId message ID fragmented
     * @param numFragments number of fragments
     * @param totalLength total length of the message
     * @param messageIds the fragment message IDs
     * @param tunnel tunnel the fragments were sent on
     * @param msg extra text appended to the entry, or null to omit it
     */
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public void fragmentMessage(long messageId, int numFragments, int totalLength, List<Long> messageIds, Object tunnel, String msg) {
        if (!_doLog) return;
        StringBuilder buf = new StringBuilder(48);
        buf.append(getPrefix());
        buf.append("Break message ").append(messageId).append(" into fragments: ").append(numFragments);
        buf.append(" total size ").append(totalLength);
        buf.append(" contained in ").append(messageIds);
        if (tunnel != null)
            buf.append(" on ").append(tunnel.toString());
        if (msg != null)
            buf.append(": ").append(msg);
        addEntry(buf.toString());
    }
    /**
     * <p>Note that a data message for an unknown tunnel was dropped.
     *
     * @param msgId message ID dropped
     * @param tunnelId tunnel ID the message was for
     */
    public void droppedTunnelDataMessageUnknown(long msgId, long tunnelId) {
        if (!_doLog) return;
        if (msgId == -1) throw new IllegalArgumentException("why are you -1?");
        addEntry(getPrefix() + "Dropping data message " + msgId + " for UNKNOWN tunnel " + tunnelId);
    }
    /**
     * <p>Note that a gateway message for an unknown tunnel was dropped.
     *
     * @param msgId message ID dropped
     * @param tunnelId tunnel ID the message was for
     */
    public void droppedTunnelGatewayMessageUnknown(long msgId, long tunnelId) {
        if (!_doLog) return;
        if (msgId == -1) throw new IllegalArgumentException("why are you -1?");
        addEntry(getPrefix() + "Dropping gateway message " + msgId + " for UNKNOWN tunnel " + tunnelId);
    }

    /**
     * <p>Prettify the hash by doing a base64 and returning the first 6 characters.
     *
     * @param router the router hash to prettify, may be null
     * @return the first 6 characters of the hash in base64 form, or "UNKNOWN" if the
     *         hash is null and "INVALID" if it cannot be encoded
     */
    private static final String getName(Hash router) {
        if (router == null) return "UNKNOWN";
        String str = router.toBase64();
        if ( (str == null) || (str.length() < 6) ) return "INVALID";
        return str.substring(0, 6);
    }

    /**
     * <p>Returns the prefix naming this router.
     *
     * @return the prefix text
     */
    private final String getPrefix() {
        return getTime(_context.clock().now()) + ' ' + _localIdent + ": ";
    }

    /**
     * <p>Formats a time for a history entry.
     *
     * @param when the time to format
     * @return the formatted text
     */
    private final String getTime(long when) {
        return DataHelper.formatTime(when);
    }

    /**
     * <p>Responsible for adding the entry, flushing if necessary.
     * This is the only thing that adds to _unwrittenEntries.
     *
     * @param entry the log entry line to add, ignored if null
     */
    private void addEntry(String entry) {
        if (entry == null) return;
        _unwrittenEntries.offer(entry);
        int sz = _unwrittenEntries.size();
        if (sz > FLUSH_SIZE)
            flushEntries();
    }

    /**
     * <p>Write out any unwritten entries, and clear the pending list.
     */
    private void flushEntries() {
        if (!_doLog)
            _unwrittenEntries.clear();
        else if ((!_unwrittenEntries.isEmpty()) && !_doPause)
            writeEntries();
    }

    /**
     * <p>Actually write the specified entries.
     *
     */
    private synchronized void writeEntries() {
        File f = new File(_historyFile);
        if (!f.isAbsolute())
            f = new File(_context.getLogDir(), _historyFile);
        try (FileOutputStream fos = new SecureFileOutputStream(f, true)) {
            String entry;
            while ((entry = _unwrittenEntries.poll()) != null) {
                fos.write(DataHelper.getUTF8(entry));
                fos.write(NL);
            }
        } catch (IOException ioe) {
            _log.error("Error writing trace entries", ioe);
        }
    }

    /** <p>Write out the message history once per minute, if not sooner. */
    private static final long WRITE_DELAY = 60*1000L;
    /** <p>Job writing the queued entries to the file. */
    private class WriteJob extends JobImpl {
        /**
         * <p>The write job that flushes the pending message history.
         */
        public WriteJob() {
            super(MessageHistory.this._context);
        }
        /**
         * <p>The name of this job.
         *
         * @return the job name shown in job queue listings and logs, suffixed with
         *         "(disabled)" while message history logging is turned off
         */
        public String getName() { return _doLog ? "Message Debug Log" : "Message Debug Log (disabled)"; }
        /**
         * <p>Flush pending entries, refresh settings, and reschedule.
         */
        public void runJob() {
            flushEntries();
            updateSettings();
            requeue(WRITE_DELAY);
        }
    }

}
