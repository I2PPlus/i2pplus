package net.i2p.router.peermanager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>Write profiles to disk at shutdown, read at startup.
 * The files are gzip compressed, we previously stored them
 * with a ".dat" extension instead of ".txt.gz", so it wasn't apparent.
 * Now migrated to a ".txt.gz" extension.
 */
class ProfilePersistenceHelper {
    /** <p>Logger for the profile storage. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;

    /**
     * <p>Age beyond which a peer that is also absent from the network database is
     * treated as gone, making its profile file deletable at any store size.
     * <p>Seven days. The previous logic used a 24-hour activity threshold and
     * separately deleted K/L/M/Unknown bandwidth peers regardless of age, so a peer
     * merely quiet overnight could lose its learned history. Those peers are no
     * longer written at all; this threshold now governs only what is left on disk
     * from before that. A peer that has been out of the network for a week will not
     * be selected by a RouterInfo that has since expired anyway.
     *
     * @since 0.9.71+
     */
    static final long STALE_PROFILE_AGE_MS = 7 * 24 * 60 * 60 * 1000L;

    /**
     * <p>Config property naming the base directory that peer profiles are stored under.
     */
    public static final String PROP_PEER_PROFILE_DIR = "router.profileDir";
    /**
     * <p>Default peer profile directory name, relative to the router directory.
     */
    public static final String DEFAULT_PEER_PROFILE_DIR = "peerProfiles";
    /** <p>The platform line separator. */
    private static final String NL = System.getProperty("line.separator");
    /** <p>Comment rule line of the profile file. */
    private static final String HR = "# ----------------------------------------------------------------------------------------";
    /** <p>Filename prefix of the profile files. */
    private static final String PREFIX = "profile-";
    /** <p>Filename suffix of the compressed profile files. */
    private static final String SUFFIX = ".txt.gz";
    /** <p>Filename suffix of the uncompressed profile files. */
    private static final String UNCOMPRESSED_SUFFIX = ".txt";
    /** <p>Filename suffix of the old serialized profile files. */
    private static final String OLD_SUFFIX = ".dat";
    /** <p>Shortest valid profile file name. */
    private static final int MIN_NAME_LENGTH = PREFIX.length() + 44 + OLD_SUFFIX.length();
    /** <p>Prefix of the profile subdirectory names. */
    private static final String DIR_PREFIX = "p";
    /** <p>Alphabet of the base64 hash in the file names. */
    private static final String B64 = Base64.ALPHABET_I2P;
    /**
     * <p>Profiles read back into RAM at startup - the cap the store runs under while
     * it is up, not a number of its own.
     * <p>{@link ProfileOrganizer} sizes its in-memory cap from the heap, up to
     * {@link ProfileOrganizer#ABSOLUTE_MAX_PROFILES}, and the tuner moves it inside
     * that band. A load capped at a fixed 8,000 could therefore never refill the
     * store of a router whose cap is 16,000: the restart came up at half the cap,
     * and every profile past the cap was deleted on the way in. Measured live,
     * 11,188 files on disk, 8,000 loaded, 3,188 deleted at startup, and the RAM
     * store then evicted against the same 8,000 the tuner had persisted under a
     * smaller heap.
     *
     * @return the load cap in profiles, clamped the way the running cap is clamped
     * @since 0.9.72+
     */
    int loadCap() {
        return loadCap(_context.getProperty(ProfileOrganizer.PROP_MAX_PROFILES,
                                            ProfileOrganizer.getDefaultMaxProfilesValue()));
    }

    /**
     * <p>The load cap as a pure decision, for the tests.
     *
     * @param configuredMax the configured or heap-derived profile cap in force
     * @return the number of profiles to read back, never above
     *         {@link ProfileOrganizer#ABSOLUTE_MAX_PROFILES}
     * @since 0.9.72+
     */
    static int loadCap(int configuredMax) {
        return ProfileOrganizer.clampMaxProfiles(configuredMax);
    }

    /**
     * <p>Profile files kept on disk before age alone justifies deleting one.
     * <p>{@link ProfileOrganizer#MAX_STORED_PROFILE_FILES}, the same floor the
     * organizer's own purge uses. This class used to trim against its own 8,000,
     * which is below the floor above it, so the two limits fought: the trim deleted
     * files the purge had deliberately decided to keep, and a profile evicted from
     * RAM to stay under the memory cap lost the history the floor exists to preserve.
     *
     * @return the disk floor in files
     * @since 0.9.72+
     */
    static int diskFloor() {
        return ProfileOrganizer.MAX_STORED_PROFILE_FILES;
    }

    /** <p>Directory holding the profile files. */
    private final File _profileDir;
    /** <p>Our router hash. */
    private Hash _us;

    /** <p>Last known number of profile files on disk, from the most recent load or purge. */
    private volatile int _storedProfileCount;

    /** <p>Stat name for the number of stored profiles. */
    private static final String STAT_STORED_PROFILES = "peer.storedProfileCount";

    /**
     * <p>Profiles that loaded with a first-hop RTT still inside its validity
     * window. A non-zero value here is the confirmation that a transport is
     * actually supplying latency: without one, every profile would fall into
     * {@link #STAT_LOADED_RTT_EXPIRED} or neither, and the fast tier would be
     * seeded from persisted flags alone.
     */
    private static final String STAT_LOADED_WITH_RTT = "peer.loadedWithFirstHopRtt";

    /** <p>Profiles whose stored first-hop RTT had aged past the validity window. */
    private static final String STAT_LOADED_RTT_EXPIRED = "peer.loadedFirstHopRttExpired";

    /** <p>Profiles that loaded carrying the persisted low-latency flag. */
    private static final String STAT_LOADED_LOW_LATENCY = "peer.loadedLowLatency";
    /** <p>Rate stat periods for the profile statistics. */
    private static final long[] RATES = {
        RateConstants.ONE_MINUTE,
        RateConstants.FIVE_MINUTES,
        RateConstants.TEN_MINUTES,
        RateConstants.ONE_HOUR
    };

    /**
     * <p>Record the number of profile files on disk and publish it for graphing.
     * <p>
     * Every path that recomputes the count routes through here rather than
     * assigning the field directly, so the graphed gauge cannot drift from the
     * value the store actually holds.
     *
     * @param count number of profile files currently on disk
     */
    private void setStoredProfileCount(int count) {
        _storedProfileCount = count;
    }

