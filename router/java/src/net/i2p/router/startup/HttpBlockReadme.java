package net.i2p.router.startup;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

import net.i2p.I2PAppContext;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>The <code>readme.txt</code> that says how the HTTP blocklist directory is used.
 * One of its two files is the operator's own - a list of URL text to refuse, in a
 * format nothing else in the data directory explains - and the other is written by
 * the tunnels, so the directory describes both.
 *
 * <p>It is written once, on the first start that finds no readme there, and never
 * overwritten: a reader may have added their own notes.
 *
 * @since 0.9.72+
 */
public class HttpBlockReadme {

    /**
     * <p>Name of the file describing the blocklist directory, written in the directory
     * itself so it travels with a copy of it.
     */
    static final String README = "readme.txt";

    /**
     * <p>The lines of the readme, each short enough to read in a terminal. Package
     * visible so a test can pin the width and the names it documents.
     */
    static final String[] TEXT = {
        "I2P HTTP server tunnel blocklists",
        "",
        "An HTTP server tunnel reads two files from this directory before it",
        "answers a request. The first is yours to edit; the tunnels write the",
        "second.",
        "",
        "  httpblocklist.txt    text to refuse in a request,",
        "                       one entry per line",
        "  blockedclients.txt   the destinations that were refused,",
        "                       written by the tunnels",
        "",
        "Refusing requests",
        "",
        "One entry per line. An entry is plain text, not a regular expression,",
        "and it is matched case-insensitively against the request line - the",
        "method, the path and the version - so /admin/ refuses every request",
        "whose line contains /admin/ in any case.",
        "",
        "A line that is empty, or that starts with #, is ignored. A missing",
        "file, or one with no usable entry, refuses nothing.",
        "",
        "The file is read again when it changes, so an edit takes effect on the",
        "next request - no restart. Every HTTP server tunnel this router runs",
        "reads the same file.",
        "",
        "Blocked destinations",
        "",
        "One base32 destination per line: the clients that were refused, kept",
        "so a client already blocked is not served again. The tunnels add to",
        "this file and stop recording at 512 destinations. Deleting it costs",
        "only that history - the tunnels start recording again on the next",
        "refused request.",
        "",
        "Set the location of this directory with the i2p.dir.httpblock",
        "property. A blocklist named by a full path is used where it is, so a",
        "file kept under version control somewhere else stays there.",
    };

    /**
     * <p>Writes the blocklist directory's readme if it is not there yet. Called on
     * every start, so an installation that predates the directory gets it too.
     *
     * @param ctx the context whose blocklist directory is described
     * @return true if the readme was written
     * @since 0.9.72+
     */
    public static boolean ensure(I2PAppContext ctx) {
        return ensure(ctx.getHttpblockDir());
    }

    /**
     * <p>Writes the readme into one directory, leaving an existing file alone.
     *
     * @param dir the directory to describe
     * @return true if the readme was written
     */
    static boolean ensure(File dir) {
        if (!dir.isDirectory()) {return false;}
        File file = new File(dir, README);
        if (file.isFile()) {return false;}
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                 new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
            for (String line : TEXT) {
                w.write(line);
                w.newLine();
            }
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /**
     * <p>Nothing to construct - this is the readme's text and the one call that writes it.
     */
    private HttpBlockReadme() {}
}
