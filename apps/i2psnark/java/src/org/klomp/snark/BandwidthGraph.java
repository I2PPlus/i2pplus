package org.klomp.snark;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;

import net.i2p.I2PAppContext;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Self-contained bandwidth sampler for the snark screen log graph.
 *
 * Every SAMPLE_INTERVAL_MS, snapshots the cumulative traffic counters (peer wire
 * rates summed over torrents, datagram counters fed by DatagramSender and the
 * receive paths, HTTP tracker counters fed by {@link I2PSnarkUtil}) and stores per-interval
 * byte totals in a fixed ring. Runs for the webapp's lifetime, independent of any
 * browser being open, so the graph stays continuous.
 *
 * Flushes to the tmp dir every FLUSH_INTERVAL_MS so history survives webapp or
 * router restarts; entries older than WINDOW_MS are dropped on load. Each router
 * takes the first file name in that dir it may write, so a router running as a
 * different user cannot block the others.
 *
 * @since 0.9.71+
 */
public class BandwidthGraph extends SimpleTimer2.TimedEvent {

    /** <p>Sample once per minute. */
    public static final long SAMPLE_INTERVAL_MS = 60 * 1000;
    /** <p>Ring capacity: 240 samples = 4 hours at 60 s. */
    public static final int CAPACITY = 240;
    /** <p>Window covered by a full ring, in ms; older persisted samples are dropped. */
    public static final long WINDOW_MS = CAPACITY * SAMPLE_INTERVAL_MS;
    /** <p>Flush to disk every five minutes. */
    private static final long FLUSH_INTERVAL_MS = 5 * 60 * 1000;

    /** <p>Stem of the file holding the saved samples. */
    private static final String FILE_STEM = "i2p-snark-bandwidth";
    /** <p>Extension of the file holding the saved samples. */
    private static final String FILE_EXT = ".dat";
    /**
     * <p>How many file names to try before giving up. A router running as a
     * different user on the same machine claims the shared name first, and the
     * sticky bit on a world-writable tmp dir lets us read its file but never
     * replace it, so each router needs its own.
     */
    static final int MAX_FILE_ATTEMPTS = 8;


    /** <p>Bytes sent over the datagram sockets. */
    private static final AtomicLong _datagramTx = new AtomicLong();
    /** <p>Bytes received over the datagram sockets. */
    private static final AtomicLong _datagramRx = new AtomicLong();
    /** <p>Bytes sent over the HTTP proxies. */
    private static final AtomicLong _httpTx = new AtomicLong();
    /** <p>Bytes received over the HTTP proxies. */
    private static final AtomicLong _httpRx = new AtomicLong();

    /**
     * <p>Record datagram bytes sent (DHT + UDP tracker funnel).
     *
     * @param bytes the datagram byte count to add to the cumulative sent total
     */
    public static void datagramSent(int bytes) { _datagramTx.addAndGet(bytes); }

    /**
     * <p>Record datagram bytes received (DHT + UDP tracker listeners).
     *
     * @param bytes the datagram byte count to add to the cumulative received total
     */
    public static void datagramReceived(int bytes) { _datagramRx.addAndGet(bytes); }

    /**
     * <p>Record an HTTP tracker/torrent fetch: approximate request size plus response size.
     *
     * @param txBytes the bytes sent, added only when greater than zero
     * @param rxBytes the bytes received, added only when greater than zero
     */
    public static void httpTransferred(long txBytes, long rxBytes) {
        if (txBytes > 0) {_httpTx.addAndGet(txBytes);}
        if (rxBytes > 0) {_httpRx.addAndGet(rxBytes);}
    }

    /** <p>The single instance of the graph. */
    private static volatile BandwidthGraph _instance;

    /**
     * <p>Start the sampler for this snark manager, loading prior history from the
     * tmp-dir file when present. Subsequent calls are no-ops.
     *
     * @param manager the manager whose torrent transfers the sampler records
     * @since 0.9.71+
     */
    public static synchronized void start(SnarkManager manager) {
        if (_instance != null) {return;}
        _instance = new BandwidthGraph(manager);
    }