    /**
     * <p>Last known number of profile files on disk, from the most recent load,
     * stale-profile cleanup, or purge.
     *
     * @return the stored profile count, 0 if the store has never been scanned
     * @since 0.9.71+
     */
    public int getStoredProfileCount() {return _storedProfileCount;}

    /**
     * <p>Count the profile files on disk now and publish that number.
     * <p>The store pass writes as many profiles as the RAM cap allows and creates
     * files this class has not seen since, so the cached count goes stale exactly as
     * often as it changes. Recounting here keeps the console page and the
     * {@code peer.storedProfileCount} gauge at most one write cycle behind the
     * store, which is the 15 minutes {@code PeerManager.STORE_TIME} - the cadence
     * the files themselves move on. A directory walk of 64 subdirectories is cheap
     * next to the writes that just happened.
     *
     * @return the number of profile files on disk
     * @since 0.9.72+
     */
    public int recountStoredProfiles() {
        int count = selectFiles().size();
        setStoredProfileCount(count);
        return count;
    }

    /**
     * <p>Construct a helper that reads and writes peer profiles under the router directory.
     *
     * @param ctx the router context, whose router directory holds the profile files
     */
    public ProfilePersistenceHelper(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(ProfilePersistenceHelper.class);
_context.statManager().createRequiredRateStat(STAT_STORED_PROFILES,
                  "Stored on disk", "Peers", RATES);
          _context.statManager().createRequiredRateStat(STAT_LOADED_WITH_RTT,
                  "Profiles loaded with a usable first-hop RTT", "Peers", RATES);
          _context.statManager().createRequiredRateStat(STAT_LOADED_RTT_EXPIRED,
                  "Profiles loaded whose first-hop RTT has aged out", "Peers", RATES);
          _context.statManager().createRequiredRateStat(STAT_LOADED_LOW_LATENCY,
                  "Profiles loaded as low latency", "Peers", RATES);
        String dir = _context.getProperty(PROP_PEER_PROFILE_DIR, DEFAULT_PEER_PROFILE_DIR);
        _profileDir = new SecureDirectory(_context.getRouterDir(), dir);
        if (!_profileDir.exists()) {_profileDir.mkdirs();}
        for (int j = 0; j < B64.length(); j++) {
            File subdir = new SecureDirectory(_profileDir, DIR_PREFIX + B64.charAt(j));
            if (!subdir.exists()) {subdir.mkdir();}
        }
    }

    /**
     * <p>Store the local router identity hash for filtering out the router's own profile.
     *
     * @param routerIdentHash this router's identity hash, or null to stop filtering it out
     */
    public void setUs(Hash routerIdentHash) {_us = routerIdentHash;}

    /**
     * <p>Write the data from the profile to the file.
     * <p>A rare, benign failure mode: a concurrent purge
     * ({@link #purgeExcessProfiles}) or expiry sweep can remove the profile,
     * or its shard directory ({@code peerProfiles/pX}), between
     * {@link #pickFile} and the open. When the shard directory vanished it is
     * re-created and the write retried once so the store stays self-healing;
     * anything else is a race or a genuine store problem and is worth a WARN
     * without a stacktrace, not an ERROR.
     *
     * @param profile the profile to serialize
     * @return true if the profile was written, false if it could not be stored
     */
    public boolean writeProfile(PeerProfile profile) {
        File f = pickFile(profile);
        File parent = f.getParentFile();
        for (int attempt = 0; attempt < 2; attempt++) {
            try (OutputStream fos = new BufferedOutputStream(new GZIPOutputStream(new SecureFileOutputStream(f)))) {
                writeProfile(profile, fos, false);
                return true;
            } catch (FileNotFoundException fnfe) {
                // Deleted concurrently (or the shard dir vanished): re-create
                // the shard dir and retry once before logging.
                if (attempt == 0 && parent != null && !parent.exists() && parent.mkdirs()) {
                    continue;
                }
                if (_log.shouldWarn()) {_log.warn("Error writing profile to " + f + " (" + fnfe + ")");}
                return false;
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {_log.warn("Error writing profile to " + f + " (" + ioe + ")");}
                return false;
            }
        }
        return false;
    }

    /**
     * <p>Write the data from the profile to the stream
     * includes comments.
     *
     * @param profile the profile to serialize
     * @param out the stream to write the serialized profile to, not closed by this method
     * @throws IOException if the stream cannot be written
     */
    public void writeProfile(PeerProfile profile, OutputStream out) throws IOException {writeProfile(profile, out, true);}

