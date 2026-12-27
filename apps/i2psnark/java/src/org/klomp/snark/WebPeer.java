package org.klomp.snark;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import net.i2p.client.streaming.I2PSocketEepGet;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.data.DataHelper;
import net.i2p.util.EepGet;
import net.i2p.util.Log;

/**
 * <p>BEP 19. Does not have an associated PeerState. All request tracking is done here.
 *
 * @since 0.9.49
 */
class WebPeer extends Peer implements EepGet.StatusListener {

    /** <p>The coordinator requesting the pieces. */
    private final PeerCoordinator _coordinator;
    /** <p>The HTTP URL of the web seed. */
    private final URI _uri;
    /** <p>The requests from the coordinator awaiting their responses. */
    private final List<Request> outstandingRequests = new ArrayList<>();
    /** <p>True if the torrent has several files. */
    private final boolean isMultiFile;
    /** <p>The request most recently sent. */
    private Request lastRequest;
    /** <p>Listener notified of the peer's messages. */
    private PeerListener listener;
    /** <p>The pieces the seed has. */
    private BitField bitfield;
    /** <p>The thread reading from the seed. */
    private Thread thread;
    /** <p>True while the connection is open. */
    private boolean connected;
    /** <p>When the last data arrived. */
    private long lastRcvd;
    /** <p>Requests allowed in flight at once. */
    private int maxRequests;

    /**
     * <p>The bytes identifying a BEP19 web seed, matched by the UI
     * when it recognizes the connection.
     */
    public static final byte[] IDBytes = DataHelper.getASCII("WebSeedBEP19");
    /** <p>Time allowed for a response header. */
    private static final long HEADER_TIMEOUT = (long) 60 * 1000;
    /** <p>Total time allowed for one request. */
    private static final long TOTAL_TIMEOUT = 10 * (long) 60 * 1000;
    /** <p>Idle time before the seed is dropped. */
    private static final long INACTIVITY_TIMEOUT = 2 * (long) 60 * 1000;
    /** <p>Time a piece should be fetched within. */
    private static final long TARGET_FETCH_TIME = 2 * (long) 60 * 1000;
    /** <p>BEP 47: zeros for serving padding ranges, written in blocks. */
    private static final byte[] ZERO_BUFFER = new byte[4096];
    /** <p>Fewest requests allowed in flight, 128 KB of pieces. */
    private static final int ABSOLUTE_MIN_REQUESTS = 8;
    /** <p>Most requests allowed in flight, 2 MB of pieces. */
    private static final int ABSOLUTE_MAX_REQUESTS = 128;
    /** <p>Requests in flight we aim to keep at least. */
    private final int MIN_REQUESTS;
    /** <p>Requests in flight we stay below. */
    private final int MAX_REQUESTS;

    /**
     * <p>
     * Outgoing connection. Creates a disconnected peer given a PeerID, your own id and the relevant
     * MetaInfo.
     *
     * @param coord the coordinator that owns this web seed connection
     * @param uri must be http with .i2p host
     * @param peerID the 20-byte peer id this seed publishes
     * @param metainfo non-null
     */
    public WebPeer(PeerCoordinator coord, URI uri, PeerID peerID, MetaInfo metainfo) {
        super(peerID, null, null, metainfo);
        // no use asking for more than the number of chunks in a piece
        MAX_REQUESTS =
                Math.max(
                        1,
                        Math.min(
                                ABSOLUTE_MAX_REQUESTS,
                                metainfo.getPieceLength(0) / PeerState.PARTSIZE));
        MIN_REQUESTS = Math.min(ABSOLUTE_MIN_REQUESTS, MAX_REQUESTS);
        maxRequests = MIN_REQUESTS;
        isMultiFile = metainfo.getLengths() != null;
        _coordinator = coord;
        // We'll assume the base path is already encoded, because
        // it would have failed the checks in TrackerClient.getHostHash()
        _uri = uri;
    }

    /**
     * <p>String form of the web peer.
     */
    @Override
    public String toString() {
        return "WebSeed " + _uri;
    }

    /**
     * <p>Socket debug string, for debug printing.
     *
     * @return socket debug string (for debug printing)
     */
    @Override
    public synchronized String getSocket() {
        return toString() + ' ' + outstandingRequests.toString();
    }

