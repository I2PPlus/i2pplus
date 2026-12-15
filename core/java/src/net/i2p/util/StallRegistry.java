package net.i2p.util;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.i2p.data.Hash;

/**
 * <p>Records which destinations had a streaming stall, so the router can prefer a
 * different outbound tunnel when sending to them again.
 * <p>The signal lives in core because the two layers that need it cannot see
 * each other: {@code apps/streaming} is compiled against core and
 * ministreaming only, so it cannot reference a router class, and the router
 * cannot reach into a streaming connection. Core is the one place both already
 * depend on, so the channel is this small static registry.
 * <p>Keyed by the remote destination only. The streaming layer can identify
 * its peer but not its own local destination — {@code I2PSession} does not
 * expose it and {@code I2PAppContext} has no accessor — so a local/remote pair
 * key could not be built from the streaming side. A stalled path is a property
 * of the path, not of which local client happened to use it, so the shared key
 * is also the more honest one.
 * <p>Deliberately tunnel-agnostic: the registry records that a destination
 * stalled and when; the router decides what to do, because tunnel selection is
 * a router concern.
 * <p>This is a hint, never a veto. A destination whose every tunnel is inside
 * its cooldown must still be sent to, so the registry only answers "was this
 * marked" and the caller is responsible for falling back.
 * <p>Marks are written at most once per destination per {@link
 * #DEFAULT_MARK_WINDOW_MS}. The registry is keyed by destination and one page
 * fetch opens a dozen streams, so an undamped write rate keeps the mark fresh for
 * as long as any stream is stalling and every pair to that destination rotates on
 * every cache miss.
 *
 * @since 0.9.71+
 */
public class StallRegistry {

    /**
     * <p>Upper bound on tracked destinations. Entries are tiny, but the key space
     * is every destination this router streams to, so the map is capped and
     * pruned rather than allowed to grow with that count.
     */
    private static final int MAX_ENTRIES = 4096;

    /**
     * <p>Marks older than this are dropped on the next prune. Must exceed the
     * longest cooldown a caller may ask about, or a mark still in effect would
     * be collected.
     */
    private static final long PRUNE_AGE_MS = 30 * 60 * 1000L;

    /** <p>Last stall time for each peer */
    private static final Map<Hash, Long> _stalls = new ConcurrentHashMap<>(256, 0.9f, 16);

    /**
     * <p>How long one mark stands on its own, before another stall to the same
     * destination is allowed to move it forward.
     * <p>The mark is destination-level and a browser fetches one site over a dozen
     * streams, so a destination whose paths are bad is marked once per stalled stream:
     * a live router wrote 332 marks a minute and the router rotated 122 times a minute,
     * each pair moving off its tunnel at the once-per-5s rate the mark made possible.
     * A mark written inside this window is counted as suppressed and the original
     * timestamp is kept, so the mark ages out on the schedule the first stall set and
     * one bad destination cannot hold every stream to it in a permanent rotation.
     * <p>Thirty seconds is well above the 5s a pair is left on the tunnel it was moved
     * onto, and well below the 90s a stalled stream takes to give up on a path, so a
     * stall that is genuinely still there re-marks and rotates again.
     */
    public static final long DEFAULT_MARK_WINDOW_MS = 30 * 1000L;

    /** <p>Utility class, not intended for instantiation. */
    private StallRegistry() {}

    /**
     * <p>Note that a stream to this destination stopped making progress, with the
     * default write window.
     *
     * @param remote the remote destination hash; ignored when null
     * @param now    current time in ms
     * @return true if this stall wrote the mark, false if a mark already in the write
     *         window was left in place
     * @since 0.9.71+
     */
    public static boolean markStalled(Hash remote, long now) {
        return markStalled(remote, now, DEFAULT_MARK_WINDOW_MS);
    }

    /**
     * <p>Note that a stream to this destination stopped making progress.
     *
     * @param remote    the remote destination hash; ignored when null
     * @param now       current time in ms
     * @param windowMs how far apart two marks to the same destination have to be to
     *                 both take effect; 0 lets every mark move the timestamp
     * @return true if this stall wrote the mark, false if a mark already in the write
     *         window was left in place
     * @since 0.9.72+
     */
    public static boolean markStalled(Hash remote, long now, long windowMs) {
        if (remote == null) {return false;}
        if (_stalls.size() >= MAX_ENTRIES) {prune(now);}
        long window = Math.max(windowMs, 0);
        boolean[] wrote = new boolean[1];
        _stalls.compute(remote, (k, prev) -> {
            // A mark, no mark, an expired mark or a clock that stepped backwards all
            // take the new one; only a mark still inside the window holds its ground.
            if (prev == null || now - prev >= window || now < prev) {
                wrote[0] = true;
                return now;
            }
            return prev;
        });
        return wrote[0];
    }

    /**
     * <p>Whether this destination was marked within the cooldown, meaning a
     * caller may prefer a different outbound tunnel.
     *
     * @param remote     the remote destination hash; ignored when null
     * @param now        current time in ms
     * @param cooldownMs how long a mark stays in effect; non-positive disables
     * @return true if the destination was marked and the mark is still in effect
     * @since 0.9.71+
     */
    public static boolean recentlyStalled(Hash remote, long now, long cooldownMs) {
        return stallAge(remote, now, cooldownMs) < cooldownMs;
    }

    /**
     * <p>How long ago this destination was marked, clamped to the cooldown.
     *
     * @param remote     the remote destination hash; ignored when null
     * @param now        current time in ms
     * @param cooldownMs how long a mark stays in effect; non-positive disables
     * @return elapsed ms since the mark, or {@code cooldownMs} when unmarked,
     *         disabled, or long expired — never less than the cooldown
     * @since 0.9.71+
     */
    public static long stallAge(Hash remote, long now, long cooldownMs) {
        if (remote == null || cooldownMs <= 0) {return cooldownMs;}
        Long at = _stalls.get(remote);
        if (at == null) {return cooldownMs;}
        long age = now - at;
        return (age < 0 || age >= cooldownMs) ? cooldownMs : age;
    }

    /**
     * <p>Drop marks that can no longer be in effect for any cooldown a caller may
     * use, so the map stays bounded without discarding a live signal. A
     * pathological set of marks all younger than the prune age would survive,
     * so the excess is dropped too rather than growing without bound.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    private static void prune(long now) {
        long cutoff = now - PRUNE_AGE_MS;
        _stalls.entrySet().removeIf(e -> e.getValue() < cutoff);
        while (_stalls.size() > MAX_ENTRIES) {
            Iterator<Map.Entry<Hash, Long>> it = _stalls.entrySet().iterator();
            if (!it.hasNext()) {break;}
            it.next();
            it.remove();
        }
    }

    /**
     * <p>Number of tracked destinations. For tests and diagnostics.
     *
     * @return current entry count
     * @since 0.9.71+
     */
    public static int size() {return _stalls.size();}

    /**
     * <p>Drop all marks. For tests.
     *
     * @since 0.9.71+
     */
    public static void clear() {_stalls.clear();}
}