    /**
     * <p>Write the data from the profile to the stream.
     *
     * @param profile the profile to serialize
     * @param out the stream to write the serialized profile to, not closed by this method
     * @param addComments add comment lines to the output
     * @throws IOException if the stream cannot be written
     * @since 0.9.41
     */
    @SuppressWarnings("deprecation")
    public void writeProfile(PeerProfile profile, OutputStream out, boolean addComments) throws IOException {
        String groups = null;
        if (!_context.profileOrganizer().isHighCapacity(profile.getPeer())) {groups = "Standard";}
        else {
            if (_context.profileOrganizer().isFast(profile.getPeer())) {groups = "Fast, High Capacity";}
            else {groups = "High Capacity";}
            if (_context.profileOrganizer().isWellIntegrated(profile.getPeer())) {groups = groups + ", Integrated";}
        }

        StringBuilder buf = new StringBuilder(512);
        RouterInfo info = _context.netDb().lookupRouterInfoLocally(profile.getPeer());
        // round up/down speed, integ, capacity
        int speed = Math.round(profile.getSpeedValue());
        int integration = Math.round(profile.getIntegrationValue());
        int capacity = Math.round(profile.getCapacityValue());
        if (addComments) {
            buf.append(HR).append(NL);
            buf.append("# Profile for peer: ").append(profile.getPeer().toBase64()).append(NL);
            if (_us != null) {buf.append("# as calculated by ").append(_us.toBase64()).append(NL);}
            buf.append(HR).append(NL).append(NL);
            // TODO: copy version, sig, caps to parent header?
            if (info != null) {
                String version = DataHelper.stripHTML(info.getVersion());
                buf.append(HR).append(NL);
                buf.append("# Router Information").append(NL);
                buf.append(HR).append(NL).append(NL);
                buf.append("# ").append("Version: ").append(version != null ? version : "unknown").append(NL);
                buf.append("# ").append("Signature: ").append(DataHelper.stripHTML(info.getIdentity().getSigningPublicKey().getType().toString())).append(NL);
                String caps = DataHelper.stripHTML(info.getCapabilities()).toUpperCase(Locale.US)
                                      .replace("XO", "X").replace("PO", "P");
                buf.append("# ").append("Capabilities: ").append(caps).append(NL);
                if (speed > 0) {buf.append("# ").append("Speed: ").append(speed).append(" B/s").append(NL);}
                if (capacity > 0) {buf.append("# ").append("Capacity: ").append(capacity).append(capacity == 1 ? " tunnel" : " tunnels").append(" per hour").append(NL);}
                if (integration > 0) {buf.append("# ").append("Integration: ").append(integration).append(integration == 1 ? " peer" : " peers").append(NL);}
                buf.append("# ").append("Groups: ").append(groups).append(NL);
            } else {buf.append("# No RouterInfo found for peer").append(NL);}
        }
        if (profile.getSpeedBonus() != 0) {
            add(buf, addComments, "speedBonus", profile.getSpeedBonus(), "Manual Speed Score adjustment: " +  profile.getSpeedBonus());
            add(buf, addComments, "speedBonusLastUpdate", profile.getSpeedBonusLastUpdate(), "Last update time for speed bonus:");
        }
        // capacityBonus is deliberately NOT persisted - see purgeCapacityBonus()
        if (profile.getIntegrationBonus() != 0) {add(buf, addComments, "integrationBonus", profile.getIntegrationBonus(), "Manual Integration Score adjustment:");}
        // Tri-state: 1 = measured low latency, 0 = measured and not, key absent =
        // never measured. The old form wrote the key only when true, which made
        // "not low" and "unmeasured" the same file, and the flag then froze at
        // whichever answer the last live measurement gave.
        Boolean lowLatency = profile.getLowLatency();
        if (lowLatency != null) {
            add(buf, addComments, "lowLatency", lowLatency.booleanValue() ? 1 : 0,
                "Low latency flag (1 measured low, 0 measured not low, absent never measured):");
        }
        if (profile.getPeerTestTimeLastUpdate() != 0) {
            // The peer-test average is written below; this is the date that makes
            // it evidence about the peer rather than a permanent verdict.
            addDate(buf, addComments, "peerTestTimeLastUpdate", profile.getPeerTestTimeLastUpdate(),
                    "Last update time for the peer test average (ms):");
        }
        if (profile.getLossySince() != 0) {
            add(buf, addComments, "lossySince", profile.getLossySince(), "Time peer was demoted for packet loss (loss probation):");
            // The probation flag and the transport report that answers it are one
            // piece of evidence: readmitting requires a report fresher than the
            // lossy window, so a flag that survives a restart without its report
            // leaves the peer in probation with nothing left to judge.
            add(buf, addComments, "lossRatioMilli", (long) (profile.getLossRatio() * 1000),
                "Packet loss ratio reported by the transport, in thousandths:");
            addDate(buf, addComments, "lossRatioLastUpdate", profile.getLossRatioLastUpdate(),
                    "When the transport last reported a loss ratio:");
        }
        addDate(buf, addComments, "firstHeardAbout", profile.getFirstHeardAbout(), "First reference to peer received:");
        addDate(buf, addComments, "lastHeardAbout", profile.getLastHeardAbout(), "Last reference to peer received:");
        if (profile.getLastHeardFrom() != 0) {addDate(buf, addComments, "lastHeardFrom", profile.getLastHeardFrom(), "Last message from peer received:");}
        if (profile.getLastSendSuccessful() != 0) {addDate(buf, addComments, "lastSentToSuccessfully", profile.getLastSendSuccessful(), "Last successful message sent to peer:");}
        if (profile.getLastSendFailed() != 0) {addDate(buf, addComments, "lastFailedSend", profile.getLastSendFailed(), "Last failed message to sent peer:");}
        int firstHopRtt = profile.getFirstHopRtt(_context.clock().now());
        if (firstHopRtt > 0) {
            add(buf, addComments, "firstHopRtt", firstHopRtt,
                "First hop RTT (ms), direct link to this peer:");
            add(buf, addComments, "firstHopRttTime", profile.getFirstHopRttTime(),
                "Last update time for first hop RTT (ms):");
        }
        if (profile.getTunnelTestTimeAverage() != 0) {
            add(buf, addComments, "tunnelTestTimeAverage", (long) profile.getTunnelTestTimeAverage(),
                "Average tunnel test time (ms, whole tunnel not one hop):" + profile.getTunnelTestTimeAverage());
            add(buf, addComments, "tunnelTestTimeAvgLastUpdate", profile.getTunnelTestTimeAvgLastUpdate(), "Last update time for tunnel test EWMA:");
        }
        if (profile.getPeerTestTimeAverage() != 0) {
            add(buf, addComments, "peerTestTimeAverage", (long) profile.getPeerTestTimeAverage(), "Peer test response time average (ms):");
        }
        if (profile.getPeakThroughputKBps() >= 1) {
            add(buf, addComments, "tunnelPeakThroughput", (long) profile.getPeakThroughputKBps(), "Tunnel Peak throughput (KB/s): " +
                profile.getPeakThroughputKBps());
        }
        if (profile.getPeakTunnelThroughputKBps() >= 1) {
            add(buf, addComments, "tunnelPeakTunnelThroughput", (long) profile.getPeakTunnelThroughputKBps(), "Tunnel Peak Tunnel throughput (KB/s): " +
                profile.getPeakTunnelThroughputKBps());
        }
        if (profile.getPeakTunnel1mThroughputKBps() >= 1) {
            add(buf, addComments, "tunnelPeakTunnel1mThroughput", (long) profile.getPeakTunnel1mThroughputKBps(), "Tunnel Peak Tunnel throughput for 1 minute (KB/s): " +
                profile.getPeakTunnel1mThroughputKBps());
            add(buf, addComments, "lastThroughputUpdate", profile.getLastThroughputUpdate(), "Last time throughput was recorded:");
            // When the peak ring was last raised. The peak is never decayed, so
            // without this date a peer that carried a full minute of traffic once
            // is a proven peer forever, and the fast tier's quality mode keys on
            // that credential.
            add(buf, addComments, "tunnelPeakTunnel1mTime", profile.getPeakTunnel1mTime(),
                "Last time the peak 1-minute tunnel throughput ring was raised:");
        }
        if (addComments) {buf.append(HR).append(NL).append(NL);}
        out.write(buf.toString().getBytes(StandardCharsets.UTF_8));

        if (profile.getIsExpanded()) { // only write out expanded data if, uh, we've got it
            profile.getTunnelHistory().store(out, addComments);
            profile.getTunnelCreateResponseTime().store(out, "tunnelCreateResponseTime", addComments);
        } else if (profile.hasTunnelHistory()) {
            // Never expanded (no tunnel create response stats) but did
            // participate in tunnel builds — persist the tunnel history anyway.
            profile.getTunnelHistory().store(out, addComments);
        }

        if (profile.getIsExpandedDB()) {
            profile.getDBHistory().store(out, addComments);
            profile.getDbIntroduction().store(out, "dbIntroduction", addComments);
            profile.getDbResponseTime().store(out, "dbResponseTime", addComments);
        }
        if (profile.getFloodfillReliability() != null &&
            profile.getFloodfillReliability() != FloodfillReliability.UNKNOWN) {
            if (addComments) {
                buf.append("# Floodfill reliability classification: ").append(profile.getFloodfillReliability().name()).append(NL);
            }
            buf.append("floodfillReliability").append('=').append(profile.getFloodfillReliability().name()).append(NL);
        }
    }

