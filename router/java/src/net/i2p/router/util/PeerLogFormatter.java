package net.i2p.router.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.i2p.data.Hash;

/**
 * <p>Renders the peer lists the peer selectors log, in one shape everywhere: a
 * label line with the count in parentheses, then the peers - on that same line
 * when they fit the logging guide's width, so the count and the names it counts
 * read as one row, or as a sub-list of at most sixteen bracketed 6-character
 * base64 hashes per line when they do not. Every line of that sub-list opens
 * with the house {@code * } bullet, so the hashes sit at a fixed column under
 * their label and each line stays a line the log viewer renders. A "more" tail
 * always sits at the end of the last hash line, never on a row of its own,
 * because it counts the names beside it. An ordered list of up to
 * {@link #INLINE_LIMIT} entries goes on the label's own line whatever its
 * width, which is the shape for a tunnel - three hops on one line read as a
 * path, three hops over two lines do not. A label with
 * no peers to name is rendered as a sentence stating the count, never as a
 * colon with nothing after it.
 * <p>
 * Shared by the tunnel peer selectors and the floodfill selector so the two
 * cannot drift apart, and kept free of router state so the layout can be
 * pinned by test.
 *
 * @since 0.9.72+
 */
public class PeerLogFormatter {

    /**
     * <p>What opens each line of a sub-list: a bullet of its own, the same one the
     * label line uses. Spaces cannot carry the block - a wrapped group of bare names
     * reads as a stray row - while a bullet keeps every line of the list inside the
     * house shape and puts the hashes at a fixed column under their label.
     */
    static final String BULLET = "\n* ";

    /**
     * <p>Ordered entries small enough to read on the label's own line. A tunnel is
     * three hops, so the common case is a short list, and a three-hop path split
     * over two lines is harder to read than one long line; past this the list is
     * long enough that the bulleted sub-list is the easier shape.
     */
    static final int INLINE_LIMIT = 10;

    /** <p>Label used for the exclusion list, the one case every selector spells the same way. */
    private static final String EXCLUDING = "Excluding";

    /**
     * <p>What stands in for this router's own hash. The exposure is in log
     * sharing: a log gets pasted into a bug report, a forum post or an IRC
     * channel, and a hash is a permanent identifier, so one paste ties every
     * line of it to this router for as long as that paste is read. Whoever can
     * open the console can read the hash off it anyway, so local access is not
     * what this protects. It is also a constant in the tunnel code, because we
     * are the gateway of every tunnel we build and the owner of every lease in
     * our own LeaseSet, so printing it names nothing.
     */
    public static final String US = "[Us]";

    /**
     * <p>What stands in for a router the line cannot name yet - no hash before the
     * handshake identifies a peer, or a tunnel with no gateway. Deliberately
     * unbracketed: brackets are reserved for hashes, and the console linkifier
     * turns a bracketed token into a link to a router that does not exist. It opens
     * with a capital because it is always a segment value - {@code * Peer: None},
     * {@code * Gateway: None} - and the first word of a segment is capitalized.
     */
    public static final String NONE = "None";

    /**
     * <p>A router info hash in the form a log line should carry it: bracketed, so
     * the console log viewer linkifies it, and six characters of Base64, the
     * house truncation for a router. Our own hash is replaced by {@link #US},
     * both because it is a constant in these lines and because a shared log
     * would otherwise carry a permanent identifier for this router.
     * <p>A missing router is named without brackets. Brackets in a log line are
     * reserved for hashes, and the linkifier reads a bracketed token as a router
     * or a lease set, so {@code [none]} renders as a broken link to a peer that
     * does not exist - nine rows on a live router, all of them an SSU handshake
     * that had not identified a peer yet.
     *
     * @param hash the router to name, may be null
     * @param us this router's own hash, may be null when the caller has no
     *           context to ask
     * @return {@code [Us]} for our own hash, {@code none} for null, otherwise the
     *         bracketed six-character hash
     * @since 0.9.72+
     */
    public static String routerHashTag(Hash hash, Hash us) {
        if (hash == null) {
            return NONE;
        }
        if (us != null && us.equals(hash)) {
            return US;
        }
        return "[" + hash.toShortBase64() + "]";
    }

    /**
     * <p>Target width of a rendered bullet line, the logging guide's 80-90 range.
     * A pair, peer or entry that would push the line past this starts a new line
     * or moves the list to the bulleted shape.
     */
    private static final int MAX_BULLET_LINE = 90;

