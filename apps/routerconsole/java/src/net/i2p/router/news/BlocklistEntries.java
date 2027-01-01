package net.i2p.router.news;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.crypto.DirKeyRing;
import net.i2p.crypto.KeyRing;
import net.i2p.crypto.KeyStoreUtil;
import net.i2p.crypto.SigType;
import net.i2p.crypto.SigUtil;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * <p>Data structure and management for I2P router blocklist entries.
 * <p>
 * Represents a signed blocklist containing router identifiers to be
 * blocked or unblocked, with support for cryptographic signature
 * verification and timestamp validation.
 * <p>
 * Provides methods for loading, verifying, and managing blocklist
 * entries with security checks to prevent expired or invalid
 * blocklists. Includes command-line tool for creating signed
 * blocklist files from input text.
 * <p>
 * All String fields may be null to accommodate optional metadata
 * elements in blocklist feeds.
 *
 * @since 0.9.28
 */
public class BlocklistEntries {
    /**
     * <p>List of entries to block.
     * Each entry is an IPv4/IPv6 address or base64 router hash.
     */
    public final List<String> entries;
    /**  <p>List of entries to unblock. */
    public final List<String> removes;
    /**  <p>Signer certificate name. */
    public String signer;
    /**  <p>Signature in type:base64 format. */
    public String sig;
    /**  <p>Updated timestamp as ISO 3339 date string. */
    public String supdated;
    /**  <p>Updated timestamp as milliseconds since epoch. */
    public long updated;
    /**  <p>Whether the blocklist signature has been verified. */
    private boolean verified;
    /**  <p>Maximum number of entries allowed in a blocklist. */
    public static final int MAX_ENTRIES = 2000;
    /** <p>Section name for the router's own entries. */
    private static final String CONTENT_ROUTER = "router";
    /** <p>Maximum future timestamp allowed for blocklist validation (2 days). */
    public static final long MAX_FUTURE = 2*24*60*60*1000L;

    /**
     * <p>Creates a new BlocklistEntries with the specified capacity.
     * @param capacity the initial capacity for the entries list
     */
    public BlocklistEntries(int capacity) {
        entries = new ArrayList<>(capacity);
        removes = new ArrayList<>(4);
    }

    /**
     * <p>Check if the blocklist signature has been verified.
     * @return true if verified, false otherwise
     */
    public synchronized boolean isVerified() {
        return verified;
    }

    /**
     * <p>Verify the blocklist signature.
     * @param ctx the application context
     * @return true if signature is valid, false otherwise
     */
    public synchronized boolean verify(I2PAppContext ctx) {
        if (verified)
            return true;
        if (signer == null || sig == null || supdated == null)
            return false;
        if (updated > ctx.clock().now() + MAX_FUTURE)
            return false;
        Log log = ctx.logManager().getLog(BlocklistEntries.class);
        String[] ss = DataHelper.split(sig, ":", 2);
        if (ss.length != 2) {
            log.error("Blocklist feed bad sig: " + sig);
            return false;
        }
        SigType type = SigType.parseSigType(ss[0]);
        if (type == null) {
            log.error("Blocklist feed bad sig: " + sig);
            return false;
        }
        if (!type.isAvailable()) {
            log.error("Blocklist feed sigtype unavailable: " + sig);
            return false;
        }
        byte[] bsig = Base64.decode(ss[1]);
        if (bsig == null) {
            log.error("Blocklist feed bad sig: " + sig);
            return false;
        }
        Signature ssig;
        try {
            ssig = new Signature(type, bsig);
        } catch (IllegalArgumentException iae) {
            log.error("Blocklist feed bad sig: " + sig);
            return false;
        }

        // look in both install dir and config dir for the signer cert
        KeyRing ring = new DirKeyRing(new File(ctx.getBaseDir(), "certificates"));
        PublicKey pubkey;
        try {
            pubkey = ring.getKey(signer, CONTENT_ROUTER, type);
        } catch (IOException ioe) {
            log.error("Blocklist feed error", ioe);
            return false;
        } catch (GeneralSecurityException gse) {
            log.error("Blocklist feed error", gse);
            return false;
        }
        if (pubkey == null) {
            boolean diff = true;
            try {
                diff = !ctx.getBaseDir().getCanonicalPath().equals(ctx.getConfigDir().getCanonicalPath());
            } catch (IOException ioe) { /* ignored */ }
            if (diff) {
                ring = new DirKeyRing(new File(ctx.getConfigDir(), "certificates"));
                try {
                    pubkey = ring.getKey(signer, CONTENT_ROUTER, type);
                } catch (IOException ioe) {
                    log.error("Blocklist feed error", ioe);
                    return false;
                } catch (GeneralSecurityException gse) {
                    log.error("Blocklist feed error", gse);
                    return false;
                }
            }
            if (pubkey == null) {
                log.error("Unknown signer for blocklist feed: " + signer);
                return false;
            }
        }
        SigningPublicKey spubkey;
        try {
            spubkey = SigUtil.fromJavaKey(pubkey, type);
        } catch (GeneralSecurityException gse) {
            log.error("Blocklist feed bad sig: " + sig, gse);
            return false;
        }
        StringBuilder buf = new StringBuilder(256);
        buf.append(supdated).append('\n');
        for (String s : entries) {
            buf.append(s).append('\n');
        }
        for (String s : removes) {
            buf.append('!').append(s).append('\n');
        }
        byte[] data = DataHelper.getUTF8(buf.toString());
        boolean rv = ctx.dsa().verifySignature(ssig, data, spubkey);
        if (rv) {
            if (log.shouldInfo())
                log.info("Blocklist feed sig ok");
        } else {
            log.error("Blocklist feed sig verify fail: " + signer);
        }
        verified = rv;
        return rv;
    }

