package net.i2p.router.tunnel.pool;

import java.util.List;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.crypto.ChaCha20;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.i2np.BuildResponseRecord;
import net.i2p.data.i2np.EncryptedBuildRecord;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.ShortEncryptedBuildRecord;
import net.i2p.data.i2np.ShortTunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelBuildMessageBase;
import net.i2p.router.peermanager.TunnelHistory;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

/**
 * <p>Decrypt the layers of a tunnel build reply message, determining whether the individual
 * hops agreed to participate in the tunnel, or if not, why not.
 *
 * @since 0.9.51 moved to {@code tunnel.pool} package
 */
class BuildReplyHandler {

    /** <p>The context handling the reply. */
    private final I2PAppContext ctx;
    /** <p>Logger for this class. */
    private final Log log;

    /** <p>Cached result for a failed build. */
    private static final Result RESULT_NG = new Result(-1, null);
    /** <p>Cached result for a successful build. */
    private static final Result RESULT_OK = new Result(0, null);
    /** <p>Cached result for a build rejected for bandwidth. */
    private static final Result RESULT_BW = new Result(TunnelHistory.TUNNEL_REJECT_BANDWIDTH, null);

    /**
     * <p>Create a new build reply handler.
     *
     * @param context the I2P app context
     * @since 0.9.8 (methods were static before)
     */
    public BuildReplyHandler(I2PAppContext context) {
        ctx = context;
        log = ctx.logManager().getLog(BuildReplyHandler.class);
    }

    /**
     * <p>This contains the result of decrypting the build request
     * or reply record, including the decrypted properties field,
     * if present.
     * <p>
     * For requests, the code is 0 if the decrypt was successful
     * or -1 if the record was not found or the decrypt failed.
     * <p>
     * For replies, the code is from the reply record, 0-255.
     * The code is usually 0 for ACCEPT or 30 for REJECT_BANDWIDTH.
     * The code is -1 if the record was not found or the decrypt failed.
     * <p>
     * The Properties is usually null, but if non-null, will contain
     * bandwidth request/reply options as specified in proposal 168,
     * or other options to be defined later.
     * <p>
     * If the code is -1, or it's a non-ECIES build record,
     * or the properties field in the record was empty,
     * the returned properties here will be null.
     *
     * @since 0.9.66
     */
    public static class Result {
        /** <p>The result code. */
        public final int code;
        /** <p>The properties, or null. */
        public final Properties props;
        /**
         * <p>Create a new Result.
         *
         * @param c 0-255 or -1
         * @param p may be null
         */
        public Result(int c, Properties p) {
            code = c; props = p;
        }
    }

    /**
     * <p>Decrypt the tunnel build reply records.  This overwrites the contents of the reply.
     * Thread safe (no state).
     * <p>
     * Note that this layer-decrypts the build records in-place.
     * Do not call this more than once for a given message.
     *
     * @param reply the tunnel build reply message
     * @param cfg the tunnel creator config
     * @param recordOrder the order of records
     * @return status for the records (in record order), or null if the replies were not valid.  Fake records
     *         always have 0 as their value. If the array is non-null, all entries in the array are non-null.
     */
    public Result[] decrypt(TunnelBuildReplyMessage reply, TunnelCreatorConfig cfg, List<Integer> recordOrder) {
        if (reply.getRecordCount() != recordOrder.size()) {
            // somebody messed with us
            log.error("Corrupted build reply -> Expected " + recordOrder.size() + " records, got " + reply.getRecordCount());
            return null;
        }
        Result rv[] = new Result[reply.getRecordCount()];
        for (int i = 0; i < rv.length; i++) {
            int hop = recordOrder.get(i).intValue();
            if (BuildMessageGenerator.isBlank(cfg, hop)) {
                // self or unused...
                if (log.shouldDebug())
                    // Named to read as benign: this hop is locally filled (self or
                    // unused), so there is nothing to decrypt and the record is
                    // accepted below as RESULT_OK. "Skipping record" read like a
                    // dropped reply and cost real investigation time.
                    log.debug(reply.getUniqueId() + ": Locally-filled record, no decrypt needed" +
                              " for record " + i + " hop " + hop +
                              " of " + cfg.toShortString());
                if (cfg.isInbound() && hop + 1 == cfg.getLength()) { // IBEP
                    byte[] h1 = new byte[Hash.HASH_LENGTH];
                    byte[] data = reply.getRecord(i).getData();
                    ctx.sha().calculateHash(data, 0, data.length, h1, 0);
                    // get stored hash put here by BuildMessageGenerator
                    Hash h2 = cfg.getBlankHash();
                    if (h2 != null && DataHelper.eq(h1, h2.getData())) {
                        rv[i] = RESULT_OK;
                    } else {
                        if (log.shouldWarn())
                            log.warn("IBEP record corrupt on " + cfg.toShortString());
                        // Caller doesn't check value for this hop so fail the whole thing
                        return null;
                    }
                } else {
                    rv[i] = RESULT_OK;
                }
            } else {
                Result res = decryptRecord(reply, cfg, i, hop);
                if (res.code == -1) {
                    if (log.shouldWarn())
                        log.warn(reply.getUniqueId() + ": Failed to decrypt record -> Pool: " + cfg.toShortString() +
                                   " * Record: " + i + " * Hop: " + hop);
                    return null;
                } else {
                    if (log.shouldDebug())
                        log.debug(reply.getUniqueId() + ": Decrypting record -> Pool: " + cfg.toShortString() +
                                   " * Record: " + i +
                                   " * Hop: " + hop + " * Code: " + res.code);
                }
                rv[i] = res;
            }
        }
        return rv;
    }