    /**
     * <p>Display labels for the peer skip reasons, in sentence case, keyed by the
     * raw reason string recorded in the excluders. A reason with no label here
     * is shown as recorded, so an unlabelled reason stays greppable.
     */
    private static final Map<String, String> REASON_LABELS;
    static {
        Map<String, String> labels = new LinkedHashMap<>(12);
        labels.put("too-many-tunnels", "Too many tunnels");
        labels.put("recently-rejected", "Recently rejected");
        labels.put("unreachable", "Unreachable");
        labels.put("no-routerinfo", "No RouterInfo");
        labels.put("floodfill", "Floodfill");
        labels.put("U-cap", "Unreachable cap");
        labels.put("moderate-congestion", "Moderate congestion");
        labels.put("severe-congestion", "Severe congestion");
        labels.put("slow/capped", "Slow or capped");
        labels.put("no-signal", "No signal");
        REASON_LABELS = Collections.unmodifiableMap(labels);
    }

    /**
     * <p>Not instantiated; every method is a pure formatting function.
     *
     * @since 0.9.72+
     */
    private PeerLogFormatter() {}

    /**
     * <p>The display label for a raw skip reason, or the reason itself when no
     * label is registered for it.
     *
     * @param reason the raw reason string recorded by an excluder
     * @return the label to show, the reason itself if it has no label
     */
    public static String reasonLabel(String reason) {
        String label = REASON_LABELS.get(reason);
        return label != null ? label : reason;
    }

    /**
     * <p>A destination nickname is whatever the client asked for, and a torrent
     * client names its pool after the torrent: this router has seen 70-character
     * names. The nickname is the subject of every pool row, so the cap is set
     * from the longest pool row, not from the name - with this cap the longest
     * pool row this router emits, the session-loss row, still fits the guide's
     * width.
     */
    public static final int NICKNAME_MAX = 32;

    /**
     * <p>How much of a nickname a word-boundary cut has to leave to be worth taking.
     * Half the cap: below that the cut has removed most of the name it is keeping, and
     * a shorter whole word is worse than the longer partial one, which at least matches
     * what the client sent character for character.
     */
    static final int NICKNAME_MIN_KEEP = 16;

    /**
     * <p>Shorten a client-supplied destination nickname so it cannot push a row
     * past the logging guide's width.
     * <p>The cut is silent: no ellipsis, because the guide bans one, and no
     * marker at all reads better than a fake word ending. A name that has to be
     * cut is a name the reader cannot use to grep the log anyway, so the rows
     * that need an exact identity carry the destination hash beside it.
     * <p>The cut falls back to the last word boundary inside the cap when there is
     * one and it still leaves a usable name: a live router named a pool
     * {@code I2PSnark - Cryptography Collection} and the row read {@code Cryptography
     * Collecti}, a word that exists in no log line and no name. Trailing separator
     * punctuation is dropped with the cut, so a name broken after a dash does not end
     * on one.
     *
     * @param nickname the nickname as the client sent it, null for none
     * @return the nickname at most {@link #NICKNAME_MAX} characters, cut on a word
     *         where one fits, or null
     * @since 0.9.72+
     */
    public static String nickname(String nickname) {
        if (nickname == null || nickname.length() <= NICKNAME_MAX) {return nickname;}
        String cut = nickname.substring(0, NICKNAME_MAX);
        int end = cut.length();
        int word = cut.lastIndexOf(' ');
        if (word >= NICKNAME_MIN_KEEP) {end = word;}
        while (end > 0 && (Character.isWhitespace(cut.charAt(end - 1)) ||
                           cut.charAt(end - 1) == '-' || cut.charAt(end - 1) == ',' ||
                           cut.charAt(end - 1) == '.' || cut.charAt(end - 1) == '_')) {
            end--;
        }
        return cut.substring(0, end);
    }

    /**
     * <p>The exclusion sub-list, the one label every selector spells the same way.
     *
     * @param peers the excluded peers, null for none
     * @param count the number excluded
     * @return the label line and the peers on it or bulleted under it, or the
     *         sentence form when there is nothing to name
     */
    public static String excluding(Iterable<Hash> peers, int count) {
        return peerList(peers, EXCLUDING, count);
    }

