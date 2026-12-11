package net.i2p.router.startup;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

import net.i2p.I2PAppContext;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>The <code>readme.txt</code> that says what the identity directory holds and what
 * copying or removing it does. The two files in it are the whole of the router's
 * identity, and an operator is meant to handle that directory as one thing, so the
 * directory says so.
 *
 * <p>It is written once, on the first start that finds no readme there, and never
 * overwritten: a reader may have added their own notes.
 *
 * @since 0.9.72+
 */
public class IdentityDirReadme {

    /**
     * <p>Name of the file describing the identity directory, written in the directory
     * itself so it travels with a copy of the identity.
     */
    static final String README = "readme.txt";

    /**
     * <p>The lines of the readme, each short enough to read in a terminal. Package
     * visible so a test can pin the width and the names it documents.
     */
    static final String[] TEXT = {
        "The router's own identity",
        "",
        "Two files make this router the peer every other router knows:",
        "",
        "  router.keys.dat   the router's private and public keys -",
        "                    the secret half, and the only one of the",
        "                    two that cannot be rebuilt",
        "  router.info       what the router publishes: that identity,",
        "                    its addresses and its statistics, signed",
        "                    with the key file's signing key",
        "",
        "The router's address is the hash of the identity in those",
        "files. Nothing else here is part of it: the tunnel and client",
        "destinations have their own keys under PrivateKeys/, and the",
        "network database holds other routers' router infos.",
        "",
        "Copying this directory moves the identity. Copy it, whole, to",
        "another installation before that installation's first start,",
        "and that installation is this router - same address, same",
        "tunnels, same eepsite.",
        "",
        "Removing it forces a new identity. The router builds itself",
        "keys and a router info on the next start, so its address",
        "changes. The destinations under PrivateKeys/ keep their own",
        "addresses, since their keys are separate. The router keeps",
        "one copy of what it replaced, in",
        "PrivateKeys/router-keys-backup/, until the next rebuild.",
        "",
        "Back up router.keys.dat somewhere off this machine. If it is",
        "lost, the router's address is lost with it. router.info is",
        "rewritten on every start, so the key file is the one that has",
        "to be copied.",
        "",
        "The transports' replay state - connectionTag.keys and",
        "ssu2tokens.txt - stays one level up. It belongs to the",
        "identity that wrote it, and a router that gets a new identity",
        "drops it.",
        "",
        "Set the location of this directory with the i2p.dir.identity",
        "property, for a router that keeps its identity on a mount only",
        "it can reach.",
    };

    /**
     * <p>Writes the identity directory's readme if it is not there yet. Called on every
     * start, so an installation that predates the directory gets it too.
     *
     * @param ctx the context whose identity directory is described
     * @return true if the readme was written
     * @since 0.9.72+
     */
    public static boolean ensure(I2PAppContext ctx) {
        return ensure(ctx.getIdentityDir());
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
    private IdentityDirReadme() {}
}
