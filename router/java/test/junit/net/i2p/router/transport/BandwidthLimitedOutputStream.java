package net.i2p.router.transport;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.DataHelper;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * <p>Wraps an outbound stream so every write asks the bandwidth limiter for an
 * allocation first, the way a real transport connection does. Used to run a test
 * against a throttled link.
 */
public class BandwidthLimitedOutputStream extends FilterOutputStream {
    /** <p>Peer the stream is charged to, null when the test has no peer.</p> */
    private RouterIdentity _peer;
    /** <p>Bandwidth-limiter target naming the peer, or {@code "unknown"}.</p> */
    private String _peerTarget;
    /** <p>Context supplying the clock and the bandwidth limiter.</p> */
    private RouterContext _context;
    /** <p>Logger for the slow-allocation warning.</p> */
    private Log _log;
    /** <p>The allocation request the last write is waiting on, for a test to inspect.</p> */
    private FIFOBandwidthLimiter.Request _currentRequest;

    /**
     * <p>Throttles every write through the context's bandwidth limiter, charging
     * the bytes to {@code peer}.
     *
     * @param context supplies the clock and the bandwidth limiter
     * @param source the stream the bytes finally go to
     * @param peer the peer to charge, null to charge an unnamed target
     */
    public BandwidthLimitedOutputStream(RouterContext context, OutputStream source, RouterIdentity peer) {
        super(source);
        _context = context;
        _peer = peer;
        if (peer != null) _peerTarget = peer.getHash().toBase64();
        else _peerTarget = "unknown";
        _log = context.logManager().getLog(BandwidthLimitedOutputStream.class);
        _currentRequest = null;
    }

    /**
     * <p>The allocation request the last write is waiting on, so a test can see the
     * stream is throttled. Null before the first write.
     *
     * @return the pending request, or null if none is outstanding
     */
    public FIFOBandwidthLimiter.Request getCurrentRequest() {
        return _currentRequest;
    }

    @Override
    public void write(int val) throws IOException {
        if (_log.shouldDebug())
            _log.debug("Bandwidth-limited stream asked to write one byte -> Requesting an allocation");
        long before = _context.clock().now();
        FIFOBandwidthLimiter.Request req = _context.bandwidthLimiter().requestOutbound(1, 0, _peerTarget);
        // only a single byte, no need to loop
        req.waitForNextAllocation();
        long waited = _context.clock().now() - before;
        if (waited > 1000 && _log.shouldWarn())
            _log.warn(Log.packRow("Waiting to write one byte took over a second -> Continuing the write",
                                  "Waited: " + DataHelper.formatDuration(waited)));
        out.write(val);
    }

    @Override
    public void write(byte[] src) throws IOException {
        write(src, 0, src.length);
    }

    @Override
    public void write(byte[] src, int off, int len) throws IOException {
        if (_log.shouldDebug()) _log.debug("Writing " + len + " bytes");
        if (src == null) return;
        if (len <= 0) return;
        if (len + off > src.length) throw new IllegalArgumentException("what are you thinking?  len=" + len + ", off=" + off + ", data=" + src.length);
        _currentRequest = _context.bandwidthLimiter().requestOutbound(len, 0, _peerTarget);

        int written = 0;
        while (written < len) {
            int allocated = len - _currentRequest.getPendingRequested();
            int toWrite = allocated - written;
            if (toWrite > 0) {
                try {
                    out.write(src, off + written, toWrite);
                } catch (IOException ioe) {
                    _currentRequest.abort();
                    _currentRequest = null;
                    throw ioe;
                }
                written += toWrite;
            }
            _currentRequest.waitForNextAllocation();
        }
        synchronized (this) {
            _currentRequest = null;
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (this) {
            if (_currentRequest != null) _currentRequest.abort();
        }
        super.close();
    }
}
