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
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.i2np.GarlicClove;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.util.Log;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>Handles the reception and decryption of GarlicMessages. Decrypts the garlic message using
 * the appropriate keys, validates each garlic clove, and passes valid cloves to the configured
 * {@link CloveReceiver} for dispatch.
 * <p>
 * This class supports decryption keys of various types including ElGamal, ECIES, and PQ keys,
 * and performs key selection based on availability.
 * <p>
 * The receiver can be configured to target a specific client destination, allowing session-key
 * and tunnel settings to be applied accordingly.
 */
public class GarlicMessageReceiver {
    /** <p>The router receiving the message. */
    private final RouterContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Where the opened cloves are handed on. */
    private final CloveReceiver _receiver;
    /** <p>The client the message is for. */
    private final Hash _clientDestination;

    /**
     * <p>Decrypt failures since the last summary, reset when the summary is logged,
     * so the summary counts one window instead of a total that is only
     * meaningful next to the previous summary. Individual failures are logged
     * at DEBUG.
     *
     * @since 0.9.71+
     */
    private static final AtomicInteger _decryptFailCount = new AtomicInteger();
    /** <p>Start of the current summary window, set when the first receiver is built. */
    private static final AtomicLong _decryptWindowStart = new AtomicLong();
    /**
     * <p>Milliseconds between summary warnings. Time-based, not count-based: the
     * failure rate on a loaded router runs at tens per second, so a count-based
     * throttle emits a line every few seconds no matter how it is tuned.
     */
    private static final long FAIL_WARN_MS = 10 * 60 * 1000L;

    /**
     * <p>Interface for handling decrypted garlic cloves. Implementations should process or dispatch
     * the cloves as needed.
     */
    public interface CloveReceiver {
        /**
         * <p>Handles a decrypted garlic clove.
         *
         * @param instructions Delivery instructions associated with the clove.
         * @param data         The I2NPMessage data carried by the clove.
         */
        void handleClove(DeliveryInstructions instructions, I2NPMessage data);

        /**
         * <p>Handles a decrypted garlic clove found at a given nesting level.
         * <p>
         * A clove may itself carry a garlic message, and whoever opens it hands it
         * back to the code that opened the outer one, so the nesting depth is set
         * by the remote peer that built the message, not by us. An implementation
         * that hands a garlic clove back to a receiver uses this level to stop
         * the recursion. The default ignores the level.
         *
         * @param instructions Delivery instructions associated with the clove.
         * @param data         The I2NPMessage data carried by the clove.
         * @param depth        how many garlic messages enclose this clove, zero
         *                     for the cloves of the outermost message
         * @since 0.9.72+
         */
        default void handleClove(DeliveryInstructions instructions, I2NPMessage data, int depth) {
            handleClove(instructions, data);
        }
    }

    /**
     * <p>Garlic message receiver that does not target a specific client destination.
     *
     * @param context  The router context containing necessary services.
     * @param receiver The non-null CloveReceiver to handle valid cloves.
     */
    public GarlicMessageReceiver(final RouterContext context, final CloveReceiver receiver) {
        this(context, receiver, null);
    }

    /**
     * <p>Garlic message receiver targeting a specific client destination.
     *
     * @param context           The router context containing necessary services.
     * @param receiver          The non-null CloveReceiver to handle valid cloves.
     * @param clientDestination The client destination hash this receiver targets, or null to target self.
     */
    public GarlicMessageReceiver(final RouterContext context, final CloveReceiver receiver, final Hash clientDestination) {
        _context = context;
        _log = context.logManager().getLog(GarlicMessageReceiver.class);
        _clientDestination = clientDestination;
        _receiver = receiver;
        // Start the first summary window when the first receiver is built, so the
        // first summary reports a real window length instead of the epoch.
        _decryptWindowStart.compareAndSet(0L, context.clock().now());
    }

    /**
     * <p>Processes a received GarlicMessage by attempting to decrypt it with the appropriate keys.
     * Valid cloves are passed to the configured CloveReceiver. If decryption fails, statistics and
     * message history are updated accordingly.
     *
     * @param message The incoming GarlicMessage to be processed.
     */
    public void receive(final GarlicMessage message) {
        receive(message, 0);
    }