    /**
     * <p>Write a date property, with a comment if requested.
     *
     * @param buf the builder to append the line to
     * @param addComments true to append the comment line, false the property line
     * @param name the property name to write
     * @param val the timestamp in ms, 0 or less meaning never
     * @param description comment text, the rendered date is appended to it
     * @since 0.8.5
     */
    private static void addDate(StringBuilder buf, boolean addComments, String name, long val, String description) {
        if (addComments) {
            String when = val > 0 ? (new Date(val)).toString() : "Never";
            add(buf, true, name, val, description + ' ' + when);
        } else {add(buf, false, name, val, description);}
    }

    /**
     * <p>Write a profile property, with a comment if requested.
     *
     * @param buf the builder to append the line to
     * @param addComments true to append the comment line, false the property line
     * @param name the property name to write
     * @param val the numeric value to write
     * @param description comment text for the property
     * @since 0.8.5
     */
    private static void add(StringBuilder buf, boolean addComments, String name, long val, String description) {
        if (addComments) {buf.append("# ").append(description).append(NL);}
        else {buf.append(name).append('=').append(val).append(NL);}
    }

    /**
     * <p>Load all existing profiles from the profile directory, up to the cap the
     * store runs under.
     *
     * @return the profiles read, most recently modified first, capped at the load cap
     */
    public List<PeerProfile> readProfiles() {
        return readProfiles(loadCap());
    }

    /**
     * <p>Load all existing profiles, with the load cap given explicitly.
     *
     * @param cap profiles to read back; files past it stay on disk
     * @return the profiles read, most recently modified first, capped at {@code cap}
     * @since 0.9.72+
     */
    List<PeerProfile> readProfiles(int cap) {
        long start = System.currentTimeMillis();
        long down = _context.router().getEstimatedDowntime();
        long cutoff;
        if (down < 24*60*60*1000L) {
            cutoff = start - 14*24*60*60*1000;  // 14 days for low downtime (aligns with store expiry)
        } else if (down < 15*24*60*60*1000L) {
            cutoff = start - down - 14*24*60*60*1000;  // 14 days minus downtime
        } else {
            cutoff = start - 14*24*60*60*1000;  // 14 days default
        }
        List<File> files = selectFiles();
        setStoredProfileCount(files.size());

        // Determine deletion threshold
        // If under the disk floor, be conservative (3 weeks) to preserve historical
        // data; above it, use the standard cutoff (14 days).
        long deleteCutoff = (files.size() > diskFloor()) ? cutoff : (start - 21*24*60*60*1000);

        // Pre-filter stale files by file timestamp to avoid reading them
        List<File> freshFiles = new ArrayList<>(files.size());
        int staleDeleted = 0;
        for (File f : files) {
            if (f.lastModified() >= deleteCutoff) {
                freshFiles.add(f);
            } else {
                f.delete();
                staleDeleted++;
            }
        }
        if (staleDeleted > 0 && _log.shouldInfo()) {
            _log.info("Deleted " + staleDeleted + " stale profile files by timestamp");
        }
        // The age pass above removed files, so the cached count is refreshed here
        // rather than left at the pre-pass number.
        setStoredProfileCount(freshFiles.size());

        // Sort profiles by modification time (most recent first) to prioritize active peers
        Collections.sort(freshFiles, (f1, f2) -> Long.compare(f2.lastModified(), f1.lastModified()));

        List<PeerProfile> profiles = new ArrayList<>(Math.min(cap, freshFiles.size()));
          int count = 0;
          // Files past the load cap, counted so the load row can say so.
          int beyondCap = 0;
          // Latency load audit. Without a transport that reports a measured
          // round trip, firstHopRtt is absent from every stored profile and the
          // split below reads zero/zero, which is indistinguishable from a load
          // that worked. Recording it makes the signal observable: a healthy
          // load puts peers in the first bucket, an expired one in the second.
          int withRtt = 0, rttExpired = 0, lowLatency = 0;
          long now = _context.clock().now();
          for (File f : freshFiles) {
              if (count >= cap) {
                  // The files past the RAM cap stay on disk. The cap bounds what is
                  // held in memory, and the organizer evicts back to it as peers come
                  // and go; deleting the file here discarded the history of a peer
                  // that was merely not among the most recently written, so the next
                  // restart could not read it back, and a router whose cap had grown
                  // with its heap came up at the old smaller number every time.
                  // freshFiles is sorted most recently modified first, so what is
                  // skipped is the oldest-written tail, and the purge job is the one
                  // path allowed to delete it - by staleness, not by count.
                  beyondCap = freshFiles.size() - count;
                  break;
              }
              PeerProfile profile = readProfile(f, cutoff);
              if (profile != null) {
                  if (profile.getFirstHopRtt(now) > 0) {
                      withRtt++;
                  } else if (profile.getFirstHopRttTime() > 0) {
                      // A timestamp without a usable reading means the value
                      // aged out past the validity window, not that it was
                      // never measured.
                      rttExpired++;
                  }
                  if (profile.isLowLatency()) {lowLatency++;}
                  profiles.add(profile);
                  count++;
              }
          }
          StatManager sm = _context.statManager();
          sm.addRateData(STAT_LOADED_WITH_RTT, withRtt, 60L * 1000);
          sm.addRateData(STAT_LOADED_RTT_EXPIRED, rttExpired, 60L * 1000);
          sm.addRateData(STAT_LOADED_LOW_LATENCY, lowLatency, 60L * 1000);
          if (_log.shouldInfo() && (withRtt + rttExpired) > 0) {
              _log.info("Loaded latency: " + withRtt + " profiles with a current first-hop RTT -> Expired: " +
                        rttExpired + "\n* Low-latency flagged: " + lowLatency);
          }

        long duration = System.currentTimeMillis() - start;
        if (_log.shouldInfo()) {
            _log.info("Loaded " + count + " peer profiles in " + duration + "ms" +
                      (beyondCap > 0 ? " -> Past the load cap, kept on disk: " + beyondCap : ""));
        }
        return profiles;
    }