    /**
     * <p>Stop the sampler and flush pending history. Safe to call repeatedly.
     *
     * @since 0.9.71+
     */
    public static synchronized void stop() {
        BandwidthGraph g = _instance;
        if (g == null) {return;}
        _instance = null;
        g.cancel();
        g.flush();
    }

    /**
     * <p>The current sample version: increments once per stored sample. Clients use it
     * to detect new data without parsing the samples themselves.
     *
     * @return monotonically increasing sample counter
     * @since 0.9.71+
     */
    public static long getVersion() {
        BandwidthGraph g = _instance;
        return g != null ? g._version : 0;
    }

    /**
     * <p>Serialize the ring oldest-first as "timestampSec,rxKB,txKB;...".
     * Values are KB (bytes/1024 rounded) to keep the wire format compact.
     *
     * @return compact CSV of every stored sample, empty string when none
     * @since 0.9.71+
     */
    public static String getSamples() {
        BandwidthGraph g = _instance;
        return g != null ? g.serialize() : "";
    }

    /** <p>The manager whose torrents are counted. */
    private final SnarkManager _manager;
    /** <p>Logger for the bandwidth graph. */
    private final Log _log;
    /** <p>The sample times, in a ring. */
    private final long[] _times = new long[CAPACITY];
    /** <p>The received bytes per sample. */
    private final long[] _rx = new long[CAPACITY];
    /** <p>The sent bytes per sample. */
    private final long[] _tx = new long[CAPACITY];
    /** <p>Position of the newest sample in the ring. */
    private int _head;
    /** <p>Samples held in the ring. */
    private int _count;
    /** <p>Increments whenever a sample is added. */
    private long _version;
    /** <p>When the samples were last saved to disk. */
    private long _lastFlush;
    /** <p>The file the samples are saved to, resolved once at startup. */
    private final File _file;
    /** <p>Whether a flush failure has already been logged at WARN. */
    private boolean _flushWarned;

    /** <p>Counter snapshots taken at the previous tick, for delta computation. */
    private long _lastDatagramTx, _lastDatagramRx, _lastHttpTx, _lastHttpRx;
    /** <p>When the last sample was taken. */
    private long _lastSampleTime;

    /**
     * <p>Builds the graph for one manager.
     *
     * @param manager the manager whose torrents are counted
     */
    private BandwidthGraph(SnarkManager manager) {
        super(I2PAppContext.getGlobalContext().simpleTimer2());
        _manager = manager;
        _log = I2PAppContext.getGlobalContext().logManager().getLog(BandwidthGraph.class);
        _file = resolveFile(new File(System.getProperty("java.io.tmpdir", "/tmp")));
        load();
        _lastSampleTime = System.currentTimeMillis();
        _lastFlush = _lastSampleTime;
        schedule(SAMPLE_INTERVAL_MS);
    }

    /**
     * <p>One sampling pass: derive interval bytes from counter deltas plus current
     * peer-wire rates, append to the ring, and flush periodically.
     */
    public synchronized void timeReached() {
        try {
            sample();
            long now = System.currentTimeMillis();
            if (now - _lastFlush >= FLUSH_INTERVAL_MS) {
                _lastFlush = now;
                flush();
            }
        } catch (Exception e) {
            // A bad pass must not kill the reschedule chain. No trace: the frames are
            // the sampling pass itself and repeat every pass.
            if (_log.shouldWarn())
                _log.warn("Bandwidth graph sample failed -> Rescheduling the next pass" +
                          SnarkLogFormatter.error(e));
        } finally {
            schedule(SAMPLE_INTERVAL_MS);
        }
    }