    /**
     * <p>Processes a received GarlicMessage found at a given nesting level.
     * <p>
     * The level is handed to the CloveReceiver with every clove, so a receiver
     * that opens a clove carrying another garlic message knows how deep it is and
     * can stop going deeper. A peer builds the nesting, and against the 16 KB a
     * tunnel delivers it can build on the order of 140 levels of it.
     *
     * @param message The incoming GarlicMessage to be processed.
     * @param depth   how many garlic messages already enclose this one, zero for
     *                the message that arrived down the tunnel
     * @since 0.9.72+
     */
    public void receive(final GarlicMessage message, int depth) {
        PrivateKey decryptionKey;
        PrivateKey decryptionKey2 = null;
        SessionKeyManager skm;

        final boolean debug = _log.shouldDebug();

        Hash destinationHash = null;
        TunnelPoolSettings in = null;
        TunnelPoolSettings out = null;
        String nick = "";
        String name = "";

        if (_clientDestination != null) {
            destinationHash = _clientDestination.calculateHash();
            in = _context.tunnelManager().getInboundSettings(destinationHash);
            out = _context.tunnelManager().getOutboundSettings(destinationHash);

            // Prepare logging names if debugging
            if (debug) {
                if (in != null) {
                    name = in.getDestinationNickname();
                } else if (out != null) {
                    name = out.getDestinationNickname();
                }
                nick = (name.isEmpty()) ? "[" + _clientDestination.toShortBase32() + "]" : name;
            }
        }

        // Retrieve keys and session key manager for the destination or self
        if (_clientDestination != null) {
            LeaseSetKeys keys = _context.keyManager().getKeys(_clientDestination);
            skm = _context.clientManager().getClientSessionKeyManager(_clientDestination);

            if (keys == null || skm == null) {
                if (debug) {
                    _log.debug("Not decrypting " + message + " for disconnected client " + nick);
                }
                return;
            }

            decryptionKey = keys.getDecryptionKey();
            decryptionKey2 = keys.getDecryptionKey(EncType.ECIES_X25519);
            final PrivateKey decryptionKey3 = keys.getPQDecryptionKey();

            if (decryptionKey == null && decryptionKey2 == null && decryptionKey3 == null) {
                if (debug) {
                    _log.debug("No key to decrypt for client destination " + nick);
                }
                return;
            }

            // If ElGamal key is null, swap to PQ or ECIES keys if available
            if (decryptionKey == null) {
                if (decryptionKey3 != null) {
                    decryptionKey = decryptionKey3; // PQ priority
                } else {
                    // EC only
                    decryptionKey = decryptionKey2;
                    decryptionKey2 = null;
                }
            }
        } else {
            decryptionKey = _context.keyManager().getPrivateKey();
            skm = _context.sessionKeyManager();
        }

        // Attempt to decrypt using one or two keys
        final CloveSet set;
        if (decryptionKey2 != null) {
            set = _context.garlicMessageParser().getGarlicCloves(message, decryptionKey, decryptionKey2, skm);
        } else {
            set = _context.garlicMessageParser().getGarlicCloves(message, decryptionKey, skm);
        }

        if (set != null) {
            final int cloveCount = set.getCloveCount();
            for (int i = 0; i < cloveCount; i++) {
                final GarlicClove clove = set.getClove(i);
                handleClove(clove, depth);
            }
        } else {
            if (debug) {
                final boolean isUs = _clientDestination == null ||
                        _context.routerHash().toBase32().startsWith(_clientDestination.toBase32().substring(0, 6));
                final String d = (_clientDestination != null && !isUs) ? nick : "Our Router";
                final String keysUsed = (decryptionKey2 != null) ? "both ElGamal and ECIES keys" : decryptionKey.getType().toString();
                _log.debug("Failed to decrypt " + message + " with " + keysUsed + " -> Target: " + d);
            }
            // One summary per window, counting that window only. The parenthetical
            // that used to sit here, blaming LeaseSet rotation, was contradicted by
            // the log itself: 266,301 failures over 4.75 hours with not one quiet
            // minute in 290, which is not the shape of a rotation that happens once
            // an hour per destination. The per-message detail is already in the
            // message history, recorded below for every failure.
            String summary = decryptFailure(_context.clock().now());
            if (summary != null && _log.shouldWarn()) {_log.warn(summary);}
            _context.messageHistory().messageProcessingError(message.getUniqueId(), message.getClass().getName(),
                    "Garlic could not be decrypted");
        }
    }

    /**
     * <p>Records one decrypt failure and returns the window summary once the window
     * has run out, resetting the count so each summary counts its own window.
     * Shared across receivers, since the counter is.
     *
     * @param now current timestamp in milliseconds
     * @return the summary line, or null for nothing to report
     * @since 0.9.72+
     */
    static String decryptFailure(long now) {
        _decryptFailCount.incrementAndGet();
        long start = _decryptWindowStart.get();
        if (now - start >= FAIL_WARN_MS && _decryptWindowStart.compareAndSet(start, now)) {
            int since = _decryptFailCount.getAndSet(0);
            return "Failed to decrypt " + since + " GarlicMessage" + (since == 1 ? "" : "s") +
                   " -> Dropped, the sender must resend * Window: " +
                   DataHelper.formatDuration(now - start);
        }
        return null;
    }

    /**
     * <p>Validates a GarlicClove and, if valid, passes it to the configured receiver.
     *
     * @param clove The garlic clove to validate and handle.
     * @param depth how many garlic messages enclose this clove, passed on so the
     *              receiver can bound how much deeper it will go
     */
    private void handleClove(final GarlicClove clove, int depth) {
        if (!isValid(clove)) {
            return;
        }
        _receiver.handleClove(clove.getInstructions(), clove.getData(), depth);
    }

    /**
     * <p>Checks if the given clove is valid according to expiration and message validation rules.
     * Logs debug or warning messages if invalid.
     *
     * @param clove The garlic clove to validate.
     * @return true if the clove is valid; false otherwise.
     */
    private boolean isValid(final GarlicClove clove) {
        /*
         * As of 0.9.44, the clove ID is not checked in the Bloom filter, only expiration is checked.
         * The Clove ID is just a random number and the message ID in the clove is checked in the Bloom filter,
         * which is considered sufficient.
         *
         * Checking the clove ID as well would double Bloom filter entries and increase false positives.
         *
         * For ECIES-Ratchet, the clove ID is set to the message ID after decryption since no separate field is transmitted.
         */

        final String invalidReason = _context.messageValidator().validateMessage(clove.getExpiration());
        final boolean valid = invalidReason == null;

        if (!valid) {
            // The validator's words carry the duration already, and subtracting
            // the expiry from now is arithmetic this tree bans anyway - for a
            // clove dated ahead of our clock it produced a negative duration and
            // read as "expired -5m ago".
            if (_log.shouldDebug()) {
                _log.debug("Clove rejected -> " + invalidReason + " * CloveID: " + clove.getCloveId());
            } else if (_log.shouldInfo()) {
                _log.info("Clove rejected -> " + invalidReason + " * CloveID: " + clove.getCloveId());
            }
            _context.messageHistory().messageProcessingError(clove.getCloveId(),
                    clove.getData().getClass().getSimpleName(),
                    "Clove rejected -> " + invalidReason);
        }

        return valid;
    }
}