    /** <p>Filter selecting the profile files. */
    private static class ProfileFilter implements FilenameFilter {
        /**
         * <p>Filter accepting filenames that match the profile naming pattern.
         */
        private ProfileFilter() {}

        /**
         * <p>Whether the filename matches the profile naming pattern.
         */
        @Override
        public boolean accept(File dir, String filename) {
            return (filename.startsWith(PREFIX) &&
                    filename.length() >= MIN_NAME_LENGTH &&
                    (filename.endsWith(SUFFIX) || filename.endsWith(OLD_SUFFIX) || filename.endsWith(UNCOMPRESSED_SUFFIX)));
        }
    }

    /**
     * <p>Picks the profile files to load, newest first.
     *
     * @return the files selected
     */
    private List<File> selectFiles() {
        FilenameFilter filter = new ProfileFilter();
        File[] files = _profileDir.listFiles(filter);
        if (files != null && files.length > 0) {migrate(files);}
        List<File> rv = new ArrayList<>(1024);
        for (int j = 0; j < B64.length(); j++) {
            File subdir = new File(_profileDir, DIR_PREFIX + B64.charAt(j));
            files = subdir.listFiles(filter);
            if (files == null) {continue;}
            for (int i = 0; i < files.length; i++) {rv.add(files[i]);}
        }
        return rv;
    }

    /**
     * <p>Migrate from one-level to two-level directory structure.
     *
     * @param files the flat profile files to move into the two-level structure
     * @since 0.9.4
     */
    private void migrate(File[] files) { // NOSONAR S3012: called from selectFiles()
        for (int i = 0; i < files.length; i++) {
            File from = files[i];
            if (!from.isFile()) {continue;}
            File dir = new File(_profileDir, DIR_PREFIX + from.getName().charAt(PREFIX.length()));
            File to = new File(dir, from.getName());
            FileUtil.rename(from, to);
        }
    }

    /**
     * <p>Delete profile files with timestamps older than 'age' ago.
     * <p>Only a store above {@link #diskFloor()} is trimmed this way: below the
     * floor, age alone is not a reason to throw away peer history, and the purge
     * job is the path that deletes a genuinely stale peer at any store size.
     *
     * @param age how far back in milliseconds a profile must predate to be deleted
     * @return the number of profile files removed
     * @since 0.9.28
     */
    public int deleteOldProfiles(long age) {
        long cutoff = System.currentTimeMillis() - age;
        List<File> files = selectFiles();
        int floor = diskFloor();
        int i = 0;
        if (files.size() > floor) {
            for (File f : files) {
                if (!f.isFile()) {continue;}
                if (f.lastModified() < cutoff) {
                    i++;
                    f.delete();
                }
            }
        }
        if (_log.shouldWarn() && i > 0) {
            _log.warn("Deleted stale peer profiles -> Past the retention age" +
                      "\n* Deleted: " + i + " files * Stored: " + (files.size() - i) +
                      " files * Floor: " + floor + " files");
        }
        setStoredProfileCount(files.size() - i);
        return i;
    }

