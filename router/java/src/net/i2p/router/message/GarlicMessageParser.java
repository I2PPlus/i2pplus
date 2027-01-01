package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.Certificate;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.i2np.GarlicClove;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.ratchet.ECIESAEADEngine;
import net.i2p.router.crypto.ratchet.MuxedPQSKM;
import net.i2p.router.crypto.ratchet.MuxedSKM;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.util.Log;
import net.i2p.util.LogSuppressor;

/**
 * <p>Read a GarlicMessage, decrypt it, and return the resulting CloveSet.
 * Thread-safe, does not contain any state.
 * Public as it's now in the RouterContext.
 */
public class GarlicMessageParser {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The router context the parser runs in. */
    private final RouterContext _context;

    /**
     * <p>Huge limit just to reduce chance of trouble. Typ. usage is 3.
     * As of 0.9.12. Was 255.
     */
    private static final int MAX_CLOVES = 32;

    /**
     * <p>Create a garlic message parser.
     *
     * @param context the router context
     */
    public GarlicMessageParser(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(GarlicMessageParser.class);
    }

    // TODO need both for muxed
    /**
     * <p>Supports ELGAMAL_2048, ECIES_X25519, and PQ.
     *
     * @param message the garlic message to decrypt
     * @param encryptionKey an ElGamal or ECIES_X25519 key
     * @param skm use tags from this session key manager
     * @return null on error
     */
    CloveSet getGarlicCloves(GarlicMessage message, PrivateKey encryptionKey, SessionKeyManager skm) {
        // TODO need both key types for muxed
        byte[] encData = message.getData();
        byte[] decrData;
        boolean debug = _log.shouldDebug();
        boolean warn = _log.shouldWarn();
        try {
            if (debug) {
                _log.debug("Decrypting with " + encryptionKey);
            }
            EncType type = encryptionKey.getType();
            if (type == EncType.ELGAMAL_2048) {
                decrData = _context.elGamalAESEngine().decrypt(encData, encryptionKey, skm);
            } else if (type == EncType.ECIES_X25519) {
                RatchetSKM rskm;
                if (skm instanceof RatchetSKM) {rskm = (RatchetSKM) skm;}
                else if (skm instanceof MuxedSKM) {rskm = ((MuxedSKM) skm).getECSKM();}
                else if (skm instanceof MuxedPQSKM) {rskm = ((MuxedPQSKM) skm).getECSKM();}
                else {
                    if (warn) {_log.warn("No SKM to decrypt ECIES");}
                    return null;
                }
                CloveSet rv = _context.eciesEngine().decrypt(encData, encryptionKey, rskm);
                if (rv != null) {
                    if (debug) {
                        _log.debug("ECIES decryption success, cloves: " + rv.getCloveCount());
                    }
                    return rv;
                } else {return null;}
            } else if (type.isPQ()) {
                RatchetSKM rskm;
                if (skm instanceof RatchetSKM) {
                    rskm = (RatchetSKM) skm;
                } else if (skm instanceof MuxedPQSKM) {
                    rskm = ((MuxedPQSKM) skm).getPQSKM();
                } else {
                    if (warn) {_log.warn("No SessionKeyManager to decrypt PQ");}
                    return null;
                }
                CloveSet rv = _context.eciesEngine().decrypt(encData, encryptionKey, rskm);
                if (rv != null) {
                    if (debug) {
                        _log.debug("PQ decryption success -> Cloves: " + rv.getCloveCount());
                    }
                    return rv;
                } else {
                    // The tag counts are the cause: they say whether the message
                    // arrived with no tags to try at all, or with tags that did not
                    // match it. The WARN row used to carry neither the counts nor any
                    // cause at all - "PQ decryption failed for MLKEM768_X25519", 17
                    // rows in a 21-minute live window, none of them actionable - and
                    // the debug row spelled its segments out with bare spaces and put
                    // a second arrow in the middle of the row.
                    // <p>
                    // Counted whether or not anything is logged: the row is throttled a
                    // thousand to one, so the log cannot show the size of this
                    // population. 385,982 of these failures in 159 minutes on a live
                    // router wrote 396 rows, and no counter held the difference. The tag
                    // reads are a session-map lookup each.
                    String cause;
                    String manager;
                    String tagDetail;
                    String destDetail;
                    String destKey;
                    if (skm instanceof MuxedPQSKM) {
                        MuxedPQSKM mpq = (MuxedPQSKM) skm;
                        // Convert PrivateKey to PublicKey for tag lookup
                        PublicKey ecPubKey = encryptionKey.toPublic();
                        int ecTags = mpq.getECSKM().getAvailableTags(ecPubKey, null);
                        int pqTags = mpq.getPQSKM().getAvailableTags(ecPubKey, null);
                        cause = pqDecryptCause(ecTags, pqTags);
                        _context.statManager().updateFrequency(pqDecryptStat(ecTags, pqTags));
                        manager = "Key manager: MuxedPQSKM";
                        tagDetail = pqTagDetail(ecTags, pqTags);
                        destDetail = pqDecryptDestSegment(mpq.getPQSKM().getDestination());
                        destKey = pqDecryptDestTag(mpq.getPQSKM().getDestination());
                    } else if (skm instanceof RatchetSKM) {
                        // Convert PrivateKey to PublicKey for tag lookup
                        PublicKey pubKey = encryptionKey.toPublic();
                        int tags = ((RatchetSKM) skm).getAvailableTags(pubKey, null);
                        cause = pqDecryptCause(tags, -1);
                        _context.statManager().updateFrequency(pqDecryptStat(tags, -1));
                        manager = "";
                        tagDetail = pqTagDetail(tags, -1);
                        destDetail = pqDecryptDestSegment(((RatchetSKM) skm).getDestination());
                        destKey = pqDecryptDestTag(((RatchetSKM) skm).getDestination());
                    } else {
                        cause = "Incompatible Session Key Manager";
                        manager = "Key manager: " + skm.getClass().getSimpleName();
                        tagDetail = "";
                        destDetail = "";
                        destKey = "";
                    }
                    if (debug || warn) {
                        String row = pqDecryptFailRow(type, cause, encData.length,
                                                      manager, tagDetail, destDetail);
                        if (debug) {
                            _log.debug(row);
                        } else {
                            // Throttled, and keyed by the destination the message was
                            // addressed to. One global key meant a minute of traffic to one
                            // service silenced every other one, and a reader could not say
                            // whether those rows were all the failures there were. The tag is
                            // stable per destination, so the suppressor holds one entry per
                            // service, not per event - and that suppressor is what bounds what
                            // the finer key costs, see PQ_DECRYPT_ROW_SUPPRESSOR.
                            _log.warnThrottled(PQ_DECRYPT_ROW_SUPPRESSOR,
                                               destKey.isEmpty() ? "pq-decrypt-fail"
                                                                 : "pq-decrypt-fail-" + destKey,
                                               row);
                        }
                    }
                    return null;
                }
            } else {
                if (warn) {_log.warn("Can't decrypt with key type " + type);}
                return null;
            }
        } catch (DataFormatException dfe) {
            if (warn) {_log.warn("Decrypting cloves failed" + Log.errorWords(dfe));}
            return null;
        }
        if (decrData == null) {
            // This is the usual error path and it's logged at WARN level in GarlicMessageReceiver
            if (debug) {
                _log.debug("Decryption of garlic message failed");
            }
            return null;
        } else {
            try {
                CloveSet rv = readCloveSet(decrData, 0);
                if (debug) {_log.debug("Got cloves: " + rv.getCloveCount());}
                return rv;
            } catch (DataFormatException dfe) {
                if (warn) {_log.warn("Unable to read CloveSet -> " + DataHelper.messageOf(dfe));}
                return null;
            }
        }
    }

