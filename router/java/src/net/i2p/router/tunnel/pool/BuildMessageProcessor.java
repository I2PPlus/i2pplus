package net.i2p.router.tunnel.pool;

import java.io.File;
import net.i2p.crypto.ChaCha20;
import net.i2p.crypto.EncType;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.SessionKey;
import net.i2p.data.i2np.BuildRequestRecord;
import net.i2p.data.i2np.EncryptedBuildRecord;
import net.i2p.data.i2np.ShortEncryptedBuildRecord;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.startup.CreateRouterInfoJob;
import net.i2p.router.util.DecayingBloomFilter;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Receive the build message at a certain hop, decrypt its encrypted record,
 * read the enclosed tunnel request, decide how to reply, write the reply,
 * encrypt the reply record, and return a TunnelBuildMessage to forward on to
 * the next hop.
 * <p>
 * There is only one of these.
 * Instantiated by {@link BuildHandler}.
 *
 * @since 0.9.51 moved to {@code tunnel.pool} package
 */
class BuildMessageProcessor {

    /**
     * <p>Stat name for a build request record whose reply key had already been seen
     * by the duplicate filter - the same build arriving twice, from a retransmit
     * or from a peer that did not get its reply.
     */
    static final String STAT_REQUEST_DUP = "tunnel.buildRequestDup";

    /**
     * <p>Stat name for a build request record carrying the all-zero invalid reply
     * key sentinel, which the spec forbids and only a buggy implementation
     * sends - the in-tree comment names i2pd.
     */
    static final String STAT_REQUEST_BAD_REPLY_KEY = "tunnel.buildRequestBadReplyKey";

    /**
     * <p>Stat name for a short build message that arrived at a router whose build
     * key is not ECIES, so no record of it can be decrypted here - a peer that
     * picked the wrong message type for us, or is probing.
     */
    static final String STAT_REQUEST_SHORT_RECORD = "tunnel.buildRequestShortRecord";

    /** <p>Rate stat periods for the three counters this class writes. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Create the counters the decrypt path writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so both of these
     * reported nothing while looking like working counters: every duplicate
     * build request and every request carrying the invalid reply key was counted
     * and thrown away, while the drop and reject counters for the same requests,
     * registered next door in {@link BuildHandler}, reported normally. The names
     * are constants shared by the write sites and this registration so the two
     * cannot drift apart.
     * <p>
     * All are declared required, not plain: {@code createRateStat()} is a no-op
     * unless <code>stat.full</code> is set, and its default is false.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRequiredRateStat(STAT_REQUEST_DUP,
                                     "Duplicate tunnel build request (reply key seen before)",
                                     "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat(STAT_REQUEST_BAD_REPLY_KEY,
                                     "Tunnel build request with the invalid reply key",
                                     "Tunnels [Participating]", RATES);
        stats.createRequiredRateStat(STAT_REQUEST_SHORT_RECORD,
                                     "Short tunnel build request for a non-ECIES build key",
                                     "Tunnels [Participating]", RATES);
    }

    /** <p>The router context the builds happen in. */
    private final RouterContext ctx;
    /** <p>Logger for this class. */
    private final Log log;
    /** <p>Build ids already seen, to drop duplicates. */
    private final DecayingBloomFilter _filter;

    /**
     * <p>Creates a new BuildMessageProcessor.
     * @param ctx the router context
     */
    public BuildMessageProcessor(RouterContext ctx) {
        this.ctx = ctx;
        log = ctx.logManager().getLog(getClass());
        _filter = selectFilter();
        registerStats(ctx.statManager());
    }