    /** <p>The hash code of a Peer is the hash code of the peerID. */
    @Override
    public int hashCode() {
        // was super.hashCode() (identity), contradicting both this javadoc
        // and equals() below - a re-created WebPeer for the same web seed
        // missed its entry in hash-based collections
        return getPeerID().hashCode();
    }

    /** <p>Two Peers are equal when they have the same PeerID. All other properties are ignored. */
    @Override
    public boolean equals(Object o) {
        if (o instanceof WebPeer) {
            WebPeer p = (WebPeer) o;
            // TODO
            return getPeerID().equals(p.getPeerID());
        }
        return false;
    }

    /**
     * <p>The index of the next file in a multi-file torrent, or -1 when the current
     * file is the last one. Package-visible for tests: the write loop that walks a
     * byte range across file boundaries used to advance the index with no bound at
     * all, so a range ending exactly at a file boundary read past the end of the
     * file list and threw from inside the loop, after part of the body was already
     * on its way to the browser.
     *
     * @param filenum the file index in use now
     * @param fileCount the number of files in the torrent
     * @return the next index, or -1 when there is no next file
     * @since 0.9.72+
     */
    static int nextFileIndex(int filenum, int fileCount) {
        int next = filenum + 1;
        return next < fileCount ? next : -1;
    }