    /** <p>How long one rendered line of a log row may run. */
    private static final int LOG_LINE_MAX = 100;

    /** <p>Repeats of one destination before the row is due again, a flood cap only. */
    static final int PQ_DECRYPT_ROW_BURST = 5000;

    /** <p>How long one destination's failures stay collapsed, in ms. */
    static final long PQ_DECRYPT_ROW_WINDOW_MS = 10 * 60 * 1000L;

    /**
     * <p>Collapses the failed post-quantum garlic decrypts of one destination into a tally.
     * <p>The default shape cannot pace this row. A report is due after
     * {@link LogSuppressor#DEFAULT_BURST} repeats or {@link LogSuppressor#DEFAULT_WINDOW_MS}
     * of quiet, whichever comes first, and at the measured rate the count always wins: a live
     * router wrote 482 of these rows in 3h19m and 434 of them carried the same
     * {@code (1/1000 shown)} tally, so the row rate was the event rate divided by 1000 - the
     * 775,272 failures that ran through the parser in 5h21m, 40 a second - and the window
     * never fired at all. A busier router would simply print more rows.
     * <p>The window has to be the governor once the row is keyed per destination, because the
     * cost then scales with how many destinations there are: this router holds about 16 client
     * destinations, and a 60-second window on each of them is 16 rows a minute where the whole
     * family currently costs 2.4. Ten minutes and a burst above what one destination collects
     * in that time - 2.5 a second here, 1,500 in the window - bounds the family at one row per
     * destination per window, about 1.6 a minute, and moves the volume where it belongs, into
     * the collapsed count beside it.
     *
     * @since 0.9.72+
     */
    static final LogSuppressor PQ_DECRYPT_ROW_SUPPRESSOR =
            new LogSuppressor(PQ_DECRYPT_ROW_BURST, PQ_DECRYPT_ROW_WINDOW_MS);