    /**
     * <p>For N typical part tunnels and rejecting 50%, that's 12N requests per hour.
     * This is the equivalent of (12N/600) KBps through the IVValidator filter.
     * <p>
     * Target false positive rate is 1E-5 or lower.
     *
     * @return the IV filter sized for this router's memory and tunnel count
     * @since 0.9.24
     */
    private DecayingBloomFilter selectFilter() {
        long maxMemory = SystemVersion.getMaxMemory();
        boolean isSlow = SystemVersion.isSlow();
        boolean isAndroid = SystemVersion.isAndroid();
        int m = 19; // 128 KB - appx 2K part. tunnels or 24K req/hr

        if (maxMemory < 256*1024*1024L) {
            // 32 KB
            // appx 500 part. tunnels or 6K req/hr
            m = 17;
        } else if (isSlow || isAndroid) {
            // 64 KB
            // appx 1K part. tunnels or 12K req/hr
            m = 18;
        } else if (maxMemory >= 1024*1024*1024L) {
            // 8 MB
            // appx 80K part. tunnels or 960K req/hr
            m = 25;
        } else if (maxMemory >= 512*1024*1024L) {
            // 4 MB
            // appx 40K part. tunnels or 480K req/hr
            m = 24;
        } else if (maxMemory >= 256*1024*1024L) {
            // 2 MB
            // appx 20K part. tunnels or 240K req/hr
            m = 23;
        }

        // Too early, keys not registered with key manager yet
        // ... rather than duplicating all the logic in LoadRouterInfoJob,
        // just look for a short router.keys.dat file.
        // If it doesn't exist, it will be created later as EC.
        // If we're rekeying to EC, it's ok to have a longer duration this time.
        File f = CreateRouterInfoJob.keysFile(ctx);
        boolean isEC = f.length() < 663;
        int duration;
        if (isEC) {
            // EC build records have a minute timestamp, so the Bloom filter can turn over faster
            duration = 8*60*1000;
            // shorter duration filter does not need to be as big
            m = Math.max(m - 3, 17);
        } else {
            // ElG build records have an hour timestamp
            duration = 60*60*1000;
        }
        if (log.shouldInfo())
            log.info("Selected Bloom filter m = " + m);
        return new DecayingBloomFilter(ctx, duration, 32, "TunnelBMP", m);
    }

    /**
     * <p>Whether a build message cannot be answered by the build key we hold.
     * <p>A short build message carries short records, and only an ECIES build key
     * decrypts one: the ElGamal layout reads a 528-byte record out of the 218-byte
     * short record, so it would walk off the end of the array before the
     * {@link DataFormatException} the caller handles could be thrown. A peer that
     * sends a short build to a router with an ElGamal or DSA build key is asking a
     * question that cannot be answered here, so the message is refused before any
     * decryption is attempted. Package-visible for testing.
     *
     * @param isShort true for a short (proposal 152) build message
     * @param type the type of the build key we would decrypt with
     * @return true if the message must be refused rather than decrypted
     * @since 0.9.72+
     */
    static boolean refusedByKeyType(boolean isShort, EncType type) {
        return isShort && type != EncType.ECIES_X25519;
    }