    /**
     * <p>Snapshot counters, compute deltas, and append one ring entry.
     */
    private void sample() {
        SnarkManager mgr = _manager;
        if (mgr == null) {return;}
        long now = System.currentTimeMillis();
        long elapsedMs = now - _lastSampleTime;
        _lastSampleTime = now;

        long datagramTx = _datagramTx.get(), datagramRx = _datagramRx.get();
        long httpTx = _httpTx.get(), httpRx = _httpRx.get();

        long tx = delta(datagramTx, _lastDatagramTx) + delta(httpTx, _lastHttpTx);
        long rx = delta(datagramRx, _lastDatagramRx) + delta(httpRx, _lastHttpRx);
        _lastDatagramTx = datagramTx;
        _lastDatagramRx = datagramRx;
        _lastHttpTx = httpTx;
        _lastHttpRx = httpRx;

        // Peer-wire rates are Bps; scale to this interval's bytes so all sources
        // share one unit.
        long peerDown = 0, peerUp = 0;
        for (Snark snark : mgr.getTorrents()) {
            if (!snark.isStopped()) {
                peerDown += snark.getDownloadRate();
                peerUp += snark.getUploadRate();
            }
        }
        double secs = elapsedMs / 1000.0;
        rx += Math.round(peerDown * secs);
        tx += Math.round(peerUp * secs);

        _times[_head] = now / 1000;
        _rx[_head] = Math.max(rx, 0);
        _tx[_head] = Math.max(tx, 0);
        _head = (_head + 1) % CAPACITY;
        if (_count < CAPACITY) {_count++;}
        _version++;
    }

    /**
     * <p>Counter delta with reset detection: a cumulative source that shrank was
     * reset, so only the post-reset amount is attributable to this interval.
     *
     * @param current the cumulative counter at the end of the interval
     * @param previous the cumulative counter at the start of the interval
     * @return the amount added during the interval, or current itself if the
     *         source was reset
     */
    private static long delta(long current, long previous) {
        return current >= previous ? current - previous : current;
    }

    /**
     * <p>Encode the graph data for saving.
     *
     * @return CSV "ts,rxKB,txKB;..." oldest-first — KB keeps the data URL small
     */
    private synchronized String serialize() {
        StringBuilder buf = new StringBuilder(48 * _count);
        int start = (_head - _count + CAPACITY) % CAPACITY;
        for (int i = 0; i < _count; i++) {
            int idx = (start + i) % CAPACITY;
            long rxKB = (_rx[idx] + 512) / 1024;
            long txKB = (_tx[idx] + 512) / 1024;
            buf.append(_times[idx]).append(',')
               .append(rxKB).append(',')
               .append(txKB);
            if (i < _count - 1) {buf.append(';');}
        }
        return buf.toString();
    }

    /**
     * <p>Write the serialized ring to the persistence file: a uniquely named temp
     * file in the same directory, then a rename over the target. Persistence is
     * best-effort by design, so a failure is logged and the graph keeps
     * sampling in memory.
     */
    private synchronized void flush() {
        try {
            writeAtomically(_file, serialize());
        } catch (IOException ioe) {
            // A file we cannot write stays unwriteable, so warn once, then debug.
            if (!_flushWarned) {
                _flushWarned = true;
                if (_log.shouldWarn()) {_log.warn(failMessage(_file, ioe));}
            } else if (_log.shouldDebug()) {
                _log.debug(failMessage(_file, ioe));
            }
        }
    }