    /**
     * <p>Why a post-quantum garlic decrypt produced no cloves, from the tag counts the
     * key manager holds for this destination.
     * <p>The counts are the whole diagnosis: a destination with no tags at all cannot be
     * decrypted by anyone until a session is built, and one with tags in hand is a key or
     * tag mismatch. The old debug row said "Decryption failed with available tags", which
     * named the counts without saying what they meant, and the WARN row said nothing.
     *
     * @param ecTags classic tags available, 0 or more
     * @param pqTags post-quantum tags available, or -1 when the key manager has no
     *               post-quantum side to report
     * @return the cause in words, never null
     * @since 0.9.72+
     */
    static String pqDecryptCause(int ecTags, int pqTags) {
        if (pqTags < 0) {
            return ecTags == 0 ? "No session tags available" : "No tag matched the message";
        }
        if (ecTags == 0 && pqTags == 0) {return "No session tags available";}
        if (pqTags == 0) {return "No PQ session tags available";}
        if (ecTags == 0) {return "No EC session tags available";}
        return "No tag matched the message";
    }

    /**
     * <p>Which counter a pair of tag counts feeds - the same diagnosis as
     * {@link #pqDecryptCause(int, int)}, in stat-name form, so the row and the counter can
     * never disagree about which failure this was.
     * <p>The split is the one the causes already draw: a destination with no tags on one
     * side or the other has no session to decrypt with, while tags in hand on both sides and
     * no match is a session that has fallen out of step. They are counted apart because the
     * answers differ - the first is a peer we cannot reach, the second a session to reset.
     *
     * @param ecTags classic tags available, 0 or more
     * @param pqTags post-quantum tags available, or -1 when the key manager has no
     *               post-quantum side to report
     * @return the frequency stat name, never null
     * @since 0.9.72+
     */
    static String pqDecryptStat(int ecTags, int pqTags) {
        if (pqTags < 0) {
            return ecTags == 0 ? ECIESAEADEngine.STAT_PQ_GARLIC_NO_TAGS :
                                 ECIESAEADEngine.STAT_PQ_GARLIC_NO_MATCH;
        }
        return ecTags == 0 || pqTags == 0 ? ECIESAEADEngine.STAT_PQ_GARLIC_NO_TAGS :
                                            ECIESAEADEngine.STAT_PQ_GARLIC_NO_MATCH;
    }

