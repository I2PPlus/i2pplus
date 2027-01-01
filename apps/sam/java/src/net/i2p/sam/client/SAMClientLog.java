package net.i2p.sam.client;

import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;

/**
 * <p>The log forms the two SAM client tools share.
 * <p>
 * Both tools read destinations as text off the SAM stream and name them in a row, so
 * the one form lives here rather than in each tool. Nothing in this class holds state.
 */
class SAMClientLog {

    /**
     * <p>Creates the holder of the shared forms - nothing to configure.
     */
    SAMClientLog() {
    }

    /** <p>How a row names a reported destination with no hash to name it by. */
    static final String DEST_UNKNOWN = "[unknown]";

    /**
     * <p>A destination the SAM server reported, named in the one form the console log
     * links to a destination - its hash in short base32, in brackets.
     * <p>
     * The name arrives as text on the SAM stream and is often a placeholder, so the
     * fallback says so instead of printing a prefix of a 450-character address, which
     * is dead text in the log viewer.
     * <p>
     * Package-visible and static so the form can be tested without a session.
     *
     * @param dest the destination as the SAM server reported it, may be null
     * @return e.g. {@code [tc73n4ki]}, {@code [unknown]} when the name is not a
     *         destination string
     * @since 0.9.72+
     */
    static String destinationLabel(String dest) {
        if (dest == null || dest.isEmpty()) {
            return DEST_UNKNOWN;
        }
        try {
            String b32 = new Destination(dest).calculateHash().toShortBase32();
            return b32 != null ? '[' + b32 + ']' : DEST_UNKNOWN;
        } catch (DataFormatException | IllegalStateException e) {
            // not a destination string, or its keys are not set, so there is no hash
            return DEST_UNKNOWN;
        }
    }
}