    /**
     * <p>Decrypt the record (removing the layers of reply encryption) and read out the status
     * <p>
     * Note that this layer-decrypts the build records in-place.
     * Do not call this more than once for a given message.
     * Do not call for blank hops.
     *
     * @param reply the received reply message, decrypted in place
     * @param cfg the building tunnel's config, supplying the decryption layers
     * @param recordNum index of the record to decrypt
     * @param hop the hop whose key should finish the decryption
     * @return the status 0-255, or -1 on decrypt failure
     */
    private Result decryptRecord(TunnelBuildReplyMessage reply, TunnelCreatorConfig cfg, int recordNum, int hop) {
        EncryptedBuildRecord rec = reply.getRecord(recordNum);
        int type = reply.getType();
        if (rec == null) {
            if (log.shouldWarn())
                log.warn("Missing record " + recordNum);
            return RESULT_NG;
        }
        byte[] data = rec.getData();
        int start = cfg.getLength() - 1;
        if (cfg.isInbound())
            start--; // the last hop in an inbound tunnel response doesn't actually encrypt
        int end = hop;
        boolean isEC = cfg.isEC(hop);
        // chacha decrypt after the loop
        if (isEC)
            end++;
        // do we need to adjust this for the endpoint?
        boolean isOTBRM = type == OutboundTunnelBuildReplyMessage.MESSAGE_TYPE;
        boolean isShort = isOTBRM || type == ShortTunnelBuildReplyMessage.MESSAGE_TYPE;
        if (isShort) {
            byte iv[] = new byte[12];
            for (int j = start; j >= end; j--) {
                byte[] replyKey = cfg.getChaChaReplyKey(j).getData();
                if (log.shouldDebug())
                    log.debug("Decrypting ChaCha record -> Reply: " + reply.getUniqueId() +
                              " * Tunnel: " + cfg + " * Record: " + recordNum + "/" + hop + "/" + j);
                // slot number, little endian
                iv[4] = (byte) recordNum;
                ChaCha20.encrypt(replyKey, iv, data, 0, data, 0, ShortEncryptedBuildRecord.LENGTH);
            }
        } else {
            for (int j = start; j >= end; j--) {
                SessionKey replyKey = cfg.getAESReplyKey(j);
                byte replyIV[] = cfg.getAESReplyIV(j);
                if (log.shouldDebug()) {
                    log.debug("Decrypting AES record -> Reply: " + reply.getUniqueId() +
                              " * Tunnel: " + cfg + " * Record: " + recordNum + "/" + hop + "/" + j);
                }
                ctx.aes().decrypt(data, 0, data, 0, replyKey, replyIV, 0, data.length);
            }
        }
        // ok, all of the layered encryption is stripped, so let's verify it
        // (formatted per BuildResponseRecord.create)
        int rv;
        Properties props = null;
        if (isEC) {
            // For last iteration, do ChaCha instead
            SessionKey replyKey = cfg.getChaChaReplyKey(hop);
            byte[] replyIV = cfg.getChaChaReplyAD(hop);
            if (log.shouldDebug())
                log.debug("Decrypting ChaCha / Poly record -> Reply: " + reply.getUniqueId() +
                          " * Tunnel: " + cfg + " * Record: " + recordNum + "/" + hop);
            boolean ok;
            if (isShort)
                ok = BuildResponseRecord.decrypt(rec, replyKey, replyIV, recordNum);
            else
                ok = BuildResponseRecord.decrypt(rec, replyKey, replyIV);
            if (!ok) {
                if (log.shouldDebug())
                    log.debug(reply.getUniqueId() + ": chacha reply decryption failure on " + recordNum + "/" + hop);
                return RESULT_NG;
            }
            // this handles both standard records in a build reply message and short records in a OTBRM
            rv = data[rec.length() - 17] & 0xff;

            // reply properties
            if (rv == 0) {
                // The mapping is at the beginning of the record
                // check to see if non-empty before parsing
                if (data[0] != 0 || data[1] != 0) {
                    props = new Properties();
                    try {
                        DataHelper.fromProperties(data, 0, props);
                    } catch (DataFormatException dfe) {
                        if (log.shouldWarn())
                            log.warn("Error reading properties (ReplyId " + reply.getUniqueId() + ") -> " + DataHelper.messageOf(dfe));
                        props = null;
                    }
                }
            }
        } else {
            // don't cache the result
            byte[] h = SimpleByteCache.acquire(Hash.HASH_LENGTH);
            ctx.sha().calculateHash(data, Hash.HASH_LENGTH, TunnelBuildMessageBase.RECORD_SIZE-Hash.HASH_LENGTH, h, 0);
            boolean ok = DataHelper.eq(h, 0, data, 0, Hash.HASH_LENGTH);
            if (!ok) {
                if (log.shouldWarn())
                    log.warnThrottled("build-reply-hash-mismatch",
                                      "Tunnel build reply hash check failed -> Calculated hash does not match the record" +
                                      "\n* Record: " + recordNum + '/' + hop + " (MsgID " + reply.getUniqueId() + ")" +
                                      " * Calculated: " + Base64.encode(h, 0, 6) +
                                      " * Expected: " + Base64.encode(data, 0, 6));
                SimpleByteCache.release(h);
                return RESULT_NG;
            }
            SimpleByteCache.release(h);
            rv = data[TunnelBuildMessageBase.RECORD_SIZE - 1] & 0xff;
        }
        if (log.shouldDebug())
            log.debug(reply.getUniqueId() + ": Verified: " + rv + " for record " + recordNum + "/" + hop);
        if (props == null) {
            // return cached
            if (rv == 0)
                return RESULT_OK;
            if (rv == TunnelHistory.TUNNEL_REJECT_BANDWIDTH)
                return RESULT_BW;
        }
        return new Result(rv, props);
    }
}
