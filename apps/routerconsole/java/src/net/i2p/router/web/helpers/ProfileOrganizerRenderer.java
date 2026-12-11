package net.i2p.router.web.helpers;

import static net.i2p.router.web.helpers.TunnelRenderer.range;

import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.Locale;
import java.util.regex.Pattern;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateStat;
import net.i2p.util.Addresses;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.networkdb.kademlia.FloodfillPeerSelector;
import net.i2p.router.networkdb.kademlia.FloodfillPeerSelector.PeerClass;
import net.i2p.router.peermanager.DBHistory;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.web.Messages;

/**
 * <p>Helper class to refactor HTML rendering from out of the ProfileOrganizer.
 */
class ProfileOrganizerRenderer {
    /** <p>Matches the parenthesized note in a WHOIS name. */
    private static final Pattern WHOIS_PAREN = Pattern.compile("\\([^)]+\\)");
    /** <p>Render rows in a single write up to this count; above it, flush every {@link #STREAM_BATCH} rows so the page paints progressively. */
    private static final int MAX_BEFORE_STREAMING = 100;
    /** <p>Rows rendered per flush when streaming a large table. */
    private static final int STREAM_BATCH = 100;
    /** <p>Length of the truncated base64 hash used as a per-row data-key in fragment mode; 16 chars = 96 bits, collision-free at 10K-20K rows. */
    private static final int KEY_LEN = 16;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The organizer holding the peer profiles. */
    private final ProfileOrganizer _organizer;
    /** <p>Emit a data-key (peer hash) per row for worker-side row diffing; fragment renders only, so full pages stay byte-for-byte identical. */
    private final boolean _fragmentKeys;

    /**
     * <p>Creates a new ProfileOrganizerRenderer.
     *
     * @param organizer the organizer holding the peer profiles and throttling data to render
     * @param context the router context supplying console translations
     */
    public ProfileOrganizerRenderer(ProfileOrganizer organizer, RouterContext context) {
        this(organizer, context, false);
    }

    /**
     * <p>Creates a new ProfileOrganizerRenderer.
     * @param organizer the organizer holding the peer profiles and throttling data to render
     * @param context the router context supplying console translations
     * @param fragmentKeys when true, rows carry a data-key attribute for the contentonly fragment mode
     */
    public ProfileOrganizerRenderer(ProfileOrganizer organizer, RouterContext context, boolean fragmentKeys) {
        _context = context;
        _organizer = organizer;
        _fragmentKeys = fragmentKeys;
    }

