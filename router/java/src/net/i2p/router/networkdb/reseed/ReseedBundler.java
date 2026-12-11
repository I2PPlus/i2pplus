package net.i2p.router.networkdb.reseed;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.util.VersionComparator;

/**
 * <p>Copy a random selection of 'count' router infos from configDir/netDb
 * to 'toDir'. Skip your own router info, and old, hidden, unreachable, and
 * introduced routers, and those from bad countries.
 * <p>
 * Much easier than the one in installer/tools since we have a running router.
 * <p>
 * Caller must delete file when done.
 *
 * @since 0.9.19 modified from BundleRouterInfos in installer/tools,
 *        moved from routerconsole to net.i2p.router.networkdb.reseed in 0.9.34
 */
public class ReseedBundler {

    /** <p>The router building the bundle. */
    private final RouterContext _context;
    /** <p>Start of a router info file's name. */
    private static final String ROUTERINFO_PREFIX = "routerInfo-";
    /** <p>End of a router info file's name. */
    private static final String ROUTERINFO_SUFFIX = ".dat";
    /** <p>Fewest routers that make a bundle worth reseeding with. */
    private static final int MINIMUM = 200;
    /** <p>Oldest router version included in a bundle. */
    private static final String MIN_VERSION = "0.9.64";

    /**
     * <p>Holds the router context used for netDb lookups and temp file access.
     *
     * @param ctx the router context used to reach netDb, commSystem, and the temp directory
     */
    public ReseedBundler(RouterContext ctx) {
        _context = ctx;
    }


    /**
     * <p>Create a zip file with
     * a random selection of 'count' router infos from configDir/netDb
     * to 'toDir'. Skip your own router info, and old, hidden, unreachable, and
     * introduced routers, and those from bad countries.
     * <p>
     * The file will be in the temp directory. Caller must move or delete.
     *
     * @param count how many router infos to bundle; at least MINIMUM are required unless fewer qualify
     * @return the freshly written zip in the router temp directory, which the caller must move or delete
     * @throws IOException if no eligible router infos were found, if fewer than the requested count qualified,
     *                     or if the temp file could not be written
     */
    @SuppressWarnings("PMD.AvoidThrowingNewInstanceOfSameException")
    public File createZip(int count) throws IOException {
        Hash me = _context.routerHash();
        int copied = 0;
        long tooOld = System.currentTimeMillis() - 8*60*60*1000L; // 8 hours
        List<RouterInfo> infos = new ArrayList<>(_context.netDb().getRouters());
        // IP to router hash
        Map<String, Hash> ipMap = new HashMap<>(count);
        List<RouterInfo> toWrite = new ArrayList<>(count);
        Collections.shuffle(infos);
        for (RouterInfo ri : infos) {
            if (copied >= count)
                break;
            Hash key = ri.getIdentity().calculateHash();
            if (key.equals(me)) {
                continue;
            }

            if (ri.getPublished() > tooOld)
                continue;
            if (ri.getCapabilities().contains("U"))
                continue;
            if (ri.getCapabilities().contains("K"))
                continue;
            if (ri.getCapabilities().contains("L"))
                continue;
            if (ri.getCapabilities().contains("H"))
                continue;
            if (!ri.getCapabilities().contains("R"))
                continue;
            if (VersionComparator.comp(ri.getVersion(), MIN_VERSION) < 0)
                continue;
            Collection<RouterAddress> addrs = ri.getAddresses();
            if (addrs.isEmpty())
                continue;

            boolean hasIntro = false;
            boolean hasIPv4 = false;
            boolean dupIP = false;
            for (RouterAddress addr : addrs) {
                String style = addr.getTransportStyle();
                if (("SSU".equals(style) || "SSU2".equals(style)) && addr.getOption("itag0") != null) {
                    hasIntro = true;
                    break;
                }
                String host = addr.getHost();
                if (host != null && host.contains(".")) {
                    hasIPv4 = true;
                    Hash old = ipMap.put(host, key);
                    if (old != null && !old.equals(key)) {
                        dupIP = true;
                        break;
                    }
                }
            }
            if (dupIP)
                continue;
            if (hasIntro)
                continue;
            if (!hasIPv4)
                continue;
            if (_context.commSystem().isInStrictCountry(ri))
                continue;

            toWrite.add(ri);
            copied++;
        }

        if (toWrite.isEmpty())
            throw new IOException("No router infos to include. Reseed yourself first.");
        if (toWrite.size() < Math.min(count, MINIMUM))
            throw new IOException("Not enough RouterInfos to include -> Wanted " + count +
                                  " but only found " + toWrite.size() + " valid RouterInfos. Please try again later.");

        File rv = new File(_context.getTempDir(), "genreseed-" + _context.random().nextInt() + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(rv)))) {
            for (RouterInfo ri : toWrite) {
                String name = getRouterInfoName(ri.getIdentity().calculateHash());
                ZipEntry entry = new ZipEntry(name);
                entry.setTime(ri.getPublished());
                zip.putNextEntry(entry);
                ri.writeBytes(zip);
                zip.closeEntry();
            }
        } catch (DataFormatException dfe) {
            if (!rv.delete())
                _context.logManager().getLog(ReseedBundler.class).warn("Failed to delete temp zip file " + rv.getName());
            IOException ioe = new IOException(dfe.getMessage());
            ioe.initCause(dfe);
            throw ioe;
        } catch (IOException ioe) {
            if (!rv.delete())
                _context.logManager().getLog(ReseedBundler.class).warn("Failed to delete temp zip file " + rv.getName());
            throw ioe;
        }
        return rv;
    }

    /**
     * <p>Copied/modded from PersistentDataStore.
     *
     * @param hash the router's hash
     * @return the router info name
     */
    private static String getRouterInfoName(Hash hash) {
        String b64 = hash.toBase64();
        return ROUTERINFO_PREFIX + b64 + ROUTERINFO_SUFFIX;
    }
}
