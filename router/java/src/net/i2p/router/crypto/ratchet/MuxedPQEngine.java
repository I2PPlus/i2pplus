package net.i2p.router.crypto.ratchet;

import net.i2p.crypto.EncAlgo;
import net.i2p.crypto.EncType;
import net.i2p.data.DataFormatException;
import net.i2p.data.PrivateKey;
import net.i2p.router.RouterContext;
import net.i2p.router.message.CloveSet;
import net.i2p.util.Log;

/**
 * <p>Post-quantum hybrid decryption engine supporting both ECIES and ML-KEM with adaptive ordering.
 *
 * @since 0.9.67
 */
final class MuxedPQEngine {
    /** <p>The router context the engine runs in. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>Create the engine for the given router context.
     *
     * @param ctx the router context supplying the log manager used by this engine
     */
    public MuxedPQEngine(RouterContext ctx) {
        _context = ctx;
        _log = _context.logManager().getLog(MuxedPQEngine.class);
    }

    /**
     * <p>The row for the post-quantum stage of a hybrid new-session decrypt that
     * did not produce a session.
     * <p>The two outcomes are different findings with different throttle keys, so
     * the row names which one it reports: a message below the PQ minimum never
     * reached a decrypt at all, while one at or above it was decrypted and matched
     * neither tag table nor a new session. The wording used to report the first as
     * "Data too small, before any tag attempt", which was never true - both tag
     * lookups and the ratchet new-session attempt have already run by the time
     * this stage is reached.
     * <p>The size that was attempted goes on the failure row too. It is the one
     * measurement that separates the two ways a PQ new session fails to arrive - a
     * message too short to hold the encapsulation key, and one that held it but
     * matched no key we hold - and without it the reader cannot tell which of the
     * two the row is reporting. The minimum is left off that row: it is a constant
     * of the key type, already printed by the row that names it.
     * <p>The row that names it prints the floor inside the finding, not as a segment
     * beside it. It is one number per key type and it never varies between rows of
     * the same shape, so as a segment it bought nothing and cost a line: 23 of these
     * rows in a 24-minute window broke after the received size and spent the second
     * line on the floor plus the throttle's repeat tally, which together do not fit
     * the column once the row is written out in full.
     * <p>Each outcome is one clause after the arrow. The failure used to read "No
     * tag matched, after every attempt", a comma joining two fragments where the
     * prose should say it once, and the trailing clause went away altogether: every
     * tag table has been tried by the time the row is written, so "on any attempt"
     * restated the finding and cost the repeat tally its line.
     *
     * @param tooSmall true if the message is below the PQ new-session minimum
     * @param size the message size, in bytes
     * @param minSize the PQ new-session minimum, in bytes
     * @return the row, one line, with the sizes it reports carried in words
     * @since 0.9.72+
     */
    static String pqNewSessionRow(boolean tooSmall, int size, int minSize) {
        return tooSmall
               ? "PQ new session stage skipped -> Below the " + minSize +
                 "-byte PQ minimum * Received: " + size + " bytes"
               : "PQ new session decryption failed -> No tag matched" +
                 " * Received: " + size + " bytes";
    }