    /**
     * <p>Read and parse a single stored profile.
     *
     * @param file the profile file to read
     * @param cutoff delete and return null if older than this (absolute time)
     * @return the parsed profile, or null if the file was deleted as stale or malformed
     */
    @SuppressWarnings("deprecation")
    public PeerProfile readProfile(File file, long cutoff) {
        if (file.lastModified() < cutoff) {
            file.delete();
            return null;
        }
        Hash peer = getHash(file.getName());
        try {
            if (peer == null) {
                if (_log.shouldError()) {_log.error("Peer profile " + file.getName() + " is not a valid hash -> File deleted");}
                file.delete();
                return null;
            }

            PeerProfile profile = new PeerProfile(_context, peer);
            Properties props = new Properties();
            loadProps(props, file);
            long lastSentToSuccessfully = getLong(props, "lastSentToSuccessfully");
            long lastHeardFrom = getLong(props, "lastHeardFrom");
            long lastHeardAbout = getLong(props, "lastHeardAbout");
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
            String caps = "";

            if (info != null) {caps = DataHelper.stripHTML(info.getCapabilities());}
            // No RouterInfo is not a reason to destroy the file. A peer drops out of the
            // network database routinely and for a long time: its RouterInfo expires,
            // it is offline, or the netdb has not repopulated it yet. Deleting here meant
            // a peer's entire learned history - capacity, latency, acceptance history -
            // was destroyed the first time it was missing, and silently, since this branch
            // logged at DEBUG. The file is kept; whether the profile is used is decided by
            // ProfileOrganizer.isExcludedFromProfiling(), which already declines to profile
            // a peer with no RouterInfo. Retention is decided below, by recorded activity.
            else {
                // Hand the peer to the caller so the RouterInfo can be requested again.
                // The profile is kept and is not used until it arrives, so this is what
                // makes keeping the file worth anything.
                if (_missingRouterInfo != null) {_missingRouterInfo.add(peer);}
                if (_log.shouldDebug()) {
                    _log.debug("Keeping profile without RouterInfo, requesting it: " + file.getName());
                }
            }

            if (lastSentToSuccessfully <= cutoff && lastHeardFrom <= cutoff && lastHeardAbout <= cutoff) {
                if (_log.shouldDebug()) {_log.debug("Deleting stale profile: " + file.getName());}
                file.delete();
                return null;
            }

            if (file.getName().endsWith(OLD_SUFFIX)) {
                // migrate to new file name, ignore failure
                String newName = file.getAbsolutePath();
                newName = newName.substring(0, newName.length() - OLD_SUFFIX.length()) + SUFFIX;
                boolean success = file.renameTo(new File(newName));
                if (!success) {file.delete();} // new file exists and on Windows?
            }

            purgeCapacityBonus(props);
            profile.setIntegrationBonus((int) getLong(props, "integrationBonus"));
            profile.setSpeedBonus((int) getLong(props, "speedBonus"));
            profile.setSpeedBonusLastUpdate(getLong(props, "speedBonusLastUpdate"));
            // Tri-state restore: the key is written as 1 for measured-low and 0
            // for measured-not-low, and is absent when the peer was never
            // measured. An old profile file, which only ever wrote the key for
            // true, restores to "never measured" — the honest reading of a file
            // that recorded no negative answer.
            String lowLatencyProp = props.getProperty("lowLatency");
            if (lowLatencyProp != null) {
                profile.setLowLatencyState(Boolean.valueOf(getLong(props, "lowLatency") > 0));
            } else {
                profile.setLowLatencyState(null);
            }
            profile.setLossySince(getLong(props, "lossySince"));
            // Restore the transport report alongside the probation flag. Written as
            // thousandths so a ratio below 1% survives the integer property format.
            float lossRatio = getLong(props, "lossRatioMilli") / 1000f;
            if (lossRatio > 0) {profile.setLossRatio(lossRatio, getLong(props, "lossRatioLastUpdate"));}

            long fh = getLong(props, "firstHeardAbout");
            if (fh <= 0) {fh = file.lastModified();}
            profile.setFirstHeardAbout(fh);
            long lh = getLong(props, "lastHeardAbout");
            if (lh <= 0) {lh = fh;}
            profile.setLastHeardAbout(lh);
            profile.setLastSendSuccessful(getLong(props, "lastSentToSuccessfully"));
            profile.setLastSendFailed(getLong(props, "lastFailedSend"));
            profile.setLastHeardFrom(getLong(props, "lastHeardFrom"));

            long firstHopRtt = getLong(props, "firstHopRtt");
            if (firstHopRtt > 0) {
                profile.setFirstHopRtt((int) firstHopRtt, getLong(props, "firstHopRttTime"));
            }
            profile.setTunnelTestTimeAverage(getFloat(props, "tunnelTestTimeAverage"));
            profile.setTunnelTestTimeAvgLastUpdate(getLong(props, "tunnelTestTimeAvgLastUpdate"));
            profile.setPeerTestTimeAverage(getFloat(props, "peerTestTimeAverage"));
            profile.setPeerTestTimeLastUpdate(getLong(props, "peerTestTimeLastUpdate"));

            profile.setPeakThroughputKBps(getFloat(props, "tunnelPeakThroughput"));
            profile.setPeakTunnelThroughputKBps(getFloat(props, "tunnelPeakTunnelThroughput"));
            profile.setPeakTunnel1mThroughputKBps(getFloat(props, "tunnelPeakTunnel1mThroughput"));
            // The peak ring is never decayed, so this date is the only thing that
            // keeps a proven-throughput credential from lasting forever. A file
            // from before it was written restores to "no date", which
            // hasProvenThroughput() reads as not proven.
            profile.setPeakTunnel1mTime(getLong(props, "tunnelPeakTunnel1mTime"));
            profile.setLastThroughputUpdate(getLong(props, "lastThroughputUpdate"));
            profile.getTunnelHistory().load(props);

            // In the interest of keeping the in-memory profiles small, don't load the
            // DB info at all unless there is something interesting there (i.e.
            // floodfills). The keys are read through DBHistory's own prefix because they
            // are the only thing that decides whether any of the NetDb history is loaded
            // at all - when the writer and the reader disagreed about the key names, this
            // gate saw four zeros and dropped the block, the two rates, the introduction
            // times and the response times with it.
            if (hasDBHistory(props)) {
                profile.expandDBProfile();
                profile.getDBHistory().load(props);
                profile.getDbIntroduction().load(props, "dbIntroduction", true);
                profile.getDbResponseTime().load(props, "dbResponseTime", true);
            }

            if (!caps.isEmpty() && !caps.contains("K") && !caps.contains("L") && !caps.contains("M") && !caps.contains("U")) {
                RateStat rts = profile.getTunnelCreateResponseTime();
                if (rts != null) {rts.load(props, "tunnelCreateResponseTime", true);}
            }

            String relStr = props.getProperty("floodfillReliability");
            if (relStr != null) {
                try {
                    profile.setFloodfillReliability(FloodfillReliability.valueOf(relStr));
                } catch (IllegalArgumentException e) {
                    if (_log.shouldWarn()) _log.warn("Invalid floodfill reliability -> Keeping the default" +
                                                     " * Stored: " + relStr);
                }
            }

            if (_log.shouldDebug()) {
                _log.debug("Loaded profile for [" + peer.toShortBase64() + "] from " + file.getName());
            }

            fixupFirstHeardAbout(profile);
            return profile;
        } catch (Exception e) {
            if (_log.shouldWarn()) {_log.warn("Reading peer profile failed -> Deleting file" +
                                  " * File: " + file.getAbsolutePath() + Log.errorWords(e));}
            file.delete();
            return null;
        }
    }