    /**
     * <p>The form used when a label has no peers to name: a sentence stating the
     * count, with no colon, since nothing follows it. A label line ending in a
     * colon with an empty list under it says nothing, so every label goes
     * through here.
     *
     * @param label the label that has no peers, e.g. "Excluding"
     * @param count the number of peers, normally zero
     * @return "\n* Label N peers"
     */
    private static String noPeers(String label, int count) {
        return "\n* " + label + ' ' + count + " peers";
    }

    /**
     * <p>A labelled peer sub-list, led by its own "\n* " label line.
     *
     * @param peers the peers to show; null is shown as no peers
     * @param label the label to show, e.g. "Excluding"
     * @param count the number of peers the label reports, shown in parentheses;
     *              pass the full size even when a cap truncates the list
     * @return the label line and the peers on it or bulleted under it, or the
     *         sentence form when there is nothing to name
     */
    public static String peerList(Iterable<Hash> peers, String label, int count) {
        return peerList(peers, label, count, 0);
    }

    /**
     * <p>A labelled peer sub-list whose entries are joined by " -&gt; ", for a list
     * whose order is the point - a tunnel's gateway-to-endpoint sequence, for
     * example. Up to {@link #INLINE_LIMIT} entries go on the label's own line; a
     * longer list uses the bulleted sub-list, as many entries per line as the
     * logging guide's width holds, the same shape as {@link #peerList}.
     *
     * @param peers the peers to show, in the order to print them; null is shown
     *              as no peers
     * @param label the label to show, e.g. "Tunnel"
     * @param count the number of peers the label reports, shown in parentheses
     * @return the label line and the hash lines, or the sentence form when there
     *         is nothing to name
     */
    public static String peerListOrdered(Iterable<Hash> peers, String label, int count) {
        if (peers == null) {return noPeers(label, count);}
        StringBuilder sb = new StringBuilder(64);
        // The label's count decides the shape, as it decides the parentheses, so
        // a capped list renders in the shape its size implies.
        boolean inline = count <= INLINE_LIMIT;
        int lineLen = 0;
        int shown = 0;
        for (Hash h : peers) {
            if (h == null) {continue;}
            if (inline) {
                if (shown == 0) {
                    sb.append("\n* ").append(label).append(" (").append(count).append("): ");
                } else {
                    sb.append(" -> ");
                }
                sb.append(hashOf(h));
            } else {
                if (shown == 0) {
                    sb.append("\n* ").append(label).append(" (").append(count).append("):");
                }
                lineLen = appendEntry(sb, lineLen, " -> ", hashOf(h), MAX_BULLET_LINE);
            }
            shown++;
        }
        return shown > 0 ? sb.toString() : noPeers(label, count);
    }

    /**
     * <p>A labelled peer sub-list showing at most {@code maxShown} peers, with the
     * remainder reported as a count so a list bounded only by the netdb cannot
     * emit a line of unbounded length.
     * <p>A list short enough to read on the label's own line is put there, count
     * and names together: {@code * Slow or capped (4): [aaaaaa] [bbbbbb]
     * [cccccc] [dddddd]}. The rendered width decides, not a fixed number, so a
     * long label inlines fewer peers than a short one and either shape stays
     * inside the logging guide's width. Past that point the bulleted sub-list is
     * the easier shape, as many hashes to a line as the guide's width holds.
     *
     * @param peers the peers to show; null is shown as no peers
     * @param label the label to show
     * @param count the number of peers the label reports, shown in parentheses
     * @param maxShown the number of peers to name before the "more" tail; 0 or
     *                 less shows all of them
     * @return the label line and the peers on it or bulleted under it, or the
     *         sentence form when there is nothing to name
     */
    public static String peerList(Iterable<Hash> peers, String label, int count, int maxShown) {
        if (peers == null) {return noPeers(label, count);}
        List<Hash> shown = new ArrayList<>(maxShown > 0 ? maxShown : 16);
        for (Hash h : peers) {
            if (h == null) {continue;}
            if (maxShown > 0 && shown.size() >= maxShown) {break;}
            shown.add(h);
        }
        int n = shown.size();
        if (n == 0) {return noPeers(label, count);}
        int more = count - n;
        // Try the inline shape first and give it up the moment it runs long, so
        // a list of three hundred peers is not built twice to find that out.
        StringBuilder sb = new StringBuilder(96);
        sb.append("\n* ").append(label).append(" (").append(count).append("): ");
        boolean inline = true;
        for (int i = 0; i < n; i++) {
            if (i > 0) {sb.append(' ');}
            appendHash(sb, shown.get(i));
            // The leading newline is not part of the rendered line, the "* " is.
            if (sb.length() - 1 > MAX_BULLET_LINE) {
                inline = false;
                break;
            }
        }
        if (inline && more > 0) {
            sb.append(" (+").append(more).append(" more)");
            // The tail can be what pushes it over, and a wrapped tail under an
            // inline head is neither shape.
            if (sb.length() - 1 > MAX_BULLET_LINE) {inline = false;}
        }
        if (inline) {return sb.toString();}
        sb.setLength(0);
        sb.append("\n* ").append(label).append(" (").append(count).append("):");
        // The tail joins the last line of hashes rather than starting one of its
        // own: it counts the names beside it, and a row of its own reads as a
        // separate item in the list above it. Its width is therefore held back from
        // every entry line, or the line it lands on runs past the page.
        String tail = more > 0 ? " (+" + more + " more)" : "";
        int room = MAX_BULLET_LINE - tail.length();
        int lineLen = 0;
        for (int i = 0; i < n; i++) {
            lineLen = appendEntry(sb, lineLen, " ", hashOf(shown.get(i)), room);
        }
        sb.append(tail);
        return sb.toString();
    }