    /**
     * <p>Replace the target file's contents with the data by writing a uniquely
     * named temp file in the same directory, then renaming over the target. The
     * unique name is what keeps a stale .tmp left behind by another router's
     * interrupted flush from blocking ours — under the sticky bit on a
     * world-writable tmp dir we could not replace it.
     *
     * @param target the file to replace
     * @param data the contents to write, UTF-8
     * @throws IOException if the temp file could not be created, written, or
     *                     renamed over the target
     * @since 0.9.72+
     */
    static void writeAtomically(File target, String data) throws IOException {
        File tmp = File.createTempFile(target.getName() + '-', ".tmp", target.getParentFile());
        try {
            Files.write(tmp.toPath(), data.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            tmp = null;
        } finally {
            // No-op once the rename has consumed it.
            if (tmp != null) {tmp.delete();}
        }
    }

    /**
     * <p>Load persisted samples younger than the window, seeding the ring so a fresh
     * webapp start still shows recent history. Reads only the file this router
     * resolved to write, so another user's router history never mixes in.
     */
    private void load() {
        if (!_file.exists()) {return;}
        try {
            String csv = new String(Files.readAllBytes(_file.toPath()), StandardCharsets.UTF_8);
            // Old persisted files store bytes; new ones store KB. Detect and discard old to avoid double-scaling.
            if (csv.contains(",") && csv.length() > 0) {
                boolean looksLikeBytes = false;
                for (String e : csv.split(";")) {
                    String[] p = e.split(",");
                    if (p.length == 3) {
                        try {
                            long rx = Long.parseLong(p[1].trim());
                            long tx = Long.parseLong(p[2].trim());
                            if (rx > 100000 || tx > 100000) { looksLikeBytes = true; break; }
                        } catch (NumberFormatException nfe) { /* non-numeric field; this row is not in the legacy byte format */ }
                    }
                }
                if (looksLikeBytes) { Files.deleteIfExists(_file.toPath()); return; }
            }
            long cutoff = (System.currentTimeMillis() - WINDOW_MS) / 1000;
            for (String entry : csv.split(";")) {
                String[] parts = entry.split(",");
                if (parts.length != 3) {continue;}
                try {
                    long ts = Long.parseLong(parts[0].trim());
                    long rx = Long.parseLong(parts[1].trim());
                    long tx = Long.parseLong(parts[2].trim());
                    if (ts < cutoff || ts > System.currentTimeMillis() / 1000 + 5) {continue;}
                    // Persisted values are now KB; convert back to bytes for internal ring
                    _times[_head] = ts;
                    _rx[_head] = rx * 1024;
                    _tx[_head] = tx * 1024;
                    _head = (_head + 1) % CAPACITY;
                    if (_count < CAPACITY) {_count++;}
                    _version++;
                } catch (NumberFormatException nfe) { /* corrupt sample line; skip it and keep the rest of the ring */ }
            }
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Loading the bandwidth graph history failed -> Starting with an empty ring" +
                          SnarkLogFormatter.error(ioe));
        }
    }

    /**
     * <p>Pick which file to persist to: the shared name if we may write it,
     * otherwise an incremented variant of it. A router running as a different
     * user claims the shared name first, and the sticky bit on a world-writable
     * tmp dir lets us read its file but never replace it, so each router needs
     * its own: i2p-snark-bandwidth-1.dat, -2.dat and so on.
     *
     * @param dir the tmp dir to persist in
     * @return the first name we may write, or the shared name when none is
     *         writable, so the flush reports one clear failure against it
     * @since 0.9.72+
     */
    static File resolveFile(File dir) {
        boolean dirWritable = dir.canWrite();
        for (int i = 0; i < MAX_FILE_ATTEMPTS; i++) {
            File f = new File(dir, fileName(i));
            if (f.exists()) {
                // Ours to rewrite, or somebody else's we can only read.
                if (f.canWrite()) {return f;}
            } else if (dirWritable) {
                return f;
            }
        }
        return new File(dir, fileName(0));
    }

    /**
     * <p>Name of the nth persistence file.
     *
     * @param n 0 for the shared name, higher for the per-router variants used
     *          when a lower-numbered name is already claimed
     * @return the file name, i2p-snark-bandwidth.dat or i2p-snark-bandwidth-N.dat
     * @since 0.9.72+
     */
    static String fileName(int n) {
        return FILE_STEM + (n <= 0 ? "" : "-" + n) + FILE_EXT;
    }

    /**
     * <p>One log line describing a persistence failure. No stack trace: an
     * access-denied write says nothing beyond the path.
     * <p>The path is printed once. A {@code FileSystemException} message already
     * names the file it failed on, and repeating it after the reason spends the
     * columns the row has for the reason.
     *
     * @param file the file the flush tried to write
     * @param ioe the failure to describe
     * @return the message, naming the reason and the file it failed on once
     * @since 0.9.72+
     */
    static String failMessage(File file, IOException ioe) {
        String reason;
        if (ioe instanceof AccessDeniedException) {
            reason = "Access denied";
        } else if (ioe.getMessage() != null && !ioe.getMessage().isEmpty()) {
            reason = ioe.getMessage();
        } else {
            reason = ioe.getClass().getSimpleName();
        }
        String path = file.getAbsolutePath();
        return reason.contains(path) ? "Bandwidth graph flush failed -> " + reason
                                     : "Bandwidth graph flush failed -> " + reason + " * File: " + path;
    }
}