    /**
     * <p>The tag-count segments beside that cause, keeping only the counts the cause does
     * not already state.
     * <p>The cause is derived from these same two numbers, so printing a count the cause has
     * already called zero spends a segment repeating itself: the live row read "No session
     * tags available * Tags: 0 * Destination: PQ-only", and 20 of those in eleven minutes
     * each carried one number that said nothing the arrow had not said. A non-zero count is
     * different - it is the half the cause is silent about, the tags that were available and
     * still did not match, which is what separates a destination with no session from a key
     * or tag mismatch.
     *
     * @param ecTags classic tags available, 0 or more
     * @param pqTags post-quantum tags available, or -1 when the key manager has no
     *               post-quantum side to report
     * @return the segments joined with the house separator, empty when no count is worth
     *         printing
     * @since 0.9.72+
     */
    static String pqTagDetail(int ecTags, int pqTags) {
        StringBuilder buf = new StringBuilder(40);
        // A count of zero is the cause restated; only a count above zero adds a fact.
        if (pqTags < 0) {
            if (ecTags > 0) {buf.append("Tags: ").append(ecTags);}
        } else {
            if (ecTags > 0) {buf.append("EC tags: ").append(ecTags);}
            if (pqTags > 0) {
                if (buf.length() > 0) {buf.append(" * ");}
                buf.append("PQ tags: ").append(pqTags);
            }
        }
        return buf.toString();
    }

    /**
     * <p>Which of our own destinations the message was addressed to.
     * <p>The row used to describe the session instead, in words the branch had not
     * established: {@code Our session with it: classic only} is written by the plain-ratchet
     * branch, and a plain {@link RatchetSKM} holding a post-quantum key is exactly what a
     * PQ-only destination is built with, so the row asserted the opposite of the session it was
     * holding. And 681,832 of these failures on a live router in 3h30m named nothing at all -
     * no destination, no peer - so a reader could not tell which of their services the traffic
     * was aimed at. The destination is the one value this parser holds that answers that, in
     * the 8-character base32 form the console links to the lease set page. The cause already
     * says what is missing from the session, so nothing is lost with the claim.
     *
     * @param dest our destination for this key manager, null for the router's own
     * @return the segment, empty when the decrypt was for the router itself
     * @since 0.9.72+
     */
    static String pqDecryptDestSegment(Destination dest) {
        String tag = pqDecryptDestTag(dest);
        return tag.isEmpty() ? "" : "Destination: [" + tag + "]";
    }

    /**
     * <p>The same destination as a bare tag, for a caller that needs it as part of an
     * identifier rather than as text - the throttle key for this row is keyed by destination so
     * one busy service cannot silence another one's failures.
     *
     * @param dest our destination for this key manager, null for the router's own
     * @return the 8-character base32 tag, empty when there is nothing to name
     * @since 0.9.72+
     */
    static String pqDecryptDestTag(Destination dest) {
        if (dest == null) {return "";}
        // A destination with no keys yet renders no base32 at all, and this runs on a log
        // path - a substring that overruns would replace the finding with an exception.
        String b32 = dest.toBase32();
        if (b32 == null) {return "";}
        return b32.substring(0, Math.min(8, b32.length()));
    }