    /**
     * <p>Does this stored profile carry any NetDb history to load?
     * <p>Any key of the block counts, not just the four timestamps. A peer whose only
     * NetDb record is the stores it pushed at us carries the counters and a rate block and
     * no timestamp at all - unpromptedDbStore() stamps nothing - and 26 of the 573
     * profiles written after the 2026-12-16 restart were exactly that, so their counters,
     * both rates, the introduction times and the response times were read at startup and
     * thrown away. The introduction and response-time blocks are named here too: they are
     * loaded inside the same gate, and a profile carrying only one of them was dropped as
     * well.
     *
     * @param props the properties read from a profile file, non-null
     * @return true if the file carries a NetDb history, rate or introduction key
     * @since 0.9.72+
     */
    static boolean hasDBHistory(Properties props) {
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith(DBHistory.PROP_PREFIX) || name.startsWith("dbIntroduction") ||
                name.startsWith("dbResponseTime")) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>First heard about wasn't always set correctly before,
     * set it to the minimum of all recorded timestamps.
     *
     * @param p the profile whose firstHeardAbout is corrected in place
     * @since 0.9.24
     */
    private void fixupFirstHeardAbout(PeerProfile p) {
        long min = Long.MAX_VALUE;
        long t = p.getLastHeardAbout();
        if (t > 0 && t < min) min = t;
        t = p.getLastSendSuccessful();
        if (t > 0 && t < min) min = t;
        t = p.getLastSendFailed();
        if (t > 0 && t < min) min = t;
        t = p.getLastHeardFrom();
        if (t > 0 && t < min) min = t;
        TunnelHistory th = p.getTunnelHistory();
        if (th != null) {
            t = th.getLastAgreedTo();
            if (t > 0 && t < min) min = t;
            t = th.getLastRejectedCritical();
            if (t > 0 && t < min) min = t;
            t = th.getLastRejectedBandwidth();
            if (t > 0 && t < min) min = t;
            t = th.getLastRejectedTransient();
            if (t > 0 && t < min) min = t;
            t = th.getLastRejectedProbabalistic();
            if (t > 0 && t < min) min = t;
            t = th.getLastFailed();
            if (t > 0 && t < min) min = t;
        }
        long fha = p.getFirstHeardAbout();
        if (min > 0 && min < Long.MAX_VALUE && (fha <= 0 || min < fha)) {
            p.setFirstHeardAbout(min);
            if (_log.shouldDebug())
                _log.debug("Fixed the first heard-about time for [" + p.getPeer().toShortBase64() +
                           "] -> Set to " + DataHelper.formatTime(min));
        }
    }

    /**
     * <p>Drop the capacity-bonus keys from a loaded profile's properties.
     * A capacity bonus is a live, manual nudge set on the configpeers page;
     * it must not survive a restart, and old profile files could carry one
     * with no expiry timestamp, which the 4-hour decay would then treat as
     * valid forever. Removing the keys here also clears them from disk on
     * the next save.
     *
     * @param props the parsed profile properties, modified in place
     */
    static void purgeCapacityBonus(Properties props) {
        props.remove("capacityBonus");
        props.remove("capacityBonusLastUpdate");
    }