    /**
     * <p>Runs the connection to the other peer. This method does not return until the connection is
     * terminated.
     *
     * @param ignore our bitfield, ignore
     * @param uploadOnly if we are complete with skipped files, i.e. a partial seed
     */
    @Override
    public void runConnection(
            I2PSnarkUtil util,
            PeerListener listener,
            BandwidthListener bwl,
            BitField ignore,
            MagnetState mState,
            boolean uploadOnly) {
        if (uploadOnly) return;
        int successes = 0;
        long dl = 0;
        boolean notify = true;
        ByteArrayOutputStream out = null;
        // current requests per-loop
        List<Request> requests = new ArrayList<>(8);
        try {
            if (!util.connected()) {
                boolean ok = util.connect();
                if (!ok) return;
            }

            // This breaks out of the loop after any failure. TrackerClient will requeue eventually.
            loop:
            while (true) {
                I2PSocketManager mgr = util.getSocketManager(infohash);
                if (mgr == null) return;
                if (notify) {
                    synchronized (this) {
                        this.listener = listener;
                        bitfield = new BitField(metainfo.getPieces());
                        bitfield.setAll();
                        thread = Thread.currentThread();
                        connected = true;
                    }
                    listener.connected(this);
                    boolean want = listener.gotBitField(this, bitfield);
                    if (!want) return;
                    listener.gotChoke(this, false);
                    notify = false;
                }

                synchronized (this) {
                    // clear out previous requests
                    if (!requests.isEmpty()) {
                        outstandingRequests.removeAll(requests);
                        requests.clear();
                    }
                    addRequest();
                    if (_log.shouldDebug()) _log.debug("Requests: " + outstandingRequests);
                    while (outstandingRequests.isEmpty()) {
                        if (_coordinator.getNeededLength() <= 0) {
                            if (_log.shouldDebug()) _log.debug("Complete: " + this);
                            break loop;
                        }
                        if (_log.shouldDebug()) _log.debug("No requests, sleeping: " + this);
                        connected = false;
                        out = null;
                        try {
                            this.wait();
                        } catch (InterruptedException ie) {
                            if (_log.shouldWarn())
                                _log.warn("Interrupted waiting for a request -> Ending the web peer" +
                                          "\n* " + this + Log.errorWords(ie));
                            break loop;
                        }
                    }
                    connected = true;
                    // Add current requests from outstandingRequests list and add to requests list.
                    // Do not remove from outstandingRequests until success.
                    lastRequest = outstandingRequests.get(0);
                    requests.add(lastRequest);
                    int piece = lastRequest.getPiece();

                    // Glue together additional requests if consecutive for a single piece.
                    // This will never glue together requests from different pieces,
                    // and the coordinator generally won't give us consecutive pieces anyway.
                    // Servers generally won't support multiple byte ranges anymore.
                    for (int i = 1; i < outstandingRequests.size(); i++) {
                        if (i >= maxRequests) break;
                        Request r = outstandingRequests.get(i);
                        if (!shouldRequest(r.len)) break;
                        if (r.getPiece() == piece && lastRequest.off + lastRequest.len == r.off) {
                            requests.add(r);
                            lastRequest = r;
                        } else {
                            /* not consecutive for this piece; cannot be glued into the open byte range */
                        }
                    }
                }

                Request first = requests.get(0);
                Request last = requests.get(requests.size() - 1);
                int piece = first.getPiece();
                int off = first.off;
                long toff = (((long) piece) * metainfo.getPieceLength(0)) + off;
                int tlen = (last.off - first.off) + last.len;
                long start = System.currentTimeMillis();
                ///// TODO direct to file, not in-memory
                if (out == null) out = new ByteArrayOutputStream(tlen);
                else out.reset();
                int filenum = -1;

                // Loop for each file if multifile and crosses file boundaries.
                // Once only for single file.
                while (out.size() < tlen) {

                    // need these three things:
                    // url to fetch
                    String url;
                    // offset in fetched file
                    long foff;
                    // length to fetch, will be adjusted if crossing a file boundary
                    int flen = tlen - out.size();

                    if (isMultiFile) {
                        // multifile
                        List<Long> lengths = metainfo.getLengths();
                        long limit = 0;
                        if (filenum < 0) {
                            // find the first file number and limit, inclusive/exclusive
                            long[] ends = metainfo.fileEnds();
                            filenum = metainfo.fileIndex(toff);
                            if (filenum >= ends.length) {
                                throw new IllegalStateException(lastRequest.toString());
                            }
                            foff = toff - (filenum == 0 ? 0 : ends[filenum - 1]);
                            limit = ends[filenum] - toff;
                        } else {
                            // next file — bounded the same way the first-file branch
                            // bounds its own index: a request whose range ends exactly
                            // at a file boundary would otherwise walk off the end of
                            // the list and throw IndexOutOfBoundsException from inside
                            // the write loop, after part of the body is already sent.
                            filenum = nextFileIndex(filenum, lengths.size());
                            if (filenum < 0) {
                                throw new IllegalStateException(lastRequest.toString());
                            }
                            foff = 0;
                            limit = lengths.get(filenum).longValue();
                        }

                        if (limit > 0 && flen > limit) flen = (int) limit;

                        if (metainfo.isPaddingFile(filenum)) {
                            // BEP 47: padding bytes are all zeros, written in blocks
                            for (int done = 0; done < flen; done += ZERO_BUFFER.length) {
                                out.write(ZERO_BUFFER, 0, Math.min(ZERO_BUFFER.length, flen - done));
                            }
                            if (_log.shouldDebug()) _log.debug("Skipped padding file " + filenum);
                            continue;
                        }

                        // build url
                        String uri = _uri.toString();
                        StringBuilder buf = new StringBuilder(uri.length() + 128);
                        buf.append(uri);
                        if (!uri.endsWith("/")) buf.append('/');
                        // See BEP 19 rules
                        URIUtil.encodePath(buf, metainfo.getName());
                        List<String> path = metainfo.getFiles().get(filenum);
                        for (int i = 0; i < path.size(); i++) {
                            buf.append('/');
                            URIUtil.encodePath(buf, path.get(i));
                        }
                        url = buf.toString();
                    } else {
                        // single file
                        // See BEP 19 rules
                        String uri = _uri.toString();
                        if (uri.endsWith("/")) url = uri + URIUtil.encodePath(metainfo.getName());
                        else url = uri;
                        foff = toff;
                        flen = tlen;
                    }

                    // do the fetch
                    EepGet get =
                            new I2PSocketEepGet(
                                    util.getContext(), mgr, 0, flen, flen, null, out, url);
                    get.addHeader("User-Agent", util.getUserAgent(infohash));
                    get.addHeader("Range", "bytes=" + foff + '-' + (foff + flen - 1));
                    get.addStatusListener(this);
                    int osz = out.size();
                    if (_log.shouldDebug())
                        _log.debug("Fetching piece " + piece + " from a webseed"
                                   + " -> Offset: " + off + " bytes * Length: " + flen
                                   + " bytes"
                                   // the file offset and the URL are the two values that
                                   // cannot be shortened, so they get their own line
                                   + "\n* File offset: " + foff + " bytes * URL: " + url);
                    if (get.fetch(HEADER_TIMEOUT, TOTAL_TIMEOUT, INACTIVITY_TIMEOUT)) {
                        int resp = get.getStatusCode();
                        if (resp != 200 && resp != 206) {
                            fail(url, resp);
                            return;
                        }
                        int sz = out.size() - osz;
                        if (sz != flen) {
                            if (_log.shouldWarn())
                                _log.warn("Webseed fetch returned the wrong size"
                                          + " -> Received: " + sz + " bytes * Expected: "
                                          + flen + " bytes" + "\n* URL: " + url);
                            return;
                        }
                    } else {
                        if (out.size() > 0) {
                            // save any complete chunks received
                            DataInputStream dis =
                                    new DataInputStream(
                                            new ByteArrayInputStream(out.toByteArray()));
                            for (Iterator<Request> iter = requests.iterator(); iter.hasNext(); ) {
                                Request req = iter.next();
                                if (dis.available() < req.len) break;
                                req.read(dis, this);
                                iter.remove();
                                if (_log.shouldWarn())
                                    _log.warn("Saved chunk " + req + " recvd before failure");
                            }
                        }
                        int resp = get.getStatusCode();
                        fail(url, resp);
                        return;
                    }

                    successes++;
                    dl += flen;

                    if (!isMultiFile) break;
                } // for each file

                // all data received successfully, now process it
                if (_log.shouldDebug())
                    _log.debug("Fetch of piece: " + piece + " chunks: " + requests.size()
                               + " offset: " + off + " torrent offset: " + toff + " len: "
                               + tlen + " successful");
                DataInputStream dis =
                        new DataInputStream(new ByteArrayInputStream(out.toByteArray()));
                for (Request req : requests) {
                    req.read(dis, this);
                }

                PartialPiece pp = last.getPartialPiece();
                synchronized (pp) {
                    // Last chunk needed for this piece?
                    if (pp.isComplete()) {
                        if (listener.gotPiece(this, pp)) {
                            if (_log.shouldDebug()) _log.debug("Got " + piece + ": " + this);
                        } else {
                            if (_log.shouldWarn()) _log.warn("Got BAD " + piece + " from " + this);
                            return;
                        }
                    } else {
                        // piece not complete
                    }
                }

                long time = lastRcvd - start;
                if (time < TARGET_FETCH_TIME) maxRequests = Math.min(MAX_REQUESTS, 2 * maxRequests);
                else if (time > 2 * TARGET_FETCH_TIME)
                    maxRequests = Math.max(MIN_REQUESTS, maxRequests / 2);
            } // request loop
        } catch (IOException eofe) {
            if (_log.shouldWarn())
                _log.warn("Reading from a web peer failed -> Ending the connection" +
                          "\n* " + this + Log.errorWords(eofe));
        } finally {
            List<Request> pcs = returnPartialPieces();
            synchronized (this) {
                connected = false;
                outstandingRequests.clear();
            }
            requests.clear();
            if (!pcs.isEmpty()) listener.savePartialPieces(this, pcs);
            listener.disconnected(this);
            disconnect();
            if (_log.shouldInfo())
                _log.info(this + " finished -> Successful fetches: " + successes
                          + " * Downloaded: " + dl + " bytes");
        }
    }