    /**
     * <p>Render the peer profile status table.
     *
     * @param out the writer to render to
     * @param mode 0 = all; 1 = fast; 2 = high capacity (non-fast); 3 = floodfill
     * @throws IOException if an I/O error occurs
     */
    public void renderStatusHTML(Writer out, int mode) throws IOException {
        ProfileSelection sel = loadProfiles(mode);
        if (mode == 3) {
            renderFloodfillRings(out, sel.order);
            renderFloodfill(out, sel.order);
        } else {
            renderProfileRings(out, mode, sel);
            renderPbody(out, sel);
            out.append("</div>\n");
            out.flush();
            if (mode == 0 && !_context.getBooleanProperty("routerconsole.advanced")) {renderDefinitions(out);}
        }
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode.
     * Renders nothing for ids the given mode does not own.
     *
     * @param out the writer to render to
     * @param mode 0 = all; 1 = fast; 2 = high capacity (non-fast); 3 = floodfill
     * @param id the element id
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    public void renderFragment(Writer out, int mode, String id) throws IOException {
        if (mode == 3) {
            // if/else if: only one branch runs, so the full all-peers walk and
            // TreeSet build in loadProfiles is resolved once per fragment
            if ("ffstats".equals(id)) {
                renderFloodfillRings(out, loadProfiles(mode).order);
            } else if ("floodfills".equals(id) || "ffProfiles".equals(id)) {
                renderFloodfill(out, loadProfiles(mode).order);
            }
            return;
        }
        ProfileSelection sel = loadProfiles(mode);
        if ("pbody".equals(id)) {renderPbody(out, sel);}
        else if ("profilestats".equals(id)) {renderProfileRings(out, mode, sel);}
    }

    /**
     * <p>The sorted peer set, hidden-stale count, hide window, and pre-computed
     * tier snapshots from {@link #loadProfiles(int)}.  The tier sets are local copies
     * taken under the organizer read lock once, so renderers and comparators
     * can use {@code contains()} without acquiring any locks.
     * @since 0.9.70+
     */
    private static class ProfileSelection {
        /** <p>The profiles in display order. */
        final Set<PeerProfile> order;
        /** <p>Profiles older than the display window. */
        final int older;
        /** <p>Hide window for stale profiles, 0 for none. */
        final long hideWindow;
        /** <p>Snapshot of fast-tier hashes, taken once under organizer read lock. */
        final Set<Hash> fastSet;
        /** <p>Snapshot of high-capacity-tier hashes, taken once under organizer read lock. */
        final Set<Hash> highCapSet;
        /** <p>Snapshot of well-integrated hashes, taken once under organizer read lock. */
        final Set<Hash> integratedSet;
        /**
         * <p>The profiles and sets for one page.
         *
         * @param order the profiles in display order
         * @param older the profiles older than the window
         * @param hideWindow the age beyond which profiles are hidden
         * @param fastSet the hashes of the fast peers
         * @param highCapSet the hashes of the high capacity peers
         * @param integratedSet the hashes of the integrated peers
         */
        ProfileSelection(Set<PeerProfile> order, int older, long hideWindow,
                         Set<Hash> fastSet, Set<Hash> highCapSet, Set<Hash> integratedSet) {
            this.order = order;
            this.older = older;
            this.hideWindow = hideWindow;
            this.fastSet = fastSet;
            this.highCapSet = highCapSet;
            this.integratedSet = integratedSet;
        }
    }

    /**
     * <p>Load, filter, and sort the profiles for the given mode. Modes 1 and 2
     * drop peers that do not match the tier. Mode 3 keeps all peers in binary
     * hash order. Modes 0-2 hide inactive peers not heard from within a cutoff
     * that scales with the candidate count (4h above 500, 2h above 1000, 1h
     * above 2000, 30m above 3000, 15m above 4000, 10m above 5000) to keep the
     * displayed table manageable; mode 3 has no cutoff.
     *
     * @param mode 0 = all; 1 = fast; 2 = high capacity (non-fast); 3 = floodfill
     * @return the sorted set, the hidden-stale profile count, and the hide window (zero for mode 3)
     * @since 0.9.70+
     */
    private ProfileSelection loadProfiles(int mode) {
        long now = _context.clock().now();
        // Snapshot tier membership once under a single read lock, then use local
        // contains() throughout, so the comparator and render loop take no locks.
        Set<Hash> fastSnapshot = _organizer.selectFastPeers();
        Set<Hash> hcSnapshot = _organizer.selectHighCapacityPeers();
        Set<Hash> intSnapshot = _organizer.selectWellIntegratedPeers();
        Set<PeerProfile> order = new TreeSet<>(mode == 3 ? new ProfComparator() : new ProfileComparator(fastSnapshot, hcSnapshot));
        int older = 0;
        long hideWindow = 0;
        if (mode == 1) {
            // Fast tier: show ALL fast peers, no filtering beyond profile existence
            for (Hash peer : fastSnapshot) {
                PeerProfile prof = _organizer.getProfile(peer);
                if (prof == null || _organizer.getUs().equals(peer)) {continue;}
                order.add(prof);
            }
        } else if (mode == 2) {
            // High-cap only (non-fast): peers in hc but not in fast
            for (Hash peer : hcSnapshot) {
                PeerProfile prof = _organizer.getProfile(peer);
                if (prof == null || _organizer.getUs().equals(peer)) {continue;}
                if (fastSnapshot.contains(peer)) {continue;}
                order.add(prof);
            }
        } else if (mode == 3) {
            // Floodfill: iterate all peers, no hideWindow
            Set<Hash> peers = _organizer.selectAllPeers();
            for (Hash peer : peers) {
                PeerProfile prof = _organizer.getProfile(peer);
                if (prof == null || !isValid(prof, peer, _organizer.getUs(), false)) {continue;}
                order.add(prof);
            }
        } else {
            // All peers: apply hideWindow
            Set<Hash> peers = _organizer.selectAllPeers();
            List<PeerProfile> candidates = new ArrayList<>();
            for (Hash peer : peers) {
                PeerProfile prof = _organizer.getProfile(peer);
                if (prof == null || !isValid(prof, peer, _organizer.getUs(), true)) {continue;}
                candidates.add(prof);
            }
            int size = candidates.size();
            if (size >= 5000) {
                hideWindow = 10*60*1000;
            } else if (size >= 4000) {
                hideWindow = 15*60*1000;
            } else if (size >= 3000) {
                hideWindow = 30*60*1000;
            } else if (size >= 2000) {
                hideWindow = 60*60*1000;
            } else if (size >= 1000) {
                hideWindow = 2*60*60*1000;
            } else if (size >= 500) {
                hideWindow = 4*60*60*1000;
            }
            long hideBefore = hideWindow > 0 ? now - hideWindow : Long.MIN_VALUE;
            long freshBefore = now - Math.min(60*60*1000, hideWindow);
            boolean underAttack = _organizer.isLowBuildSuccess();
            for (PeerProfile prof : candidates) {
                if (prof.getLastHeardFrom() <= hideBefore &&
                    prof.getFirstHeardAbout() < freshBefore) {
                    if (!underAttack || !fastSnapshot.contains(prof.getPeer())) {
                        older++;
                        continue;
                    }
                }
                order.add(prof);
            }
        }
        return new ProfileSelection(order, older, hideWindow, fastSnapshot, hcSnapshot, intSnapshot);
    }

    /**
     * <p>Exclude ourself and profiles never heard from. With
     * {@code requireTunnelHistory}, also exclude profiles that have never
     * participated in a tunnel build (neither agreed to nor rejected a build
     * request).
     *
     * @param prof the candidate peer's profile
     * @param peer the candidate peer's hash
     * @param us our own router hash, never valid
     * @param requireTunnelHistory true for modes 0-2, false for mode 3
     * @return true if the peer is not us and has been heard from, and when
     *         requireTunnelHistory is set also has tunnel build history
     * @since 0.9.71+
     */
    private static boolean isValid(PeerProfile prof, Hash peer, Hash us, boolean requireTunnelHistory) {
        if (!requireTunnelHistory) {
            return !us.equals(peer) && prof.getLastHeardFrom() > 0;
        }
        return !us.equals(peer) && prof.getLastHeardFrom() > 0 && prof.hasTunnelHistory();
    }

    /**
     * <p>Render the profile table body. In fragment mode only the bare
     * {@code <tbody id=pbody>} is emitted, with a data-key per row for the
     * worker-side row diff; the full page emits the wrapper table and thead
     * and stays byte-for-byte identical to previous versions.
     *
     * @param out the writer to render to
     * @param sel the selected profiles
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    private void renderPbody(Writer out, ProfileSelection sel) throws IOException {
        Set<PeerProfile> order = sel.order;
        Set<Hash> fastSet = sel.fastSet;
        Set<Hash> hcSet = sel.highCapSet;
        Set<Hash> intSet = sel.integratedSet;
        StringBuilder buf = new StringBuilder(32*1024);

        if (!_fragmentKeys) {
            buf.append("<div class=widescroll id=peerprofiles>\n<div class=wrap><table id=profilelist data-sort-direction=descending>\n")
               .append("<colgroup></colgroup><colgroup></colgroup><colgroup></colgroup><colgroup>")
               .append("</colgroup><colgroup></colgroup><colgroup></colgroup><colgroup></colgroup>")
               .append("<colgroup></colgroup><colgroup></colgroup><colgroup></colgroup>")
               .append("<thead>\n<tr>")
               .append("<th>").append(_t("Peer")).append("</th>")
               .append("<th>").append(_t("Caps")).append("</th>")
               .append("<th>").append(_t("Version")).append("</th>")
               .append("<th class=host data-sort-method=string data-sort-caseinsensitive>")
               .append(_t("Host")).append(" / ").append(_t("Domain")).append("</th>")
               .append("<th class=status data-sort-method=number>").append(_t("Status")).append("</th>")
               .append("<th class=groups>").append(_t("Groups")).append("</th>")
               .append("<th data-sort-method=number>").append(_t("Speed")).append("</th>")
               .append("<th class=latency data-sort-method=number>").append(_t("Low Latency")).append("</th>")
               .append("<th class=latency data-sort-method=number title=\"")
               .append(_t("Round trip time to this peer on the direct link, as measured by the transport"))
               .append("\">").append(_t("RTT")).append("</th>")
               .append("<th class=latency data-sort-method=number title=\"")
               .append(_t("Packets retransmitted / packets sent, as reported by the UDP transport"))
               .append("\">").append(_t("Loss")).append("</th>")
               .append("<th title=\"").append(_t("Tunnels peer has agreed to participate in"))
               .append("\" data-sort-method=number>").append(_t("Accepted")).append("</th>")
               .append("<th title=\"").append(_t("Tunnels peer has refused to participate in"))
               .append("\" data-sort-method=number>").append(_t("Rejected")).append("</th>")
               .append("<th data-sort-method=number>").append(_t("First Heard About")).append("</th>")
               .append("<th data-sort-method=number>").append(_t("Last Heard From")).append("</th>")
               .append("<th data-sort-method=none>").append(_t("View/Edit")).append("</th>")
               .append("</tr>\n</thead>\n");
        }
        buf.append("<tbody id=pbody>\n");

        boolean stream = order.size() > MAX_BEFORE_STREAMING;
        if (stream) {
            out.append(buf);
            out.flush();
            buf.setLength(0);
        }
        int rowsSinceFlush = 0;

        // Pre-compute outside loop: uptime
        long uptime = _context.router().getUptime();
        Map<String, String> hostnameCache = new HashMap<>();
        Map<String, String> domainCache = new HashMap<>();
        Map<String, String> domainFullCache = new HashMap<>();

        for (PeerProfile prof : order) {
            Hash peer = prof.getPeer();
            String peerB64 = peer.toBase64();
            int tier = 0;
            boolean isIntegrated = false;
            if (fastSet.contains(peer)) {
                tier = 1;
            } else if (hcSet.contains(peer)) {
                tier = 2;
            } else {tier = 3;}
            if (intSet.contains(peer)) {
                isIntegrated = true;
            }

            // Display filter only. This block used to collect the peers it judged
            // and demote them at the end of the render, so reading the page mutated
            // tier state: one build failure in the last hour, and every auto-refresh
            // removed a fast peer, with no refill on the fast-only path. Every
            // predicate here is applied by the reorganize's purge pass
            // (ProfileOrganizer.purgeReasonFor) on a machine cadence. Nothing in
            // this method may write to a profile, a tier, or a bonus.
            boolean isBanned = _context.banlist().isBanlisted(peer);
            boolean isUnreachable = !isBanned && _context.commSystem().wasUnreachable(peer);
            RateAverages ra = RateAverages.getTemp();
            Rate failed = prof.getTunnelHistory().getFailedRate().getRate(RateConstants.ONE_HOUR);
            long fails = failed.computeAverages(ra, false).getTotalEventCount();
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);

            // Omit the row; the peer stays where the tiers put it.
            if (isBanned || isUnreachable) {
                continue;
            } else if (info != null) {
                String caps = info.getCapabilities();
                String bwTier = info.getBandwidthTier();
                boolean nonHighBandwidth = !"X".equals(bwTier) && !"P".equals(bwTier) && !"O".equals(bwTier);
                boolean hasCongestionD = caps.indexOf(Router.CAPABILITY_CONGESTION_MODERATE) >= 0;
                boolean hasCongestionE = caps.indexOf(Router.CAPABILITY_CONGESTION_SEVERE) >= 0;
                boolean hasNoTunnels = caps.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0;
                boolean hasFirewalled = caps.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
                boolean notHighCapable = nonHighBandwidth || hasCongestionD || hasCongestionE || hasNoTunnels;
                // Non-X/P/O or D/E/G → not a tier member, so the page omits it
                if (notHighCapable) {
                    continue;
                }
                // Firewalled (U) → likewise
                if (hasFirewalled) {
                    continue;
                }
                // Failing peers in the fast tier → omit; the status column already
                // carries the "N/M Test Fails" badge for the peers that are shown
                if (fails > 0 && fastSet.contains(peer)) {
                    continue;
                }
            } else if (fails > 0 && fastSet.contains(peer)) {
                continue;
            }

            buf.append("<tr class=lazy");
            if (_fragmentKeys) {buf.append(" data-key=\"").append(peerB64, 0, KEY_LEN).append("\"");}
            buf.append("><td nowrap>");
            buf.append(_context.commSystem().renderPeerHTML(peer, false));
            buf.append("</td><td>");
            if (info != null) {buf.append(_context.commSystem().renderPeerCaps(peer, false));}
            buf.append("</td><td>");
            String v = info != null ? info.getOption("router.version") : null;
            if (v != null) {
                buf.append("<span class=version title=\"").append(_t("Show all routers with this version in the NetDb"))
                   .append("\"><a href=\"/netdb?v=").append(DataHelper.stripHTML(v)).append("\">").append(DataHelper.stripHTML(v))
                   .append("</a></span>");
            } else {buf.append("<span>&ensp;</span>");}
            buf.append("</td><td class=host>");
            String ip = (info != null) ? Addresses.toString(CommSystemFacadeImpl.getCompatibleIP(info)) : null;
            String rl = null;
            if (ip != null && uptime > 30*1000) {
                rl = hostnameCache.computeIfAbsent(ip, _context.commSystem()::getLocalHostName);
            }
            if (rl != null && rl.equals("unknown")) {rl = ip;}
            if (rl != null && !rl.equals("null") && !rl.isEmpty() && !ip.equals(rl)) {
                String whoisShort = domainCache.computeIfAbsent(rl, key -> {
                    String whois = CommSystemFacadeImpl.getDomain(key);
                    domainFullCache.put(key, whois);
                    return shortWhois(whois);
                });
                String whois = domainFullCache.get(rl);
                buf.append("<span hidden>[XHost]</span><span class=rlookup title=\"")
                   .append(DataHelper.escapeHTML(whois))
                   .append("\">").append(DataHelper.escapeHTML(whoisShort));
            } else if (ip == null || ip.isEmpty() || ip.equals("null")) {buf.append("<span>").append(_t("unknown"));}
            else {
                if (ip != null && ip.contains(":")) {buf.append("<span hidden>[IPv6]</span>");}
                buf.append("<span class=host_ipv6>").append(ip);
            }
            buf.append("</span>");
            boolean ok = !isBanned && !isUnreachable;
            long bonus = prof.getSpeedBonus();
            long capBonus = prof.getCapacityBonus();
            boolean isTesting = prof != null && prof.getLastTestStarted() > 0 &&
                                (_context.clock().now() - prof.getLastTestStarted() < 15000);
            // 3=OK, 2=most tests passing, 1=failing, 0=banned — for tablesort number sort
            int statusSort;
            if (isBanned) statusSort = 0;
            else if (!ok) statusSort = 1;
            else if (fails == 0) statusSort = 3;
            else statusSort = 2;

            // Compute fail percentage for any peer with tunnel history
            double failPercentage = 0;
            long total = 0;
            if (fails > 0) {
                Rate accepted = null;
                RateStat acceptedStat = prof.getTunnelCreateResponseTime();
                if (acceptedStat != null) {accepted = acceptedStat.getRate(RateConstants.ONE_HOUR);}
                total = fails + (accepted != null ? accepted.computeAverages(ra, false).getTotalEventCount() : 0);
                if (total > 0) {failPercentage = (double) fails / total * 100;}
            }

            buf.append("</td><td class=status data-sort=").append(statusSort).append(">");
            if (ok && fails == 0) {buf.append("<span class=\"ok").append(isTesting ? " testing" : "").append("\">").append(_t("OK")).append("</span>");}
            else if (!ok) {
                buf.append("<span class=\"notOk").append(isBanned ? " banned" : "")
                   .append(isUnreachable ? " unreachable" : "").append(isTesting ? " testing" : "");

                if (fails > 0) {
                    boolean failHigh = failPercentage >= 10.0;
                    if (failHigh) {
                        buf.append(" failing").append(failPercentage >= 50.0 ? " fiftyPercent" : "");
                    }
                    buf.append("\" title=\"");
                    long passed = total - fails;
                    buf.append(passed).append('/').append(total).append(' ').append(_t("tests passed"));
                    if (isUnreachable) buf.append(" \u2022 ").append(_t("Unreachable"));
                    if (isBanned) buf.append(" \u2022 ").append(_t("Banned"));
                    buf.append("\">");

                    if (failHigh) {
                        buf.append("\u2022 ").append(fails).append('/').append(total).append(' ').append(_t("Test Fails"));
                    }
                    if (isUnreachable) buf.append(" \u2022 ").append(_t("Unreachable"));
                    if (isBanned) buf.append(" \u2022 ").append(_t("Banned"));
                } else if (isUnreachable) {
                    buf.append("\" title=\"\u2022 ").append(_t("Unreachable"));
                } else if (isBanned) {
                    buf.append("\" title=\"\u2022 ").append(_t("Banned"));
                }
                buf.append("\"></span>");
            } else {
                buf.append("<span class=\"mostPass").append(isTesting ? " testing" : "")
                   .append("\" title=\"").append(_t("Most tests passing")).append("\">&ensp;</span>");
            }

            buf.append("</td><td class=groups><span class=\"");
            if (isIntegrated) buf.append("integrated ");

            switch (tier) {
                case 1: buf.append("fast\">").append(_t("Fast, High Capacity")); break;
                case 2: buf.append("highcap\">").append(_t("High Capacity")); break;
                case 3: buf.append("standard\">").append(_t("Standard")); break;
                default: buf.append("failing\">").append(_t("Failing")); break;
            }
            if (isIntegrated) buf.append(", ").append(_t("Integrated"));
            String spd = num(Math.round(prof.getSpeedValue())).replace(",", "");
            String speedApprox = spd.substring(0, spd.indexOf("."));
            int speed = Integer.parseInt(speedApprox);
            buf.append("</span></td><td data-sort=").append(speed).append(">");
            if (prof.getSpeedValue() > 0.1) {
                buf.append("<span class=\"");
                if (prof.isLowLatency()) {buf.append("testOK ");}
                else if (capBonus == -30) {buf.append("testFail ");}
                if (speed >= 9999999) {speed = speed - 9999999;}
                if (speed > 1025) {
                    speed = speed / 1024;
                    buf.append("kilobytes\">");
                    buf.append(speed).append(" K/s");
                } else {
                    buf.append("bytes\">");
                    buf.append(speed).append(" B/s");
                }
                if (bonus != 0 && bonus != 9999999) {
                    if (bonus > 0) {buf.append(" (+");}
                    else {buf.append(" (");}
                    buf.append(bonus).append(')');
                }
                buf.append("</span>");
            } else {
                buf.append("<span hidden>0</span><span class=\"");
                if (prof.isLowLatency()) {buf.append("testOK ");}
                else if (capBonus <= -30) {buf.append("testFail ");}
                buf.append("nospeed\">&ensp;</span>");
            }
            int score = 0;
            if (prof.isLowLatency()) {score = 2;}
            else if (capBonus == -30) {score = 1;}
            buf.append("</td><td class=latency data-sort=").append(score).append(">");
            if (prof.isLowLatency()) {buf.append("<span class=lowlatency>✔</span>");}
            else if (capBonus == -30) {buf.append("<span class=highlatency>✖</span>");}
            else {buf.append("<span>&ensp;</span>");}
            // Direct-link RTT. Empty means not measured, which is distinct from
            // measured-and-slow: never probed, so no evidence either way.
            int firstHopRtt = prof.getFirstHopRtt(_context.clock().now());
            buf.append("</td><td").append(firstHopRtt < 0 ? "" : " data-sort=" + firstHopRtt).append(">");
            if (firstHopRtt > 0) {buf.append(firstHopRtt).append("ms");}
            else {buf.append("<span>&ensp;</span>");}
            // What enforcement judges is the decayed score, not the raw last
            // report. A 69% episode two hours old still reads as 69% in the raw
            // ratio for the life of the profile, while the bar it was measured
            // against has decayed to nothing; show the number actually in force.
            float lossRatio = prof.getLossScore(_context.clock().now());
            if (lossRatio >= 0.01f) {
                int lossPct = Math.round(lossRatio * 100);
                buf.append("</td><td data-sort=").append(lossPct)
                   .append("><span class=percentBarOuter><span class=percentBarInner style=width:")
                   .append(lossPct).append("%><span class=percentBarText>")
                   .append(lossPct).append("%</span></span></span>");
            } else {
                buf.append("</td><td>");
            }
            int agreed = Math.round(prof.getTunnelHistory().getLifetimeAgreedTo());
            int rejected = Math.round(prof.getTunnelHistory().getLifetimeRejected());
            buf.append("</td><td data-sort=")
               .append(prof.getTunnelHistory().getLifetimeAgreedTo())
               .append(">")
               .append(agreed)
               .append("</td><td data-sort=")
               .append(prof.getTunnelHistory().getLifetimeRejected())
               .append(">")
               .append(rejected)
               .append("</td><td data-sort=")
               .append(prof.getFirstHeardAbout())
               .append(">");
            long now = _context.clock().now();
            if (prof.getFirstHeardAbout() > 0) {
               buf.append(formatInterval(now, prof.getFirstHeardAbout()));
            }
            buf.append("</td><td data-sort=")
               .append(prof.getLastHeardFrom() - now)
               .append(">")
               .append(formatInterval(now, prof.getLastHeardFrom()))
               .append("</td><td nowrap class=viewedit>");
             String viewProfile = _t("View profile");
             String configurePeer = _t("Configure Peer");
             if (prof != null) {
                buf.append("<a class=viewprofile href=\"/viewprofile?peer=")
                   .append(peerB64)
                   .append("\" title=\"")
                   .append(viewProfile)
                   .append("\" alt=\"[")
                   .append(viewProfile)
                   .append("]\">")
                   .append(_t("Profile"))
                   .append("</a>");
            }
            buf.append("<br><a class=configpeer href=\"/configpeer?peer=")
               .append(peerB64)
               .append("\" title=\"")
               .append(configurePeer)
               .append("\" alt=\"[")
               .append(configurePeer)
               .append("]\">")
               .append(_t("Edit"))
               .append("</a></td></tr>\n");
            if (stream && ++rowsSinceFlush >= STREAM_BATCH) {
                out.append(buf);
                out.flush();
                buf.setLength(0);
                rowsSinceFlush = 0;
            }
        }
        buf.append("</tbody>\n");
        if (!_fragmentKeys) {buf.append("</table></div>\n");}
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Render the profile summary rings above the profile table: eight rings
     * per page. The all-profiles page shows total count, share displayed,
     * cutoff window, tier counts, activity and DB health; the tier pages
     * show the tier count, latency boundary and mean tier RTT, loss, hourly
     * freshness, activity and DB health.
     *
     * @param out the writer to render to
     * @param mode the page mode (0=all profiles, 1=fast tier, 2=high capacity tier)
     * @param sel the selected profiles
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    private void renderProfileRings(Writer out, int mode, ProfileSelection sel) throws IOException {
        Set<PeerProfile> order = sel.order;
        int known = order.size() + sel.older;
        long lookupsGood = 0;
        long lookupsBad = 0;
        int storeGood = 0;
        int storeBad = 0;
        Set<Hash> fastSet = sel.fastSet;
        Set<Hash> hcSet = sel.highCapSet;
        long now = _context.clock().now();
        long rttSum = 0;
        int rttCount = 0;
        int heard1h = 0;
        for (PeerProfile prof : order) {
            int rtt = prof.getFirstHopRtt(now);
            if (rtt > 0) {
                rttSum += rtt;
                rttCount++;
            }
            if (prof.getLastHeardFrom() > now - 3600000L) {heard1h++;}
            DBHistory dbh = prof.getDBHistory();
            if (dbh != null) {
                lookupsGood += dbh.getSuccessfulLookups();
                lookupsBad += dbh.getFailedLookups();
                long goodStore = dbh.getLastStoreSuccessful();
                long badStore = dbh.getLastStoreFailed();
                if (goodStore > 0 || badStore > 0) {
                    if (goodStore > badStore) {storeGood++;}
                    else {storeBad++;}
                }
            }
        }
        StringBuilder buf = new StringBuilder(4096);
        buf.append("<div class=ring-grid id=profilestats>\n");

        // Total profiles: everything in memory, loaded from the store on disk (all-profiles page only)
        int total = _organizer.selectAllPeers().size();
        int stored = _organizer.getStoredProfileCount();
        if (mode == 0) {
            double totalScore = total > 0 ? Math.min(total / 2000.0, 1.0) : -1;
            buf.append(RingRenderer.renderRingCell(totalScore, _t("Total"), String.valueOf(total),
                      new String[]{Messages.getString("{0} in RAM / {1} on disk", total, stored, _context)},
                      RingRenderer.MODE_NEUTRAL, null));
        }

        // Tier pages: tier count as share of total profiles
        if (mode == 1) {renderTierCountRing(buf, fastSet.size(), total, _t("Fast"), "{0} fast peer", "{0} fast peers");}
        else if (mode == 2) {renderTierCountRing(buf, order.size(), total, _t("High Cap"), "{0} high capacity peer", "{0} high capacity peers");}

        // Share of profiles displayed (all page only - tier pages always show the full tier)
        if (mode == 0) {
            if (total > 0) {
                double shown = (double) order.size() / total;
                buf.append(RingRenderer.renderRingCell(shown, _t("Displayed"), pct(shown),
                          new String[]{Messages.getString("Showing {0} of {1} profiles", order.size(), total, _context),
                                       ngettext("{0} stale profile hidden", "{0} stale profiles hidden", sel.older)},
                          RingRenderer.MODE_ACTIVITY, null));
            } else {
                buf.append(RingRenderer.renderRingCell(-1, _t("Displayed"), "\u2014",
                          new String[]{_t("Share of total profiles shown")},
                          RingRenderer.MODE_ACTIVITY, null));
            }
        }

        // Display cutoff: stale profiles not heard from within this window are hidden
        if (mode == 0) {
            double windowScore = sel.hideWindow > 0 ? Math.min(sel.hideWindow / (4*60*60*1000.0), 1.0) : -1;
            buf.append(RingRenderer.renderRingCell(windowScore, _t("Window"),
                      sel.hideWindow > 0 ? DataHelper.formatDuration(sel.hideWindow) : "\u2014",
                      new String[]{ngettext("{0} stale profile hidden", "{0} stale profiles hidden", sel.older)},
                      RingRenderer.MODE_NEUTRAL, null));
        }

        // Tier pages: fast-tier latency boundary and tier health instead of Total
        if (mode != 0) {
            // The ceiling is the bar actually enforced: a peer at or above it is
            // expelled from the tier and another promoted, and selection refuses
            // the same number. The speed-ranking boundary is not what decides
            // membership, so showing it here reported an 8s "max" while nothing
            // above 3s was ever picked or evicted.
            long rttCeiling = _organizer.getRttCeilingMs();
            double rttScore = rttCeiling > 0 ? Math.max(0.0, 1.0 - rttCeiling / 2000.0) : -1;
            buf.append(RingRenderer.renderRingCell(rttScore, _t("Fast RTT"),
                      rttCeiling > 0 ? rttCeiling + "ms" : "\u2014",
                      new String[]{_t("Max RTT for fast-tier membership"),
                                   _t("Rises with network latency")},
                      RingRenderer.MODE_HEALTH, null));

            float avgLoss = (mode == 1) ? _organizer.getFastAverageLossRatio()
                                        : _organizer.getHighCapAverageLossRatio();
            double lossScore = avgLoss > 0.0f ? Math.max(0.0, 1.0 - avgLoss) : -1;
            buf.append(RingRenderer.renderRingCell(lossScore, _t("Loss"),
                      avgLoss > 0.0f ? pct(avgLoss) : "\u2014",
                      new String[]{mode == 1 ? _t("Average loss of fast-tier peers")
                                             : _t("Average loss of high-capacity peers")},
                      RingRenderer.MODE_HEALTH, null));

            // Mean direct-link RTT measured across the tier's peers
            double avgRtt = rttCount > 0 ? (double) rttSum / rttCount : -1;
            buf.append(RingRenderer.renderRingCell(avgRtt > 0 ? Math.max(0.0, 1.0 - avgRtt / 2000.0) : -1,
                      _t("RTT"), avgRtt > 0 ? Math.round(avgRtt) + "ms" : "\u2014",
                      new String[]{_t("Average direct-link RTT of tier peers"),
                                   Messages.getString("{0} of {1} measured", rttCount, order.size(), _context)},
                      RingRenderer.MODE_LATENCY, null));

            // Freshness of the tier within a fixed hour
            double recent = order.size() > 0 ? (double) heard1h / order.size() : -1;
            buf.append(RingRenderer.renderRingCell(recent, _t("1h Contact"),
                      order.size() > 0 ? pct(recent) : "\u2014",
                      new String[]{_t("Heard from in the last hour"),
                                   Messages.getString("{0} of {1} tier peers", heard1h, order.size(), _context)},
                      RingRenderer.MODE_ACTIVITY, null));
        }

        // All page: tier counts after the window ring
        if (mode == 0) {
            renderTierCountRing(buf, fastSet.size(), total, _t("Fast"), "{0} fast peer", "{0} fast peers");
            renderTierCountRing(buf, hcSet.size(), total, _t("High Cap"), "{0} high capacity peer", "{0} high capacity peers");
        }

        // Active share of known profiles
        if (known > 0) {
            double active = (double) order.size() / known;
            buf.append(RingRenderer.renderRingCell(active, _t("Active"), pct(active),
                      new String[]{_t("Heard from within the display cutoff")},
                      RingRenderer.MODE_ACTIVITY, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Active"), "\u2014",
                      new String[]{_t("Heard from within the display cutoff")},
                      RingRenderer.MODE_ACTIVITY, null));
        }

        // Lookup health
        long lookupTotal = lookupsGood + lookupsBad;
        if (lookupTotal > 0) {
            double good = (double) lookupsGood / lookupTotal;
            buf.append(RingRenderer.renderRingCell(good, _t("Lookups"), pct(good),
                      new String[]{_t("Lookup success rate"),
                                   Messages.getString("{0} of {1} lookups", lookupsGood, lookupTotal, _context)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Lookups"), "\u2014",
                      new String[]{_t("Lookup success rate")},
                      RingRenderer.MODE_HEALTH, null));
        }

        // Store health
        int storeTotal = storeGood + storeBad;
        if (storeTotal > 0) {
            double good = (double) storeGood / storeTotal;
            buf.append(RingRenderer.renderRingCell(good, _t("Stores"), pct(good),
                      new String[]{_t("Store success rate"),
                                   Messages.getString("{0} of {1} peers", storeGood, storeTotal, _context)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Stores"), "\u2014",
                      new String[]{_t("Store success rate")},
                      RingRenderer.MODE_HEALTH, null));
        }

        buf.append("</div>\n");
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Render a tier count ring: share of known profiles in the tier and the
     * peer count in the center.
     *
     * @param buf the buffer to append to
     * @param count peers in the tier
     * @param known total profiles known to this selection
     * @param label ring label, already translated, drawn on the ring itself
     * @param singular singular tooltip template ({0} placeholder)
     * @param plural plural tooltip template ({0} placeholder)
     * @since 0.9.70+
     */
    private void renderTierCountRing(StringBuilder buf, int count, int known, String label,
                                     String singular, String plural) {
        double score = known > 0 ? (double) count / known : -1;
        buf.append(RingRenderer.renderRingCell(score, label, String.valueOf(count),
                  new String[]{ngettext(singular, plural, count)},
                  RingRenderer.MODE_NEUTRAL, null));
    }

    /**
     * <p>Render the definitions block shown on the full "all" page when the
     * advanced setting is off. Never part of a fragment response.
     *
     * @param out the writer to render to
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    private void renderDefinitions(Writer out) throws IOException {
        StringBuilder buf = new StringBuilder(4096);
        buf.append("<div class=wrap><h3 class=tabletitle>")
           .append(_t("Definitions"))
           .append("</h3>\n<table id=profile_defs>\n<tbody>\n<tr><td><b>")
           .append(_t("caps"))
           .append(":</b></td><td>")
           .append(_t("Capabilities in the NetDb, not used to determine profiles"))
           .append("</td></tr>\n<tr id=capabilities_key><td></td><td><table><tbody><tr><td><a href=\"/netdb?caps=f\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b class=ff>F</b></a></td><td>")
           .append(_t("Floodfill"))
           .append("</td><td><a href=\"/netdb?caps=R\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b class=reachable>R</b></a></td><td>")
           .append(_t("Reachable"))
           .append("</td></tr>\n<tr><td><a href=\"/netdb?caps=N\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b>N</b></a></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_N, Router.MIN_BW_O)))
           .append("</td><td><a href=\"/netdb?caps=O\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b>O</b></a></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_O, Router.MIN_BW_P)))
           .append("</td></tr>\n<tr><td><a href=\"/netdb?caps=P\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b>P</b></a></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_P, Router.MIN_BW_X)))
           .append("</td><td><a href=\"/netdb?caps=X\" title=\"")
           .append(_t("Show all routers with this capability in the NetDb"))
           .append("\"><b>X</b></a></td><td>")
           .append(_t("Over {0} KB/s shared bandwidth", Math.round(Router.MIN_BW_X * 1.024f)))
           .append("</td></tr>\n</tbody>\n</table>\n</td></tr>\n<tr><td><b>")
           .append(_t("status"))
           .append(":</b></td><td>")
           .append(_t("is the peer banned, or unreachable, or failing tunnel tests?"))
           .append("</td></tr>\n<tr><td><b>")
           .append(_t("groups"))
           .append(":</b></td><td>")
           .append(_t("Note: Peers are categorized by the profile organizer based on observable performance, not from capabilities they advertise in the NetDB."))
           .append("<br><span class=\"profilegroup fast\"><b>")
           .append(_t("Fast"))
           .append(":</b>&nbsp; ")
           .append(_t("Peers marked as high capacity that also meet or exceed speed average for all profiled peers."))
           .append("</span><br><span class=\"profilegroup highcap\"><b>")
           .append(_t("High Capacity"))
           .append(":</b>&nbsp; ")
           .append(_t("Peers that meet or exceed tunnel build rate average for all profiled peers."))
           .append("</span><br><span class=\"profilegroup integrated\"><b>")
           .append(_t("Integrated"))
           .append(":</b>&nbsp; ")
           .append(_t("Floodfill peers currently available for NetDb inquiries."))
           .append("</span><br><span class=\"profilegroup standard\"><b>")
           .append(_t("Standard"))
           .append(":</b>&nbsp; ")
           .append(_t("Peers not profiled as high capacity (lower build rate than average peer)."))
           .append("</span></td></tr>\n<tr><td><b>")
           .append(_t("speed"))
           .append(":</b></td><td>")
           .append(_t("Peak throughput (bytes per second) over a 1 minute period that the peer has sustained in a single tunnel."))
           .append("</td></tr>\n<tr><td><b>")
           .append(_t("latency"))
           .append(":</b></td><td>")
           .append(_t("Is the peer responding to tests in a timely fashion? To configure the timeout value: " +
                      "<code>router.peerTestTimeout={n}</code> (value is milliseconds, default 1000ms)"))
           .append("</td></tr>\n<tr><td><b>")
           .append(_t("capacity"))
           .append(":</b></td><td>")
           .append(_t("how many tunnels can we ask them to join in an hour?"))
           .append("</td></tr>\n<tr><td><b>")
           .append(_t("integration"))
           .append(":</b></td><td>")
           .append(_t("how many new peers have they told us about lately?"))
           .append("</td></tr>\n</tbody>\n</table></div>\n");
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Aggregates over the floodfill-capable peer set; every field is meant to
     * describe the observed floodfill peers, fed to the health rings above the
     * table. All counts are gathered in one pass over {@code order}, and a row
     * is only counted as "shown" when it would actually be emitted by
     * {@link #renderFloodfill} (has DB history, floodfill-capable, reachable,
     * unbanlisted, heard from).
     * @since 0.9.71+
     */
    private static class FloodfillStats {
        /**
         * <p>Aggregates with every counter at zero, filled by one pass over the peers.
         */
        private FloodfillStats() {}

        /** <p>Floodfill-capable peers known to the peer manager (matches sidebar). */
        int known;
        /** <p>Peers passing the table's emit filter. */
        int listed;
        /** <p>Listed peers heard from within the last hour. */
        int recentlyHeard;
        /** <p>Active bans of floodfill-capable peers (banFF classification). */
        int banned;
        /** <p>Sum of row.hourFailPct over listed peers. */
        long failPctSum;
        /** <p>Listed peers contributing to failPctSum. */
        int failCount;
        /** <p>Sum of 1h response times (ms) over listed peers with non-negative avg. */
        long respMsSum;
        /** <p>Listed peers contributing to respMsSum. */
        int respCount;
        /** <p>Aggregated lifetime lookups good and bad. */
        long lookupsGood, lookupsBad;
        /** <p>Listed peers whose most recent store was good vs bad. */
        int storeGood, storeBad;
    }

    /**
     * <p>Render the floodfill health rings above the floodfill table: peer count,
     * reachability, banned floodfills, mean 1h failure, mean response time,
     * recent activity, lookup reliability and store health. All aggregated
     * over the observed floodfill peers.
     *
     * @param out the writer to render to
     * @param order the selected profiles
     * @throws IOException if an I/O error occurs
     * @since 0.9.71+
     */
    private void renderFloodfillRings(Writer out, Set<PeerProfile> order) throws IOException {
        FloodfillStats stats = floodfillStats(order);
        StringBuilder buf = new StringBuilder(2048);
        buf.append("<div class=ring-grid id=ffstats>\n");

        // Peer count leads, identical to the sidebar count
        double score = stats.known > 0 ? Math.min(stats.known / 2000.0, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(score, _t("Floodfills"), String.valueOf(stats.known),
                  new String[]{_t("Known floodfills"), _t("Full at {0}", 2000)},
                  RingRenderer.MODE_NEUTRAL, null));

        // Reachability
        if (stats.known > 0) {
            double reach = (double) stats.listed / stats.known;
            buf.append(RingRenderer.renderRingCell(reach, _t("Reachable"), pct(reach),
                      new String[]{_t("Reachable, unbanlisted and heard from"),
                                   Messages.getString("{0} of {1} known", stats.listed, stats.known, _context)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Reachable"), "\u2014",
                      new String[]{_t("Reachable, unbanlisted and heard from")},
                      RingRenderer.MODE_HEALTH, null));
        }

        // Banned
        buf.append(RingRenderer.renderRingCell(stats.banned == 0 ? 1 : Math.max(0.0, 1.0 - stats.banned / 50.0),
                  _t("Banned"), String.valueOf(stats.banned),
                  new String[]{_t("Active bans of floodfill-capable peers"),
                               _t("of {0} known", stats.known)},
                  RingRenderer.MODE_HEALTH, null));

        // 1h failure rate - ring shows the healthy remainder, center the failure share
        if (stats.failCount > 0) {
            double fail = stats.failPctSum / (stats.failCount * 100.0);
            buf.append(RingRenderer.renderRingCell(1.0 - fail, _t("Fail"), pct(fail),
                      new String[]{_t("Lookup failures in the last hour"),
                                   _t("across {0} listed peers", stats.failCount)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Fail"), "\u2014",
                      new String[]{_t("Lookup failures in the last hour")},
                      RingRenderer.MODE_HEALTH, null));
        }

        // Response time
        if (stats.respCount > 0) {
            double avgMs = (double) stats.respMsSum / stats.respCount;
            buf.append(RingRenderer.renderRingCell(Math.max(0.0, 1.0 - avgMs / 15000.0),
                      _t("Response"), DataHelper.formatDuration2((long) avgMs).replace("&nbsp;", ""),
                      new String[]{_t("Lookup response time (1h)"),
                                   _t("{0} peers measured", stats.respCount)},
                      RingRenderer.MODE_LATENCY, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Response"), "\u2014",
                      new String[]{_t("Lookup response time (1h)")},
                      RingRenderer.MODE_LATENCY, null));
        }

        // Recent activity
        if (stats.listed > 0) {
            double recent = (double) stats.recentlyHeard / stats.listed;
            buf.append(RingRenderer.renderRingCell(recent, _t("1h Contact"), pct(recent),
                      new String[]{_t("Contacted within 1h"),
                                   Messages.getString("{0} of {1} listed", stats.recentlyHeard, stats.listed, _context)},
                      RingRenderer.MODE_ACTIVITY, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("1h Contact"), "\u2014",
                      new String[]{_t("Contacted within 1h")},
                      RingRenderer.MODE_ACTIVITY, null));
        }

        // Lookup health
        long total = stats.lookupsGood + stats.lookupsBad;
        if (total > 0) {
            double good = (double) stats.lookupsGood / total;
            buf.append(RingRenderer.renderRingCell(good, _t("Lookups"), pct(good),
                      new String[]{_t("Lookup success rate"),
                                   Messages.getString("{0} of {1} lookups", stats.lookupsGood, total, _context)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Lookups"), "\u2014",
                      new String[]{_t("Lookup success rate")},
                      RingRenderer.MODE_HEALTH, null));
        }

        // Store health
        int storeTotal = stats.storeGood + stats.storeBad;
        if (storeTotal > 0) {
            double good = (double) stats.storeGood / storeTotal;
            buf.append(RingRenderer.renderRingCell(good, _t("Stores"), pct(good),
                      new String[]{_t("Store success rate"),
                                   Messages.getString("{0} of {1} peers", stats.storeGood, storeTotal, _context)},
                      RingRenderer.MODE_HEALTH, null));
        } else {
            buf.append(RingRenderer.renderRingCell(-1, _t("Stores"), "\u2014",
                      new String[]{_t("Store success rate")},
                      RingRenderer.MODE_HEALTH, null));
        }
        buf.append("</div>\n");
        out.append(buf);
    }

    /**
     * <p>Compute {@link FloodfillStats} in a single pass over the ordered profiles.
     * @param order the selected profiles
     * @return aggregated statistics, never null
     * @since 0.9.71+
     */
    private FloodfillStats floodfillStats(Set<PeerProfile> order) {
        FloodfillStats stats = new FloodfillStats();
        RateAverages ra = RateAverages.getTemp();
        long now = _context.clock().now();
        long hour = 60*60*1000L;
        stats.known = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL).size();
        stats.banned = new BanlistRenderer(_context).countBannedFloodfills();
        for (PeerProfile prof : order) {
            DBHistory dbh = prof.getDBHistory();
            Hash peer = prof.getPeer();
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
            boolean isFF = info != null && info.getCapabilities().indexOf('f') >= 0;
            if (!isFF) {continue;}
            if (info.getCapabilities().indexOf('U') >= 0 || dbh == null) {continue;}
            stats.listed++;
            if (prof.getLastHeardFrom() >= now - hour) {stats.recentlyHeard++;}
            int fail = failRatePct(prof, ra);
            stats.failCount++;
            stats.failPctSum += fail;
            long respMs = avgMs(prof, hour, ra);
            if (respMs >= 0) {
                stats.respCount++;
                stats.respMsSum += respMs;
            }
            stats.lookupsGood += dbh.getSuccessfulLookups();
            stats.lookupsBad += dbh.getFailedLookups();
            long goodStore = dbh.getLastStoreSuccessful();
            long badStore = dbh.getLastStoreFailed();
            if (goodStore > 0 || badStore > 0) {
                if (goodStore > badStore) {stats.storeGood++;}
                else {stats.storeBad++;}
            }
        }
        return stats;
    }

    /**
     * <p>Render the floodfill table, sorted by 1h fail rate ascending.
     *
     * @param out the writer to render to
     * @param order the selected profiles
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    private void renderFloodfill(Writer out, Set<PeerProfile> order) throws IOException {
        StringBuilder buf = new StringBuilder(32*1024);
        buf.append("<div class=widescroll id=ff>\n<div class=wrap><table id=floodfills>\n")
           .append("<colgroup></colgroup><colgroup></colgroup><colgroup></colgroup><colgroup></colgroup><colgroup></colgroup><colgroup></colgroup>")
           .append("<colgroup class=good></colgroup><colgroup class=good></colgroup><colgroup class=good></colgroup><colgroup class=good></colgroup>")
           .append("<colgroup class=bad></colgroup><colgroup class=bad></colgroup><colgroup class=bad></colgroup><colgroup class=bad></colgroup>")
           .append("<thead class=smallhead><tr>")
           .append("<th data-sort-direction=ascending>").append(_t("Peer")).append("</th>")
           .append("<th data-sort-direction=descending data-sort-method=number>").append(_t("Status")).append("</th>")
           .append("<th data-sort-direction=ascending data-sort-method=number>").append(_t("1h Fail Rate").replace("Rate","")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("1h Resp. Time")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("First Heard About")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Heard From")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Good Lookups")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Good Lookup")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Good Send")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Good Store")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Bad Lookups")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Bad Lookup")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Bad Send")).append("</th>")
           .append("<th data-sort-method=number>").append(_t("Last Bad Store")).append("</th>")
           .append("</tr></thead>\n<tbody id=ffProfiles>\n");
        RateAverages ra = RateAverages.getTemp();
        List<FloodfillRow> sorted = new ArrayList<>(order.size());
        for (PeerProfile prof : order) {
            sorted.add(new FloodfillRow(prof, ra));
        }
        Collections.sort(sorted, new FloodfillRowComparator());
        boolean stream = sorted.size() > MAX_BEFORE_STREAMING;
        if (stream) {
            out.append(buf);
            out.flush();
            buf.setLength(0);
        }
        int rowsSinceFlush = 0;
        for (FloodfillRow row : sorted) {
            PeerProfile prof = row.prof;
            Hash peer = prof.getPeer();
            DBHistory dbh = prof.getDBHistory();
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
            boolean isBanned = _context.banlist().isBanlisted(peer) || _context.banlist().isBanlistedHostile(peer);
            boolean isUnreachable = info != null && info.getCapabilities().indexOf('U') >= 0;
            boolean isFF = info != null && info.getCapabilities().indexOf('f') >= 0;
            if (dbh != null && isFF && !isUnreachable && !isBanned && prof.getLastHeardFrom() > 0) {
                String hourfail = row.hourFailPct + "%";
                long respTime = avgMs(prof, 60*60*1000L, ra);
                long now = _context.clock().now();
                long heard = prof.getFirstHeardAbout();
                FloodfillPeerSelector sel =
                    (FloodfillPeerSelector) ((FloodfillNetworkDatabaseFacade) _context.netDb()).getPeerSelector();
                PeerClass cls = sel.classifyFloodfillPeerForDisplay(peer, info, now);
                String clsLower = cls.name().toLowerCase(Locale.US);
                int clsSort = cls == PeerClass.GOOD ? 3 : cls == PeerClass.OK ? 2 : cls == PeerClass.UNKNOWN ? 1 : 0;

                buf.append("<tr class=lazy");
                if (_fragmentKeys) {buf.append(" data-key=\"").append(peer.toBase64(), 0, KEY_LEN).append("\"");}
                buf.append("><td nowrap>")
                   .append(_context.commSystem().renderPeerHTML(peer, true))
                   .append("</td><td class=status data-sort=")
                   .append(clsSort)
                   .append("><span class=").append(clsLower).append(">")
                   .append(cls.name()).append("</span>")
                   .append("</td><td data-sort=")
                   .append(row.hourFailPct)
                   .append("><span class=\"percentBarOuter");
                if (row.hourFailPct == 0) {buf.append(" nofail");}
                buf.append("\"><span class=percentBarInner style=width:")
                   .append(hourfail)
                   .append("><span class=percentBarText>")
                   .append(hourfail)
                   .append("</span></span></span></td>");
                if (respTime >= 0) {
                    buf.append("<td data-sort=").append(respTime).append(">")
                       .append(DataHelper.formatDuration2(respTime))
                       .append("</td>");
                } else {
                    buf.append("<td>").append(_t(NA)).append("</td>");
                }
                buf.append("<td data-sort=")
                   .append(heard)
                   .append(">")
                   .append(formatInterval(now, heard))
                   .append("</td><td data-sort=")
                   .append(prof.getLastHeardFrom())
                   .append(">")
                   .append(formatInterval(now, prof.getLastHeardFrom()))
                   .append("</td><td data-sort=")
                   .append(dbh.getSuccessfulLookups())
                   .append(">")
                   .append(dbh.getSuccessfulLookups())
                   .append("</td><td data-sort=")
                   .append(dbh.getLastLookupSuccessful())
                   .append(">")
                   .append(formatInterval(now, dbh.getLastLookupSuccessful()))
                   .append("</td><td data-sort=")
                   .append(prof.getLastSendSuccessful())
                   .append(">")
                   .append(formatInterval(now, prof.getLastSendSuccessful()))
                   .append("</td><td data-sort=")
                   .append(dbh.getLastStoreSuccessful())
                   .append(">")
                   .append(formatInterval(now, dbh.getLastStoreSuccessful()))
                   .append("</td><td data-sort=")
                   .append(dbh.getFailedLookups())
                   .append(">")
                   .append(dbh.getFailedLookups())
                   .append("</td><td data-sort=")
                   .append(dbh.getLastLookupFailed())
                   .append(">")
                   .append(formatInterval(now, dbh.getLastLookupFailed()))
                   .append("</td><td data-sort=")
                   .append(prof.getLastSendFailed())
                   .append(">")
                   .append(formatInterval(now, prof.getLastSendFailed()))
                   .append("</td><td data-sort=")
                   .append(dbh.getLastStoreFailed())
                   .append(">")
                   .append(formatInterval(now, dbh.getLastStoreFailed()))
                   .append("</td></tr>\n");
                if (stream && ++rowsSinceFlush >= STREAM_BATCH) {
                    out.append(buf);
                    out.flush();
                    buf.setLength(0);
                    rowsSinceFlush = 0;
                }
            }
        }
        buf.append("</tbody>\n</table></div>\n</div>\n");
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Sorts profiles by tier (fast &gt; high-cap &gt; standard) using pre-computed
     * tier sets, then by binary hash order within each tier.  No locks are
     * acquired during comparison. The tier snapshot is taken once in
     * loadProfiles() and passed to this comparator.
     * @since 0.9.70+
     */
    private static class ProfileComparator extends ProfComparator {
        /** <p>The hashes of the fast peers. */
        private final Set<Hash> _fastSet;
        /** <p>The hashes of the high capacity peers. */
        private final Set<Hash> _highCapSet;
        /**
         * <p>Orders the profiles for the page.
         *
         * @param fastSet the hashes of the fast peers
         * @param highCapSet the hashes of the high capacity peers
         */
        ProfileComparator(Set<Hash> fastSet, Set<Hash> highCapSet) {
            _fastSet = fastSet;
            _highCapSet = highCapSet;
        }
        @Override
        public int compare(PeerProfile left, PeerProfile right) {
            Hash l = left.getPeer();
            Hash r = right.getPeer();
            boolean lFast = _fastSet.contains(l);
            boolean rFast = _fastSet.contains(r);
            if (lFast) {
                if (rFast) {return super.compare(left, right);}
                else {return -1;} // fast comes first
            } else if (_highCapSet.contains(l)) {
                if (rFast) {return 1;}
                else if (_highCapSet.contains(r)) {return super.compare(left, right);}
                else {return -1;}
            } else {
                if (rFast) {return 1;}
                else if (_highCapSet.contains(r)) {return 1;}
                else {return super.compare(left, right);}
            }
        }
    }

    /**
     * <p>Used for floodfill-only page
     * As of 0.9.29, sorts in true binary order, not base64 string.
     * @since 0.9.8
     */
    private static class ProfComparator implements Comparator<PeerProfile>, Serializable {
        /**
         * <p>Comparator using the default binary peer-hash order.
         */
        private ProfComparator() {}

        @Override
        public int compare(PeerProfile left, PeerProfile right) {
            return HashComparator.comp(left.getPeer(), right.getPeer());
        }
    }

    /**
     * <p>A peer profile bundled with its 1h lookup fail rate, computed once so
     * the sort key and the rendered value cannot diverge.
     * @since 0.9.70+
     */
    private static class FloodfillRow {
        /** <p>The profile shown in the row. */
        final PeerProfile prof;
        /** <p>Build failure percent over the last hour. */
        final int hourFailPct;
        /**
         * <p>One row of the floodfill table.
         *
         * @param prof the profile shown in the row
         * @param ra the rate averages for the row
         */
        FloodfillRow(PeerProfile prof, RateAverages ra) {
            this.prof = prof;
            this.hourFailPct = failRatePct(prof, ra);
        }
    }

    /**
     * <p>Sorts floodfill rows by 1h fail rate ascending (best first) so the
     * initial render needs no client-side re-sort. Ties keep the binary
     * hash order of the source set.
     * @since 0.9.70+
     */
    private static class FloodfillRowComparator implements Comparator<FloodfillRow>, Serializable {
        /**
         * <p>Comparator sorting rows by the 1h lookup fail rate, best first.
         */
        private FloodfillRowComparator() {}

        @Override
        public int compare(FloodfillRow left, FloodfillRow right) {
            return left.hourFailPct - right.hourFailPct;
        }
    }

    /**
     * <p>The whois answer shortened for the peers table's cell: the parenthesised
     * blocks cut, the registry names the operator recognises replaced by their
     * acronyms, and the corporate suffixes dropped.
     * <p>
     * The text is matched against a table of lower-case ASCII phrases, so the
     * fold names a locale instead of following the machine's: under a Turkish
     * default locale an upper-case I folds to a dotless ı, "Inc" and "LLC" stop
     * matching their entries, and the cell keeps the long form it was meant to
     * shorten.
     *
     * @param whois the whois answer for a host, as the lookup returned it
     * @return the text to show in the cell
     * @since 0.9.72+
     */
    static String shortWhois(String whois) {
        return WHOIS_PAREN.matcher(whois).replaceAll("").toLowerCase(Locale.US).trim()
                          .replace("latin american and caribbean ip address regional registry", "lacnic")
                          .replace("asia pacific network information centre", "apnic")
                          .replace("mediacom communications corp", "mediacom")
                          .replace(", inc", "")
                          .replace(" inc", "")
                          .replace(" llc", "")
                          .replace("administered by ", "")
                          .trim();
    }

    /**
     * <p>1h lookup fail rate as an integer percent, the same value the render emits.
     *
     * @param prof the floodfill's profile
     * @param ra scratch RateAverages object reused to compute the rate
     * @return the 1h failed-lookup average as an integer percent, 0 when there is no data
     */
    private static int failRatePct(PeerProfile prof, RateAverages ra) {
        DBHistory dbh = prof.getDBHistory();
        RateStat rs = dbh != null ? dbh.getFailedLookupRate() : null;
        if (rs == null) {return 0;}
        Rate r = rs.getRate(60*60*1000L);
        if (r == null) {return 0;}
        r.computeAverages(ra, false);
        if (ra.getTotalEventCount() <= 0) {return 0;}
        double avg = 0.5 + 100 * ra.getAverage();
        return (int) avg;
    }

    /** <p>Formatter for the numbers in the table. */
    private final static DecimalFormat _fmt = new DecimalFormat("###,##0.00");
    /**
     * <p>Formats a number for the table.
     *
     * @param num the number to format
     * @return the formatted text
     */
    private final static String num(double num) { synchronized (_fmt) { return _fmt.format(num); } }
    /** <p>Placeholder for a missing value. */
    private final static String NA = "&ensp;";

    /**
     * <p>Format a 0.0-1.0 fraction as an integer percent, e.g. "62%".
     *
     * @param frac the fraction to format, 0.0-1.0
     * @return the truncated percent with a "%" suffix
     */
    private final static String pct(double frac) { return (int) (frac * 100) + "%"; }

    /**
     * <p>Average DB response time for the rate in ms, or -1 when no data.
     * Used for the raw sort key of the 1h Resp. Time column; display uses
     * formatDuration2() so the two never share varying units.
     *
     * @param prof the peer whose DB response time stat is read
     * @param rate the rate window in milliseconds, e.g. 60*60*1000 for 1h
     * @param ra scratch RateAverages object reused to compute the average
     * @return the average response time in ms, or -1 when no data
     */
    private long avgMs(PeerProfile prof, long rate, RateAverages ra) {
        RateStat rs = prof.getDbResponseTime();
        if (rs == null) {return -1;}
        Rate r = rs.getRate(rate);
        if (r == null) {return -1;}
        r.computeAverages(ra, false);
        if (ra.getTotalEventCount() == 0) {return -1;}
        return Math.round(ra.getAverage());
    }

    /**
     * <p>Format a time span for display.
     *
     * @param now the current time in ms
     * @param then the earlier event time in ms, 0 or less renders the placeholder
     * @return the span from then to now formatted for display, at least 1 ms
     * @since 0.9.21
     */
    private String formatInterval(long now, long then) {
        if (then <= 0) {return _t(NA);}
        // avoid 0 or negative
        if (now <= then) {return DataHelper.formatDuration2(1);}
        return DataHelper.formatDuration2(now - then);
    }

    /**
     * <p>Translate a string.
     *
     * @param s the message key to translate
     * @return the translated text for s
     */
    private String _t(String s) {return Messages.getString(s, _context);}

    /**
     * <p>Translates a string with one parameter.
     *
     * @param s the string to translate
     * @param o the parameter to substitute
     * @return the translated text
     */
    private String _t(String s, Object o) {return Messages.getString(s, o, _context);}

    /**
     * <p>Translate with plural support.
     *
     * @param s singular string, may contain {0} for the count
     * @param p plural string, may contain {0} for the count
     * @param n the count, used to choose between s and p
     * @return translated string
     * @since 0.8.5
     */
    public String ngettext(String s, String p, int n) {
        return Messages.getString(n, s, p, _context);
    }

}