    /**
     * <p>Parse a long value from the properties, or 0 if missing or invalid.
     *
     * @param props the parsed profile properties
     * @param key the property name to read
     * @return the long value or 0
     */
    static long getLong(Properties props, String key) {
        String val = props.getProperty(key);
        if (val != null) {
            try {
                return Long.parseLong(val);
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return 0;
    }

    /**
     * <p>Reads a float property with a default of zero.
     *
     * @param props the properties read
     * @param key the property name
     * @return the value, zero if unparseable
     */
    private static final float getFloat(Properties props, String key) {
        String val = props.getProperty(key);
        if (val != null) {
            try {
                return Float.parseFloat(val);
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return 0.0f;
    }

    /**
     * <p>Loads one profile file's properties.
     *
     * @param props the properties to fill
     * @param file the file to read
     * @throws IOException if the file cannot be read
     */
    private void loadProps(Properties props, File file) throws IOException {
        try (InputStream fin = new BufferedInputStream(new FileInputStream(file), 1)) {
            fin.mark(1);
            int c = fin.read();
            fin.reset();
            if (c == '#') {
                // uncompressed
                if (_log.shouldDebug())
                    _log.debug("Loading " + file.getName());
                DataHelper.loadProps(props, fin);
            } else {
                // compressed (or corrupt...)
                if (_log.shouldDebug())
                    _log.debug("Loading " + file.getName());
                DataHelper.loadProps(props, new GZIPInputStream(fin));
            }
        }
    }

    /**
     * <p>Peers whose profile was loaded while the netdb held no RouterInfo, collected
     * during {@link #readProfiles}.
     * <p>These profiles are kept on disk but inert until the RouterInfo is fetched
     * again, so the caller needs the list to go and request it. Empty when no
     * collection has been supplied.
     *
     * @since 0.9.72+
     */
    private Set<Hash> _missingRouterInfo;

    /**
     * <p>Supply the set to collect peers-without-RouterInfo into.
     *
     * @param missingRouterInfo the set to fill during {@link #readProfiles},
     * or null to collect nothing
     * @since 0.9.72+
     */
    void setMissingRouterInfoSink(Set<Hash> missingRouterInfo) { _missingRouterInfo = missingRouterInfo; }

    /**
     * <p>Extracts the router hash from a profile file name.
     *
     * @param name the file name
     * @return the hash, null if the name is malformed
     */
    private Hash getHash(String name) {
        if (name.length() < PREFIX.length() + 44)
            return null;
        String key = name.substring(PREFIX.length());
        key = key.substring(0, 44);
        try {
            byte[] b = Base64.decode(key);
            if (b == null)
                return null;
            return Hash.create(b);
        } catch (RuntimeException dfe) {
            if (_log.shouldWarn())
                _log.warn("Parsing hash out of profile file name failed -> Ignoring file" +
                          " * Name: " + key + Log.errorWords(dfe));
            return null;
        }
    }

    /**
     * <p>Chooses the profile file for a peer.
     *
     * @param profile the profile to name
     * @return the file to use
     */
    private File pickFile(PeerProfile profile) {
        String hash = profile.getPeer().toBase64();
        File dir = new File(_profileDir, DIR_PREFIX + hash.charAt(0));
        return new File(dir, PREFIX + hash + SUFFIX);
    }

    /**
     * <p>Is a profile file genuinely stale, and therefore deletable whatever the
     * store size?
     * <p>Both conditions are required. Absence from the network database alone
     * means the RouterInfo expired, which happens routinely while a peer is
     * offline for an hour; inactivity alone means the peer has not been heard
     * from recently, which is equally routine. Only the conjunction identifies a
     * profile whose peer has been gone long enough that its learned history is
     * worth nothing.
     * <p>Pure decision, safe for unit tests.
     *
     * @param absentFromNetDb true if no usable RouterInfo is held for the peer
     * @param lastActivity newest of last-sent-successfully, last-heard-from and
     *                     last-heard-about, or 0 if the profile records none
     * @param now current time in ms
     * @param staleAge age beyond which an absent peer is treated as gone, in ms
     * @return true if the file may be deleted regardless of store size
     * @since 0.9.71+
     */
    static boolean isGenuinelyStale(boolean absentFromNetDb, long lastActivity,
                                    long now, long staleAge) {
        if (!absentFromNetDb) {return false;}
        // A profile recording no activity at all is the oldest possible state and
        // is treated as long-stale, matching the RAM-side isStaleAbsentPeer().
        if (lastActivity <= 0) {return true;}
        return now - lastActivity > staleAge;
    }

    /**
     * <p>How many surplus (non-stale) profiles to delete to bring the store back
     * to the retention floor.
     * <p>Stale profiles are deleted independently of this, so this counts only
     * the additional trimming that the store being over its floor justifies. It
     * is zero below the floor, which is what makes "never delete below the floor
     * unless genuinely stale" hold regardless of how many profiles are active.
     * <p>Pure decision, safe for unit tests.
     *
     * @param storedFiles profile files currently on disk
     * @param retentionFloor file count to keep, exclusive of stale profiles
     * @param surplusAvailable surplus profiles not already counted as stale
     * @return number of surplus files to delete, never negative and never more
     *         than {@code surplusAvailable}
     * @since 0.9.71+
     */
    static int surplusToDelete(int storedFiles, int retentionFloor, int surplusAvailable) {
        if (surplusAvailable <= 0) {return 0;}
        int over = storedFiles - retentionFloor;
        if (over <= 0) {return 0;}
        return Math.min(over, surplusAvailable);
    }

    /**
     * <p>Delete profile files that are no longer worth keeping.
     * <p>Two rules, in this order:
     * <ol>
     * <li>a profile that is {@linkplain #isGenuinelyStale genuinely stale} is
     * deleted at any store size, oldest first;
     * <li>a profile that is merely surplus is deleted only while the store is
     * above {@code retentionFloor}, least-recently-active first.
     * </ol>
     * Staleness therefore decides <em>whether</em> a file may go and the store size
     * decides only <em>how many</em>.
     * <p>Low-bandwidth peers are excluded where it belongs, on the write path in
     * {@code PeerManager.storeProfile()}, so no K/L/M/Unknown profile is created in
     * the first place. This method used to remove them instead, ahead of any age
     * check, which deleted the file of a peer heard from minutes earlier and only
     * by accident got the right answer: files already on disk from before that
     * check existed still age out here, through the stale bucket or the surplus
     * trim.
     * <p>Ordering uses the profile's own recorded activity rather than the file's
     * modification time, because profiles are rewritten whenever they are stored
     * and so carry a fresh mtime even for a peer long gone.
     *
     * @param keepPeers peers whose files must be preserved, may be null
     * @param retentionFloor file count to keep before trimming surplus
     * @since 0.9.71+
     */
    public void purgeExcessProfiles(Set<Hash> keepPeers, int retentionFloor) {
        List<File> files = selectFiles();
        int stored = files.size();
        setStoredProfileCount(stored);
        if (keepPeers == null) {return;}

        long now = _context.clock().now();
        List<FileMetadata> stale = new ArrayList<>();
        List<FileMetadata> surplus = new ArrayList<>();

        for (File f : files) {
            Hash peer = getHash(f.getName());
            if (peer == null || keepPeers.contains(peer)) {
                continue; // in memory, so still in use
            }

            long lastActivity = 0;
            boolean readable = true;
            try {
                Properties props = new Properties();
                loadProps(props, f);
                lastActivity = newestOf(getLong(props, "lastSentToSuccessfully"),
                                       getLong(props, "lastHeardFrom"),
                                       getLong(props, "lastHeardAbout"));
            } catch (IOException ioe) {
                // An unreadable profile carries no history worth keeping, but it is
                // not evidence of a stale peer either, so it stays surplus rather
                // than being deleted outright.
                readable = false;
                if (_log.shouldDebug()) {_log.debug("Failed to read profile " + f, ioe);}
            }

            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
            boolean absent = (info == null);
            if (readable && isGenuinelyStale(absent, lastActivity, now, STALE_PROFILE_AGE_MS)) {
                stale.add(new FileMetadata(f, lastActivity));
            } else {
                surplus.add(new FileMetadata(f, lastActivity));
            }
        }

        // Least recently active first in both buckets: an old peer is worth less
        // than a recent one at equal staleness.
        stale.sort(FileMetadata.BY_AGE);
        surplus.sort(FileMetadata.BY_AGE);

        int deleted = 0;
        int staleDeleted = 0;
        for (FileMetadata fm : stale) {
            if (fm.file.delete()) {deleted++; staleDeleted++;}
        }
        int trim = surplusToDelete(stored - deleted, retentionFloor, surplus.size());
        int surplusDeleted = 0;
        for (int i = 0; i < trim; i++) {
            if (surplus.get(i).file.delete()) {deleted++; surplusDeleted++;}
        }

        if (_log.shouldInfo() && deleted > 0) {
            _log.info("Purged " + deleted + " of " + stored + " profile files (" +
                      staleDeleted + " genuinely stale, " + surplusDeleted +
                      " surplus, floor " + retentionFloor + ")");
        }
        setStoredProfileCount(stored - deleted);
    }

    /**
     * <p>Newest of three timestamps, treating absent (0) as oldest.
     *
     * @param a first timestamp, 0 if unknown
     * @param b second timestamp, 0 if unknown
     * @param c third timestamp, 0 if unknown
     * @return the largest non-zero value, or 0 if all are 0
     */
    private static long newestOf(long a, long b, long c) {
        long newest = Math.max(a, Math.max(b, c));
        return newest;
    }

    /**
     * <p>A profile file considered for deletion, with the age that decides its order.
     *
     * @since 0.9.71+
     */
    private static final class FileMetadata {

        /** <p>Least recently active first. */
        static final Comparator<FileMetadata> BY_AGE =
            (a, b) -> Long.compare(a.lastActivity, b.lastActivity);

        /** <p>The profile file on disk. */
        private final File file;
        /** <p>Newest recorded activity, or 0 if the profile records none. */
        private final long lastActivity;

        /**
         * <p>Records one profile file's metadata.
         *
         * @param f the profile file
         * @param lastActivity the last activity time from the file
         */
        FileMetadata(File f, long lastActivity) {
            file = f;
            this.lastActivity = lastActivity;
        }
    }

}