    /**
     * <p>Handle a failed fetch, banning the webseed if appropriate.
     *
     * @param url the URL that failed
     * @param resp the HTTP response code
     */
    private void fail(String url, int resp) {
        if (_log.shouldWarn())
            _log.warn("Webseed fetch failed -> Status: " + resp + " * URL: " + url);
        if (resp == 301
                || resp == 308
                || resp == 401
                || resp == 403
                || resp == 404
                || resp == 410
                || resp == 414
                || resp == 416
                || resp == 451) {
            // ban forever
            _coordinator.banWebPeer(_uri.getHost(), true);
            if (_log.shouldWarn())
                _log.warn("Webseed banned permanently -> URL: " + url);
        } else if (resp == 429 || resp == 503) {
            // ban for a while
            _coordinator.banWebPeer(_uri.getHost(), false);
            if (_log.shouldWarn())
                _log.warn("Webseed banned temporarily -> URL: " + url);
        }
    }

    /**
     * <p>The max pipeline.
     *
     * @return maximum concurrent piece requests to this peer
     */
    @Override
    public int getMaxPipeline() {
        return maxRequests;
    }

    /**
     * <p>Whether the peer is connected.
     *
     * @return true if the connection to this peer is still up
     */
    @Override
    public boolean isConnected() {
        synchronized (this) {
            return connected;
        }
    }