    /**
     * <p>BlocklistEntries [-p keystorepw] input.txt keystore.ks you@mail.i2p
     * File format: One entry per line, # starts a comment, ! starts an unblock entry.
     * Single IPv4 or IPv6 address only (no mask allowed), or 44-char base 64 router hash.
     * See MAX_ENTRIES above.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("Usage: BlocklistEntries [-p keystorepw] input.txt keystore.ks you@mail.i2p");
            System.exit(1);
        }
        int st;
        String kspass;
        if (args[0].equals("-p")) {
            kspass = args[1];
            st = 2;
        } else {
            kspass = KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD;
            st = 0;
        }
        String inputFile = args[st++];
        String privateKeyFile = args[st++];
        String signerName = args[st];

        I2PAppContext ctx = new I2PAppContext();
        List<String> elist = new ArrayList<>(16);
        List<String> rlist = new ArrayList<>(4);
        StringBuilder buf = new StringBuilder();
        long now = System.currentTimeMillis();
        String date = RFC3339Date.to3339Date(now);
        buf.append(date).append('\n');
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(inputFile), StandardCharsets.UTF_8));
            String s = null;
            while ((s = br.readLine()) != null) {
                int index = s.indexOf('#');
                if (index == 0)
                    continue;  // comment
                if (index > 0)
                    s = s.substring(0, index);
                s = s.trim();
                if (s.length() < 7) {
                    if (!s.isEmpty())
                        System.err.println("Bad line: " + s);
                    continue;
                }
                if (s.startsWith("!")) {
                    rlist.add(s.substring(1));
                } else {
                    elist.add(s);
                    buf.append(s).append('\n');
                }
            }
        } catch (IOException ioe) {
            System.err.println("load error from " + args[0]);
            ioe.printStackTrace();
            System.exit(1);
        } finally {
            if (br != null) try { br.close(); } catch (IOException ioe) { /* ignored */ }
        }
        if (elist.isEmpty() && rlist.isEmpty()) {
            System.err.println("Signing empty blocklist");
            //System.exit(1);
        }
        if (elist.size() > MAX_ENTRIES) {
            System.err.println("too many blocks, max is " + MAX_ENTRIES);
            System.exit(1);
        }
        for (String s : rlist) {
            buf.append('!').append(s).append('\n');
        }

        SigningPrivateKey spk = null;
        try {
            String keypw = "";
            while (keypw.length() < 6) {
                System.err.print("Enter password for key \"" + signerName + "\": ");
                keypw = DataHelper.readLine(System.in);
                if (keypw == null) {
                    System.err.println("\nEOF reading password");
                    System.exit(1);
                }
                keypw = keypw.trim();
                if (!keypw.isEmpty() && keypw.length() < 6)
                    System.out.println("Key password must be at least 6 characters");
            }
            File pkfile = new File(privateKeyFile);
            PrivateKey pk = KeyStoreUtil.getPrivateKey(pkfile, kspass, signerName, keypw);
            if (pk == null) {
                System.err.println("Private key for " + signerName + " not found in keystore " + privateKeyFile);
                System.exit(1);
            }
            spk = SigUtil.fromJavaKey(pk);
        } catch (GeneralSecurityException gse) {
            System.err.println("Error signing input file '" + inputFile + "'");
            gse.printStackTrace();
            System.exit(1);
        } catch (IOException ioe) {
            System.err.println("Error signing input file '" + inputFile + "'");
            ioe.printStackTrace();
            System.exit(1);
        }
        SigType type = spk.getType();
        byte[] data = DataHelper.getUTF8(buf.toString());
        Signature ssig = ctx.dsa().sign(data, spk);
        if (ssig == null) {
            System.err.println("sign failed");
            System.exit(1);
        }
        String bsig = Base64.encode(ssig.getData());

        // verify
        BlocklistEntries ble = new BlocklistEntries(elist.size());
        ble.entries.addAll(elist);
        ble.removes.addAll(rlist);
        ble.supdated = date;
        ble.signer = signerName;
        ble.sig = type.getCode() + ":" + bsig;
        boolean ok = ble.verify(ctx);
        if (!ok) {
            System.err.println("verify failed");
            System.exit(1);
        }

        System.out.println("  <i2p:blocklist signer=\"" + signerName + "\" sig=\"" + type.getCode() + ':' + bsig + "\">");
        System.out.println("    <updated>" + date + "</updated>");
        for (String e : elist) {
            System.out.println("    <i2p:block>" + e + "</i2p:block>");
        }
        for (String e : rlist) {
            System.out.println("    <i2p:unblock>" + e + "</i2p:unblock>");
        }
        System.out.println("  </i2p:blocklist>");
    }
}