    /**
     * <p>Append one entry to a bulleted list, opening a new bullet line when the
     * current one is full. A fixed number of entries per line cannot hold the
     * guide's width: sixteen hashes are 144 characters, and the floodfill row's
     * entry lines measured that wide in the live ring while the same class capped
     * its inline lines at 90.
     *
     * @param sb the row being built
     * @param lineLen the rendered width of the line the last entry landed on, 0
     *                before the first entry of the list
     * @param sep the separator between entries, " " for a set, " -&gt; " for a
     *            sequence whose order is the point
     * @param entry the entry as it is printed, already bracketed for a hash
     * @param room the widest a line may be, less any tail that joins its last line
     * @return the rendered width of the line the entry landed on
     */
    private static int appendEntry(StringBuilder sb, int lineLen, String sep, String entry,
                                   int room) {
        if (lineLen > 0 && lineLen + sep.length() + entry.length() <= room) {
            sb.append(sep).append(entry);
            return lineLen + sep.length() + entry.length();
        }
        sb.append(BULLET).append(entry);
        return 2 + entry.length();
    }

    /**
     * <p>One peer hash in the form a log line carries it: bracketed, six characters
     * of Base64, so the console log viewer linkifies it.
     *
     * @param h the peer to name, not null
     * @return the hash as {@code [aaaaaa]}
     */
    private static String hashOf(Hash h) {
        return '[' + h.toBase64().substring(0, 6) + ']';
    }

    /**
     * <p>Append one peer hash in the form a log line carries it: bracketed, six
     * characters of Base64, so the console log viewer linkifies it.
     *
     * @param sb the buffer to append to
     * @param h the peer to name, not null
     */
    private static void appendHash(StringBuilder sb, Hash h) {
        sb.append('[').append(h.toBase64(), 0, 6).append(']');
    }

    /**
     * <p>A flat tally of skip reasons, one {@code label: count} pair per reason,
     * led by its own "\n* " line. No peer hashes - see {@link #peerList} for
     * the grouped form that names them. Pairs share a bullet line until the
     * line would exceed {@link #MAX_BULLET_LINE}, then they wrap onto a new one.
     *
     * @param counts reason to number of peers excluded for it, in the order to
     *               show them; the keys are mapped through the display labels
     * @return "\n* Excluded: N" then the reason pairs on bullet lines, empty if
     *         counts is null or empty
     */
    public static String reasonsTally(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {return "";}
        int total = 0;
        for (Integer c : counts.values()) {
            if (c != null) {total += c.intValue();}
        }
        StringBuilder sb = new StringBuilder(64);
        sb.append("\n* Excluded: ").append(total);
        // the length of the bullet line being built, counting the "* " the
        // console renders, so the wrap decision matches what a reader sees
        int len = 2;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            Integer c = e.getValue();
            if (c == null) {continue;}
            String seg = reasonLabel(e.getKey()) + ": " + c.intValue();
            if (len + seg.length() > MAX_BULLET_LINE) {
                sb.append("\n* ");
                len = 2;
            } else if (len > 2) {
                sb.append(" * ");
                len += 3;
            } else {
                sb.append("\n* ");
                len = 2;
            }
            sb.append(seg);
            len += seg.length();
        }
        return sb.toString();
    }

}