    @Override
    synchronized void disconnect() {
        if (thread != null) thread.interrupt();
    }

    /**
     * <p>Handle a have message.
     */
    @Override
    public void have(int piece) { /* no-op */ }

    @Override
    void cancel(int piece) { /* no-op */ }

    @Override
    void request() {
        addRequest();
    }

    /**
     * <p>Whether we are interested.
     *
     * @return false always; a web seed publishes no bitfield
     */
    @Override
    public boolean isInterested() {
        return false;
    }

    /**
     * <p>Whether the peer is interesting.
     *
     * @return true if we want anything more from this peer
     */
    @Override
    public boolean isInteresting() {
        return true;
    }

    /**
     * <p>Handle a choke or unchoke message.
     */
    @Override
    public void setChoking(boolean choke) { /* no-op */ }

    /**
     * <p>Whether we are choking.
     *
     * @return false always; we never block a web seed
     */
    @Override
    public boolean isChoking() {
        return false;
    }

    /**
     * <p>Whether we are choked.
     *
     * @return false always; choke messages are ignored
     */
    @Override
    public boolean isChoked() {
        return false;
    }

    /**
     * <p>The inactive time.
     *
     * @return ms since data was last received from this peer
     */
    @Override
    public long getInactiveTime() {
        if (lastRcvd <= 0) return -1;
        long now = System.currentTimeMillis();
        return now - lastRcvd;
    }

    /**
     * <p>The max inactive time.
     *
     * @return inactivity limit in ms before the peer is dropped
     */
    @Override
    public long getMaxInactiveTime() {
        return PeerCoordinator.MAX_INACTIVE;
    }

    /**
     * <p>Handle a keep-alive message.
     */
    @Override
    public void keepAlive() { /* no-op */ }

    /**
     * <p>Retransmit pending requests.
     */
    @Override
    public void retransmitRequests() { /* no-op */ }

    /**
     * <p>Handle a completed message.
     */
    @Override
    public int completed() {
        return metainfo.getPieces();
    }

