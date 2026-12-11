package net.i2p.router.startup;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

import net.i2p.I2PAppContext;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>The <code>readme.txt</code> that says what the private key directory holds.
 * The directory is the one place a user has to get right when backing I2P up or
 * moving it, and its contents - one file per destination, plus two backup
 * directories - are not self-explanatory, so the directory describes itself.
 *
 * <p>It is written once, on the first start that finds no readme there, and never
 * overwritten: a reader may have added their own notes.
 *
 * @since 0.9.72+
 */
public class KeyDirReadme {

    /**
     * <p>Name of the file describing the key directory, written in the directory
     * itself so it travels with a backup of it.
     */
    static final String README = "readme.txt";

    /**
     * <p>The lines of the readme, each short enough to read in a terminal. Package
     * visible so a test can pin the width and the names it documents.
     */
    static final String[] TEXT = {
        "I2P private key files",
        "",
        "Every I2P destination this router runs has its own key file, holding",
        "the destination's public keys and its private keys. Those private keys",
        "are what make a destination - and the .b32.i2p address derived from",
        "it - yours, so if the files here are lost, the addresses are lost with",
        "them.",
        "",
        "  " + I2PAppContext.DESTINATIONS_DIR_NAME + "/         one .dat file per destination,",
        "                        named by the tunnel's privKeyFile option",
        "  " + I2PAppContext.DESTINATION_BACKUP_DIR_NAME + "/  a copy of the key file of every",
        "                        destination deleted in the tunnel manager,",
        "                        named <base32 address>.b32.i2p-<time in ms>.dat,",
        "                        kept so an old destination can be brought back",
        "  " + I2PAppContext.KEYSTORE_DIR_NAME + "/             the Java keystores - the HTTPS",
        "                        certificate of the console, I2CP, tunnels that",
        "                        authenticate clients by certificate, and router",
        "                        families",
        "  " + I2PAppContext.IDENTITY_BACKUP_DIR_NAME + "    the router identity this router",
        "                        replaced, its key file and router info, kept",
        "                        until the next rebuild replaces it",
        "",
        "The router's own identity is one level up, in the",
        I2PAppContext.IDENTITY_DIR_NAME + "/ directory - its key file and",
        "the router info built from it. Back up that directory",
        "along with this one.",
        "",
        "The router reads key files by name, so a tunnel config that names a",
        "bare file name finds it in " + I2PAppContext.DESTINATIONS_DIR_NAME + "/.",
        "A tunnel whose key file lives somewhere else names that full path and",
        "its file stays where its owner put it. Do not edit these files by hand,",
        "and delete from " + I2PAppContext.DESTINATION_BACKUP_DIR_NAME + "/ only what you are",
        "sure you will never use again.",
        "",
        "Set the location of this directory with the i2p.dir.keys property.",
    };

    /**
     * <p>Writes the key directory's readme if it is not there yet. Called on every
     * start, so an installation that predates the key directory gets it too.
     *
     * @param ctx the context whose key directory is described
     * @return true if the readme was written
     * @since 0.9.72+
     */
    public static boolean ensure(I2PAppContext ctx) {
        return ensure(ctx.getKeyDir());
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
        try (BufferedWriter w = new BufferedWriter(
                 new OutputStreamWriter(new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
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
    private KeyDirReadme() {}
}
