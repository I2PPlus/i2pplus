package net.i2p.router;

import net.i2p.data.DataHelper;
import net.i2p.router.util.DecayingBloomFilter;
import net.i2p.router.util.DecayingHashSet;
import net.i2p.util.Log;

/**
 * <p>Singleton to manage the logic (and historical data) to determine whether a message
 * is valid or not (meaning it isn't expired and hasn't already been received).  We'll
 * need a revamp once we start dealing with long message expirations (since it might
 * involve keeping a significant number of entries in memory), but that probably won't
 * be necessary until I2P 3.0.
 *
 */
public class MessageValidator {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The router validating messages. */
    private final RouterContext _context;
    /** <p>Recent message ids, to catch replays. */
    private DecayingBloomFilter _filter;


    /**
     * <p>Registers the duplicate and expiry rate stats the validator reports into.
     *
     * @param context the router context supplying the log, clock and stats used
     *                to validate messages
     */
    public MessageValidator(RouterContext context) {
        _log = context.logManager().getLog(MessageValidator.class);
        _context = context;
        long[] rates = new long[] { 60*1000, 60*60*1000, 24*60*60*1000 };
        context.statManager().createRateStat("router.duplicateMessageId", "Duplicate messageId received", "Router",
                                             rates);
        context.statManager().createRateStat("router.invalidMessageTime", "Message outside valid range received", "Router",
                                             rates);
    }


    /**
     * <p>Determine if this message should be accepted as valid (not expired, not a duplicate).
     *
     * @param messageId the message ID to remember as received, so a second copy
     * with the same ID is rejected as a duplicate
     * @param expiration the message expiry date in milliseconds since the epoch
     * @return reason why the message is invalid (or null if the message is valid)
     */
    public String validateMessage(long messageId, long expiration) {
        String msg = validateMessage(expiration);
        if (msg != null)
            return msg;

        boolean isDuplicate = noteReception(messageId, expiration);
        if (isDuplicate) {
            // No log line here: the caller that supplied the id reports the same
            // drop itself, naming the message class and the expiry as well -
            // InNetMessagePool for every message reaching the pool, and this is
            // the only caller passing an id. The stat keeps the count.
            _context.statManager().addRateData("router.duplicateMessageId", 1);
            return "Duplicate message";
        } else {
            return null;
        }
    }

    /**
     * <p>Only check the expiration for the message.
     *
     * @param expiration the message expiry date in milliseconds since the epoch,
     * compared against the current time with the clock fudge factor
     * @return reason why the message is invalid (or null if the message is valid)
     */
    public String validateMessage(long expiration) {
        long now = _context.clock().now();
        if (now - (Router.CLOCK_FUDGE_FACTOR * 3 / 2) >= expiration) {
            // No log line here either: both callers report the rejection they
            // were handed - the message pool names the class and the expiry, the
            // garlic receiver names the clove - and the stat keeps the count.
            _context.statManager().addRateData("router.invalidMessageTime", (now-expiration));
            return "Expired " + DataHelper.formatDuration(now - expiration) + " ago";
        } else if (now + 4*Router.CLOCK_FUDGE_FACTOR < expiration) {
            long future = expiration - now;
            // WARN and throttled, not INFO: a peer just outside this window has
            // every message it sends dropped, and on a default install the only
            // trace was a negative average on the invalidMessageTime stat. The
            // window is 4 * CLOCK_FUDGE_FACTOR, so the line names the window
            // rather than leaving the reader to halve a number and guess.
            _log.warnThrottled("msg-future-expiration",
                               "Rejecting message -> Expires too far in the future" +
                               " * Expires in: " + DataHelper.formatDuration(future) +
                               " * Window: " + DataHelper.formatDuration(4*Router.CLOCK_FUDGE_FACTOR));
            _context.statManager().addRateData("router.invalidMessageTime", -future);
            return "Expires too far in the future * Expires in: " +
                   DataHelper.formatDuration(future);
        }
        return null;
    }

    /** <p>Bits of the timestamp that form the filter's time window. */
    private static final long TIME_MASK = 0xFFFFFC00;

    /**
     * <p>Mark the message as having been received to detect duplicates.
     * Uses a decaying bloom filter to track recently received messages.
     *
     * @param messageId the unique message identifier
     * @param messageExpiration the expiration time of the message
     * @return true if we have already seen this message (duplicate), false if new
     */
    private boolean noteReception(long messageId, long messageExpiration) {
        long val = messageId;
        // tweak phe high order bits with the message expiration /seconds/
        ////val ^= (messageExpiration & TIME_MASK) << 16;
        val ^= (messageExpiration & TIME_MASK);
        return _filter.add(val);
    }

    /**
     * <p>How many duplicates this filter has reported since startup, for the caller
     * that reports the drop. A duplicate is only a finding while the filter is
     * nearly empty - a full one calls a message a duplicate without having seen
     * it - so the count travels with the drop rather than being its own entry.
     *
     * @return the running duplicate count, 0 before startup
     * @since 0.9.72+
     */
    public long getDuplicateCount() {
        return _filter != null ? _filter.getCurrentDuplicateCount() : 0;
    }

    /**
     * <p>The filter's collision probability, which qualifies every duplicate claim
     * this class makes.
     *
     * @return the false-positive rate, 0 before startup or for a filter too small
     *         to measure
     * @since 0.9.72+
     */
    public double getFalsePositiveRate() {
        return _filter != null ? _filter.getFalsePositiveRate() : 0;
    }

    /**
     * <p>Start the message validator, initializing the duplicate detection filter.
     */
    public synchronized void startup() {
        _filter = new DecayingHashSet(_context, (int)Router.CLOCK_FUDGE_FACTOR * 2, 8, "RouterMV");
    }

    /**
     * <p>Stop the message validator and clean up resources.
     */
    synchronized void shutdown() {
        _filter.stopDecaying();
    }
}