    /**
     * <p>Decrypt the record targeting us, encrypting all of the other records with the included
     * reply key and IV.  The original, encrypted record targeting us is removed from the request
     * message (so that the reply can be placed in that position after going through the decrypted
     * request record).
     * <p>
     * Note that this layer-decrypts the build records in-place.
     * Do not call this more than once for a given message.
     *
     * @param msg the tunnel build message
     * @param ourHash our router hash
     * @param privKey our private key
     * @return the current hop's decrypted record or null on failure
     */
    public BuildRequestRecord decrypt(TunnelBuildMessage msg, Hash ourHash, PrivateKey privKey) {
        BuildRequestRecord rv = null;
        int ourHop = -1;
        byte[] ourHashData = ourHash.getData();
        boolean isShort = msg.getType() == ShortTunnelBuildMessage.MESSAGE_TYPE;
        if (refusedByKeyType(isShort, privKey.getType())) {
            if (log.shouldWarn())
                log.warn("Short build message for a " + privKey.getType() + " build key -> Refusing the request" +
                         " * MsgID: " + msg.getUniqueId());
            ctx.statManager().addRateData(STAT_REQUEST_SHORT_RECORD, 1);
            return null;
        }
        for (int i = 0; i < msg.getRecordCount(); i++) {
            EncryptedBuildRecord rec = msg.getRecord(i);
            boolean eq = DataHelper.eq(ourHashData, 0, rec.getData(), 0, BuildRequestRecord.PEER_SIZE);
            if (eq) {
                try {
                    rv = new BuildRequestRecord(ctx, privKey, rec);

                    if (isShort) {
                        SessionKey sk = rv.getChaChaReplyKey();
                        boolean isDup = _filter.add(sk.getData(), 0, 32);
                        if (isDup) {
                            if (log.shouldWarn())
                                log.warn("Duplicate " + privKey.getType() + " record received -> Request already answered" +
                                         " * MsgID: " + msg.getUniqueId() + ' ' + rv);
                            ctx.statManager().addRateData(STAT_REQUEST_DUP, 1);
                            return null;
                        }
                    } else {
                        // i2pd bug
                        boolean isBad = SessionKey.INVALID_KEY.equals(rv.readReplyKey());
                        if (isBad) {
                            if (log.shouldWarn())
                                log.warn("Bad reply key -> The peer sent an invalid key, an i2pd bug" +
                                         " * MsgID: " + msg.getUniqueId() + ' ' + rv);
                            ctx.statManager().addRateData(STAT_REQUEST_BAD_REPLY_KEY, 1);
                            return null;
                        }

                        // The spec says to feed the 32-byte AES-256 reply key into the Bloom filter.
                        // But we were using the first 32 bytes of the encrypted reply.
                        // Fixed in 0.9.24
                        boolean isEC = ctx.keyManager().getPrivateKey().getType() == EncType.ECIES_X25519;
                        int off = isEC ? BuildRequestRecord.OFF_REPLY_KEY_EC : BuildRequestRecord.OFF_REPLY_KEY;
                        boolean isDup = _filter.add(rv.getData(), off, 32);
                        if (isDup) {
                            if (log.shouldWarn())
                                log.warn("Duplicate " + privKey.getType() + " record received -> Request already answered" +
                                         " * MsgID: " + msg.getUniqueId() + ' ' + rv);
                            ctx.statManager().addRateData(STAT_REQUEST_DUP, 1);
                            return null;
                        }
                    }

                    if (log.shouldDebug())
                        log.debug("Build record found (" + privKey.getType() + ") -> Handling the request" +
                                  " * MsgID: " + msg.getUniqueId() + ' ' + rv + rv.toKeyString());
                    ourHop = i;
                    // TODO should we keep looking for a second match and fail if found?
                    break;
                } catch (DataFormatException dfe) {
                    // For ECIES routers, this is relatively common due to old routers that don't
                    // check enc type sending us ElG requests
                    if (log.shouldWarn())
                        log.warn(Log.packRow("Build record rejected -> Trying the next record",
                                             "Failure: " + DataHelper.messageOf(dfe),
                                             "MsgID: " + msg.getUniqueId()));
                    // on the microscopic chance that there's another router
                    // out there with the same first 16 bytes, go around again
                }
            }
        }
        if (rv == null) {
            // none of the records matched, b0rk
            return null;
        }

        if (isShort) {
            byte[] replyKey = rv.getChaChaReplyKey().getData();
            byte iv[] = new byte[12];
            for (int i = 0; i < msg.getRecordCount(); i++) {
                if (i != ourHop) {
                    EncryptedBuildRecord data = msg.getRecord(i);
                    // encrypt in-place, corrupts SDS
                    byte[] bytes = data.getData();
                    // slot number, little endian
                    iv[4] = (byte) i;
                    ChaCha20.encrypt(replyKey, iv, bytes, 0, bytes, 0, ShortEncryptedBuildRecord.LENGTH);
                }
            }
        } else {
            SessionKey replyKey = rv.readReplyKey();
            byte iv[] = rv.readReplyIV();
            for (int i = 0; i < msg.getRecordCount(); i++) {
                if (i != ourHop) {
                    EncryptedBuildRecord data = msg.getRecord(i);
                    // encrypt in-place, corrupts SDS
                    byte[] bytes = data.getData();
                    ctx.aes().encrypt(bytes, 0, bytes, 0, replyKey, iv, 0, EncryptedBuildRecord.LENGTH);
                }
            }
        }
        msg.setRecord(ourHop, null);
        return rv;
    }
}