    /**
     * <p>The row for a post-quantum garlic decrypt that produced no cloves.
     * <p>One arrow, one cause, and the values that support it as {@code *}-separated
     * segments. The debug row used to build itself with bare spaces between segments, put
     * a second arrow in the middle of the row, and carry the message size in parentheses;
     * the WARN row carried no cause and no value at all - 17 rows in a 21-minute window on
     * a live router, none of them actionable.
     * <p>Pure formatting - no state, safe for unit tests.
     *
     * @param type the encryption type the message was addressed to
     * @param cause the reason in words, from {@link #pqDecryptCause(int, int)}
     * @param dataSize the encrypted payload, in bytes
     * @param details each a {@code key: value} segment, empty entries skipped
     * @return the row, breaking between segments and never inside one
     * @since 0.9.72+
     */
    static String pqDecryptFailRow(EncType type, String cause, int dataSize, String... details) {
        String head = "PQ decryption failed for " + type + " -> " + cause;
        StringBuilder rv = new StringBuilder(head.length() + 64);
        rv.append(head);
        int line = head.length();
        String size = "Data size: " + dataSize + " bytes";
        for (String seg : details) {
            if (seg == null || seg.isEmpty()) {continue;}
            // The size goes last and has to fit wherever the row ends up, so it is
            // charged before the segments that may push the row onto another line.
            if (line + seg.length() + 3 + size.length() + 3 > LOG_LINE_MAX) {
                rv.append("\n* ").append(seg);
                line = seg.length() + 2;
            } else {
                rv.append(" * ").append(seg);
                line += seg.length() + 3;
            }
        }
        if (line + size.length() + 3 > LOG_LINE_MAX) {
            rv.append("\n* ").append(size);
        } else {
            rv.append(" * ").append(size);
        }
        return rv.toString();
    }

    /**
     * <p>Supports both ELGAMAL_2048 and ECIES_X25519.
     *
     * @param message the garlic message to decrypt
     * @param elgKey must be ElG OR PQ, non-null
     * @param ecKey must be EC, non-null
     * @param skm use tags from this session key manager
     * @return null on error
     * @since 0.9.44
     */
    CloveSet getGarlicCloves(GarlicMessage message, PrivateKey elgKey, PrivateKey ecKey, SessionKeyManager skm) {
        byte[] encData = message.getData();
        CloveSet rv;
        try {
            if (skm instanceof MuxedSKM) {
                MuxedSKM mskm = (MuxedSKM) skm;
                rv = _context.eciesEngine().decrypt(encData, elgKey, ecKey, mskm);
            } else if (skm instanceof MuxedPQSKM) {
                MuxedPQSKM mskm = (MuxedPQSKM) skm;
                // EC is first
                rv = _context.eciesEngine().decrypt(encData, ecKey, elgKey, mskm);
            } else if (skm instanceof RatchetSKM) {
                // unlikely, if we have two keys we should have a MuxedSKM
                RatchetSKM rskm = (RatchetSKM) skm;
                rv = _context.eciesEngine().decrypt(encData, ecKey, rskm);
            } else {
                // unlikely, if we have two keys we should have a MuxedSKM
                byte[] decrData = _context.elGamalAESEngine().decrypt(encData, elgKey, skm);
                if (decrData != null) {rv = readCloveSet(decrData, 0);}
                else {rv = null;}
            }
        } catch (DataFormatException dfe) {rv = null;}
        return rv;
    }

    /**
     * <p>ElGamal only.
     *
     * @param data the raw data to read from
     * @param offset where in data to start
     * @return non-null, throws on all errors
     * @throws DataFormatException if the data is malformed
     */
    public CloveSet readCloveSet(byte[] data, int offset) throws DataFormatException {
        try {
            int numCloves = data[offset] & 0xff;
            offset++;
            if (numCloves <= 0 || numCloves > MAX_CLOVES) {throw new DataFormatException("Bad clove count " + numCloves);}
            GarlicClove[] cloves = new GarlicClove[numCloves];
            for (int i = 0; i < numCloves; i++) {
                GarlicClove clove = new GarlicClove(_context);
                offset += clove.readBytes(data, offset);
                cloves[i] = clove;
            }
            Certificate cert = Certificate.create(data, offset);
            offset += cert.size();
            long msgId = DataHelper.fromLong(data, offset, 4);
            offset += 4;
            long expiration = DataHelper.fromLong(data, offset, 8);
            return new CloveSet(cloves, cert, msgId, expiration);
        } catch (IndexOutOfBoundsException e) {
            throw new DataFormatException("Corrupt clove set", e);
        }
    }

}