    /**
     * <p>Whether the peer completed the torrent.
     *
     * @return true always; a web seed is finished as soon as it connects
     */
    @Override
    public boolean isCompleted() {
        return true;
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>True, and the answer matters: a web seed's peer id carries a hash of its URL, not
     * an I2P destination, so PEX must not offer it to peers as somewhere to connect to.
     *
     * @return true, this is a BEP 19 web seed
     * @since 0.9.49
     */
    @Override
    public boolean isWebPeer() {
        return true;
    }


    /**
     * <p>{@inheritDoc}
     *
     * Counted in the coordinator as well, since super doesn't have a PeerState.
     *
     * @since 0.9.62
     */
    @Override
    public void downloaded(int size) {
        super.downloaded(size);
        _coordinator.downloaded(size);
    }

    /**
     * <p>Should we request this many bytes?
     *
     * @return true if the coordinator allows this peer to request that many bytes
     * @since 0.9.62
     */
    @Override
    public boolean shouldRequest(int size) {
        return _coordinator.shouldRequest(this, size);
    }


    /**
     * <p>Add requests for outstanding pieces, implementing part of PeerState.
     */
    private synchronized void addRequest() {
        boolean more_pieces = true;
        while (more_pieces) {
            more_pieces = outstandingRequests.size() < getMaxPipeline();
            // We want something and we don't have outstanding requests?
            if (more_pieces && lastRequest == null) {
                // we have nothing in the queue right now
                more_pieces = requestNextPiece();
            } else if (more_pieces) {
                // Continue requesting the rest of the current piece; padding-only
                // sub-blocks are marked as received (zeros) and skipped inside
                PartialPiece nextPiece = lastRequest.getPartialPiece();
                Request req = nextPiece.getRequest(lastRequest.off + lastRequest.len);
                if (req == null) {
                    more_pieces = requestNextPiece();
                } else {
                    outstandingRequests.add(req);
                    lastRequest = req;
                    if (shouldRequest(req.len)) this.notifyAll();
                }
            }
        }
    }

    /**
     * <p>
     * Starts requesting first chunk of next piece. Returns true if something has been added to the
     * requests, false otherwise.
     *
     * @return true if a request for the next piece, or an adopted partial piece, was queued,
     *         false if nothing was added
     */
    private synchronized boolean requestNextPiece() {
        // the coordinator can poke request() before runConnection's notify
        // block assigns listener/bitfield - nothing to request until then
        if (listener == null || bitfield == null) {
            return false;
        }
        // Check for adopting an orphaned partial piece
        PartialPiece pp = listener.getPartialPiece(this, bitfield);
        if (pp != null) {
            // Double-check that r not already in outstandingRequests
            if (!getRequestedPieces().contains(Integer.valueOf(pp.getPiece()))) {
                Request r = pp.getRequest();
                if (r == null) {
                    // BEP 47: piece is all padding, nothing to fetch
                    pp.release();
                    return false;
                }
                outstandingRequests.add(r);
                lastRequest = r;
                if (shouldRequest(r.len)) this.notifyAll();
                return true;
            } else {
                if (_log.shouldDebug())
                    _log.debug("Duplicate partial piece from the coordinator: " + pp);
                pp.release();
            }
        }

        // failsafe
        if (outstandingRequests.isEmpty()) lastRequest = null;

        return false;
    }

    /**
     * <p>Returns all pieces we are currently requesting.
     *
     * @return set of piece numbers, or empty set
     */
    private synchronized Set<Integer> getRequestedPieces() {
        Set<Integer> rv = new HashSet<>(outstandingRequests.size() + 1);
        for (Request req : outstandingRequests) {
            rv.add(Integer.valueOf(req.getPiece()));
        }
        return rv;
    }

    /**
     * <p>Return partial pieces to the coordinator.
     *
     * @return list of partial piece requests
     */
    private synchronized List<Request> returnPartialPieces() {
        Set<Integer> pcs = getRequestedPieces();
        List<Request> rv = new ArrayList<>(pcs.size());
        for (Integer p : pcs) {
            Request req = getLowestOutstandingRequest(p.intValue());
            if (req != null) rv.add(req);
        }
        // the blocks of the requests dropped here go back into the pool for their piece
        PeerState.clearClaims(outstandingRequests);
        outstandingRequests.clear();
        return rv;
    }

    /**
     * <p>Returns the request with the lowest offset for the given piece.
     *
     * @param piece the piece index
     * @return the lowest-offset request, or null
     */
    private synchronized Request getLowestOutstandingRequest(int piece) {
        Request rv = null;
        int lowest = Integer.MAX_VALUE;
        for (Request r : outstandingRequests) {
            if (r.getPiece() == piece && r.off < lowest) {
                lowest = r.off;
                rv = r;
            }
        }
        return rv;
    }

    /**
     * <p>This EepGet status listener helps maintain the state for the web page.
     *
     * {@inheritDoc}
     */
    public void bytesTransferred(
            long alreadyTransferred,
            int currentWrite,
            long bytesTransferred,
            long bytesRemaining,
            String url) {
        lastRcvd = System.currentTimeMillis();
    }

    /**
     * <p>{@inheritDoc}
     */
    public void attemptFailed(
            String url,
            long bytesTransferred,
            long bytesRemaining,
            int currentAttempt,
            int numRetries,
            Exception cause) {}

    /**
     * <p>{@inheritDoc}
     */
    public void transferComplete(
            long alreadyTransferred,
            long bytesTransferred,
            long bytesRemaining,
            String url,
            String outputFile,
            boolean notModified) {}

    /**
     * <p>{@inheritDoc}
     */
    public void transferFailed(
            String url, long bytesTransferred, long bytesRemaining, int currentAttempt) {}

    /**
     * <p>{@inheritDoc}
     */
    public void headerReceived(String url, int attemptNum, String key, String val) { /* no-op */ }

    /**
     * <p>{@inheritDoc}
     */
    public void attempting(String url) { /* no-op */ }

}
