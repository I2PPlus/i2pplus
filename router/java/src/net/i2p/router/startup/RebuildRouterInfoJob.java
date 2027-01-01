package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Properties;
import net.i2p.data.DataFormatException;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.startup.LoadRouterInfoJob.KeyData;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>This used be called from {@link StartAcceptingClientsJob} but is now disabled.
 * It is still called once from {@link LoadRouterInfoJob} (but not run as a Job).
 * <p>
 * The following comments appear to be incorrect...
 * it rebuilds if the {@code router.info} file does not exist.
 * There is no check for a {@code router.info.rebuild} file.
 * <p>
 * If the file {@code router.info.rebuild} exists, rebuild the router info and republish.
 * This is useful for dhcp or other situations where the router addresses change -
 * simply create the {@code router.info.rebuild} file after modifying {@code router.config} and within
 * 45 seconds (the current check frequency), the router info will be rebuilt with new
 * addresses and stats, as well as a new version, then republished.  Afterwards, the
 * {@code router.info.rebuild} file is deleted.
 * <p>
 * The identity files - {@code router.info} and {@code router.keys.dat} - are in the
 * identity directory, {@code routerId/} by default, and so is that flag file.
 */
class RebuildRouterInfoJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;


    /**
     * <p>Creates the job and opens its log.
     *
     * @param context router context, handed to the JobImpl superclass and used for the log
     */
    public RebuildRouterInfoJob(RouterContext context) {
        super(context);
        _log = context.logManager().getLog(RebuildRouterInfoJob.class);
    }

    /**
     * <p>Name of this job.
     *
     * @return the fixed descriptive name {@code "Rebuild RouterInfo"} of this job
     */
    @Override
    public String getName() { return "Rebuild RouterInfo"; }

    /**
     * <p>Not used; rebuilding is now triggered from LoadRouterInfoJob.
     */
    @Override
    public void runJob() {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Rebuild with default settings.
     */
    void rebuildRouterInfo() {
        rebuildRouterInfo(true);
    }

    /**
     * <p>Rebuild the router info and keys.
     *
     * @param alreadyRunning carried along on the recursive retries but never read
     */
    void rebuildRouterInfo(boolean alreadyRunning) {
        if (_log.shouldDebug())
            _log.debug("Rebuilding the new RouterInfo");
        RouterInfo info = null;
        File infoFile = CreateRouterInfoJob.infoFile(getContext());
        File keyFile = CreateRouterInfoJob.identityFile(getContext(), CreateRouterInfoJob.KEYS_FILENAME);
        File keyFile2 = CreateRouterInfoJob.keysFile(getContext());

        if (keyFile2.exists() || keyFile.exists()) {
            // ok, no need to rebuild a brand new identity, just update what we can
            RouterInfo oldinfo = getContext().router().getRouterInfo();
            if (oldinfo == null) {
                try {
                    KeyData kd = LoadRouterInfoJob.readKeyData(keyFile, keyFile2);
                    info = new RouterInfo();
                    info.setIdentity(kd.routerIdentity);
                } catch (DataFormatException e) {
                    _log.log(Log.CRIT, "Error reading in the key data from " + keyFile.getAbsolutePath(), e);
                    keyFile.delete();
                    keyFile2.delete();
                    rebuildRouterInfo(alreadyRunning);
                    return;
                } catch (IOException e) {
                    _log.log(Log.CRIT, "Error reading in the key data from " + keyFile.getAbsolutePath(), e);
                    keyFile.delete();
                    keyFile2.delete();
                    rebuildRouterInfo(alreadyRunning);
                    return;
                }
            } else {
                // Make a new RI from the old identity, or else info.setAddresses() will throw an ISE
                info = new RouterInfo(oldinfo);
            }

            try {
                info.setAddresses(getContext().commSystem().createAddresses());
                Properties stats = getContext().statPublisher().publishStatistics(info.getHash());
                info.setOptions(stats);
                // info.setPeers(new HashSet()); // this would have the trusted peers
                info.setPublished(CreateRouterInfoJob.getCurrentPublishDate(getContext()));

                info.sign(getContext().keyManager().getSigningPrivateKey());
            } catch (DataFormatException dfe) {
                _log.log(Log.CRIT, "Error rebuilding the new RouterInfo", dfe);
                return;
            }

            if (!info.isValid()) {
                _log.log(Log.CRIT, "RouterInfo we just built is INVALID\n* " + info);
                return;
            }

            synchronized (getContext().router().routerInfoFileLock) {
                try (FileOutputStream fos = new SecureFileOutputStream(infoFile)) {
                    info.writeBytes(fos);
                } catch (DataFormatException dfe) {
                    _log.log(Log.CRIT, "Error rebuilding the RouterInfo", dfe);
                } catch (IOException ioe) {
                    _log.log(Log.CRIT, "Error writing out the rebuilt RouterInfo", ioe);
                }
            }

        } else {
            if (_log.shouldWarn())
                _log.warn("Private key file deleted -> Rebuilding a brand new router identity" +
                          " * File: " + keyFile.getAbsolutePath());
            // this proc writes the keys and info to the file as well as builds the latest and greatest info
            CreateRouterInfoJob j = new CreateRouterInfoJob(getContext(), null);
            synchronized (getContext().router().routerInfoFileLock) {
                info = j.createRouterInfo();
            }
        }

        //MessageHistory.initialize();
        getContext().router().setRouterInfo(info);
        if (_log.shouldInfo())
            _log.info("RouterInfo rebuilt -> Stored at " + infoFile + " * RouterInfo:" + info);
    }

}