    /**
     * <p>Decrypt the message with the given private keys.
     *
     * @param data the data to decrypt
     * @param ecKey must be EC, non-null
     * @param pqKey must be PQ, non-null
     * @param keyManager the key manager
     * @return decrypted data or null on failure
     * @throws net.i2p.data.DataFormatException if the data is malformed
     */
    public CloveSet decrypt(byte[] data, PrivateKey ecKey, PrivateKey pqKey, MuxedPQSKM keyManager) throws DataFormatException {
        if (ecKey.getType() != EncType.ECIES_X25519 ||
            pqKey.getType().getBaseAlgorithm() != EncAlgo.ECIES_MLKEM) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid key types for PQ decrypt - EC: " + ecKey.getType() +
                         " PQ: " + pqKey.getType() + " Base: " + pqKey.getType().getBaseAlgorithm());
            }
            throw new IllegalArgumentException("Invalid key types - EC: " + ecKey.getType() +
                                           " PQ: " + pqKey.getType());
        }
        final boolean debug = _log.shouldDebug();
        final boolean warn = _log.shouldWarn();
        CloveSet rv = null;
        // Try in-order from fastest to slowest
        boolean preferRatchet = keyManager.preferRatchet();

        if (preferRatchet) {
            // Ratchet Tag
            rv = _context.eciesEngine().decryptFast(data, ecKey, keyManager.getECSKM());
            if (rv != null) {
                if (debug)
                    _log.debug("Ratchet tag decryption successful");
                return rv;
            }
            if (debug)
                _log.debug("Ratchet tag not found before PQ -> Attempting to use PQ tag");
        }

        // PQ Tag
        rv = _context.eciesEngine().decryptFast(data, pqKey, keyManager.getPQSKM());
        if (rv != null) {
            if (debug)
                _log.debug("PQ tag decryption successful");
            return rv;
        }
        if (debug)
            _log.debug("PQ tag not found -> Attempting fallback to ratchet tag");

        if (!preferRatchet) {
            // Ratchet Tag
            rv = _context.eciesEngine().decryptFast(data, ecKey, keyManager.getECSKM());
            if (rv != null) {
                if (debug)
                    _log.debug("Fallback to ratchet tag decryption successful");
                return rv;
            }
            if (debug)
                _log.debug("Fallback ratchet tag not found -> Attempting to create a new session");
        }

        // New Session attempts
        if (preferRatchet) {
            // Ratchet DH
            rv = _context.eciesEngine().decryptSlow(data, ecKey, keyManager.getECSKM());
            boolean ok = rv != null;
            keyManager.reportDecryptResult(true, ok);
            if (ok) {
                if (debug)
                    _log.debug("Ratchet new session decryption successful");
                return rv;
            }
            if (debug)
                _log.debug("Ratchet new session decryption failed before PQ -> Attempting PQ new session");
        }

        // PQ DH
        // The size floor for the larger New Session message is applied here, not
        // only inside ECIESAEADEngine.x_decryptSlow(). Letting the call happen and
        // reading its null was wrong twice over: the engine returns null without
        // touching the crypto, so the attempt cost nothing, and this method
        // counted it as a PQ decrypt failure anyway - so the counter could not
        // say how many PQ attempts actually ran. One comparison up front says so.
        int minSize = ECIESAEADEngine.getMinNSSize(pqKey.getType());
        boolean tooSmall = data.length < minSize;
        if (tooSmall) {
            _context.statManager().updateFrequency(ECIESAEADEngine.STAT_PQ_NS_TOO_SMALL);
        } else {
            rv = _context.eciesEngine().decryptSlow(data, pqKey, keyManager.getPQSKM());
            boolean isok = rv != null;
            keyManager.reportDecryptResult(false, isok);
            if (isok) {
                if (debug)
                    _log.debug("PQ new session decryption successful!");
                return rv;
            }
            // Counted whether or not the log level shows anything: this is the only
            // place the post-quantum half of the decrypt failures can be separated
            // from the total.
            _context.statManager().updateFrequency(ECIESAEADEngine.STAT_PQ_DECRYPT_FAILED);
        }
        if (debug || warn) {
            String line = pqNewSessionRow(tooSmall, data.length, minSize);
            if (warn) {
                // Throttled, and keyed by the condition rather than the engine: the
                // two failures have different causes, and one key collapsed both -
                // 242,385 rows with no tag matched and 9,212 too-small rows shared a
                // single row a minute. The key must not vary per occurrence (no
                // data.length in it) or the suppressor cannot collapse it.
                _log.warnThrottled(tooSmall ? "pq-ns-too-small" : "pq-ns-no-tag", line);
            } else {
                _log.debug(line);
            }
        }

        if (!preferRatchet) {
            // Ratchet DH
            rv = _context.eciesEngine().decryptSlow(data, ecKey, keyManager.getECSKM());
            boolean ok = rv != null;
            keyManager.reportDecryptResult(true, ok);
            if (!ok && debug)
                _log.debug("Fallback ratchet new session decryption failed after PQ");
        }
        return rv;
    }
}
