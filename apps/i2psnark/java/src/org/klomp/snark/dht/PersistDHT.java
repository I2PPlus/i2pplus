package org.klomp.snark.dht;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
/**
 * <p>Retrieve / Store the local DHT in a file.
 *
 * <p>Provides static methods to load and save the DHT routing table to persistent storage.
 * The DHT node list is stored in a simple text format with one node per line.
 *
 * @since 0.9.2
 */
abstract class PersistDHT {
     /**
      * <p>Constructor for subclasses; the load and save helpers in this base class are static.
      */

     PersistDHT() {}


    /**
     * <p>On a routine save, entries older than this (one hour in ms)
     * are dropped; a full save keeps everything.
     */
    private static final long MAX_AGE = 60 * (long) 60 * 1000;

    /**
     * <p>Load the DHT from file, trying the backup if the primary doesn't exist.
     *
     * @param krpc the KRPC instance to load nodes into
     * @param file the primary DHT file
     * @param backupFile may be null
     * @since 0.9.6
     */
    public static synchronized void loadDHT(KRPC krpc, File file, File backupFile) {
        if (file.exists()) loadDHT(krpc, file);
        else if (backupFile != null) loadDHT(krpc, backupFile);
    }

    /**
     * <p>Load the DHT from a single file.
     *
     * @param krpc the KRPC instance to load nodes into
     * @param file the DHT file to load
     */
    public static synchronized void loadDHT(KRPC krpc, File file) {
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(PersistDHT.class);
        int count = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.ISO_8859_1))) {
            String line = null;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("#")) continue;
                try {
                    krpc.heardAbout(new NodeInfo(line));
                    count++;
                    // TODO limit number? this will flush the router's SDS caches
                } catch (IllegalArgumentException iae) {
                    if (log.shouldWarn())
                        log.warn("Reading a DHT entry failed -> Skipping it" +
                                 Log.errorWords(iae));
                } catch (DataFormatException dfe) {
                    if (log.shouldWarn())
                        log.warn("Reading a DHT entry failed -> Skipping it" +
                                 Log.errorWords(dfe));
                }
            }
        } catch (IOException ioe) {
            if (log.shouldWarn() && file.exists())
                log.warn("Reading the DHT file failed -> Starting with no nodes" +
                         "\n* File: " + file + Log.errorWords(ioe));
        }
        if (log.shouldInfo()) log.info("Loaded " + count + " nodes from " + file);
    }

    /**
     * <p>Save the DHT to a file.
     *
     * @param nodes the DHT nodes to save
     * @param saveAll if true, don't check last seen time
     * @param file the file to write to
     */
    public static synchronized void saveDHT(DHTNodes nodes, boolean saveAll, File file) {
        if (nodes.size() <= 0) return;
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(PersistDHT.class);
        int count = 0;
        long maxAge = saveAll ? 0 : I2PAppContext.getGlobalContext().clock().now() - MAX_AGE;
        try (PrintWriter out = new PrintWriter(
                new BufferedWriter(
                        new OutputStreamWriter(
                                new SecureFileOutputStream(file), StandardCharsets.ISO_8859_1)))) {
            out.println("# DHT nodes, format is NID:Hash:Destination:port");
            for (NodeInfo ni : nodes.values()) {
                if (ni.lastSeen() < maxAge) continue;
                // DHTNodes shouldn't contain us, if that changes check here
                out.println(ni.toPersistentString());
                count++;
            }
            if (out.checkError()) throw new IOException("Failed write to " + file);
        } catch (IOException ioe) {
            if (log.shouldWarn())
                log.warn("Writing the DHT file failed -> The nodes are not saved" +
                         "\n* File: " + file + Log.errorWords(ioe));
        }
        if (log.shouldInfo()) log.info("Wrote " + count + " nodes to " + file);
    }
}
