package net.i2p.router.dummy;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.I2NPMessageHandler;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.stat.RateConstants;
import net.i2p.util.Log;

/**
 * <p>Hacked up in-VM comm system for talking between contexts within the same Java
 * virtual machine.  It doesn't  generate any routerAddresses, but instead tracks
 * the peers through a singleton.  It cannot connect to anything outside of its
 * own Java VM.  It does not implement TCP, UDP, and therefore no NTCP or SSU.
 * Currently, the comm system doesn't even inject any lag, though it could (later).
 * It does honor the standard transport stats though, but no TCP or UDP specific
 * ones (since UDP and TCP are not implemented).
 * <p>
 * Typically, VMCommSystem is enabled by developers when it is desirable to
 * test the router without enabling a real comm system.  For a variety of
 * testing purposes, it can be advantageous to start the router in a mode
 * where contact with the actual network is disabled.
 * <p>
 * VMCommSystem can be enabled with the following setting in the
 * {@code router.config} file:
 * <p>
 * {@code i2p.vmCommSystem}=true
 * <p>
 * FOR DEBUGGING AND LOCAL TESTING ONLY.
 */
public class VMCommSystem extends CommSystemFacade {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The router this transport serves. */
    private final RouterContext _context;
    /** <p>XDH factory kept for the tests. */
    private final X25519KeyFactory _xdhThread;

    /**
     * <p>Mapping from Hash to VMCommSystem for all routers hooked together.
     */
    private static Map<Hash, VMCommSystem> _commSystemFacades = Collections.synchronizedMap(new HashMap<>(16));
    /**
     * <p>Create a comm system.
     *
     * @param context the router context
     */
    public VMCommSystem(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(VMCommSystem.class);
        _context.statManager().createFrequencyStat("transport.sendMessageFailureFrequency", "How often do we fail to send messages?", "Transport", new long[] { RateConstants.ONE_MINUTE });
        _context.statManager().createRequiredRateStat("transport.sendMessageSize", "Size of sent messages (bytes)", "Transport", new long[] { RateConstants.ONE_MINUTE });
        _context.statManager().createRequiredRateStat("transport.receiveMessageSize", "Size of received messages (bytes)", "Transport", new long[] { RateConstants.ONE_MINUTE });
        _context.statManager().createRequiredRateStat("transport.sendProcessingTime", "Time to process and send a message (ms)", "Transport", new long[] { RateConstants.ONE_MINUTE });
        // we do NOT start the thread, all keys will be generated inline
        _xdhThread = new X25519KeyFactory(context);
    }

    /**
     * <p>Factory for making X25519 key pairs.
     * @return the XDHE factory
     * @since 0.9.49 so some tests don't NPE
     */
    @Override
    public X25519KeyFactory getXDHFactory() { return _xdhThread; }
    /** <p>Return the count of active peers. */
    public int countActivePeers() { return Math.max(_commSystemFacades.size() - 1, 0); }
    /**
     * <p>Return the count of active send peers.
     * @return the number of peers in the map other than this router
     */
    public int countActiveSendPeers()  { return Math.max(_commSystemFacades.size() - 1, 0); }
    /** <p>Return whether established. */
    public boolean isEstablished(Hash peer) { return _commSystemFacades.containsKey(peer); }

    /**
     * <p>Always false, the VM transport never disconnects.
     *
     * @since 0.9.71+
     */
    public boolean wasFailsafeClosed(Hash peer, long withinMs) {return false;}
    /** <p>Return the established. */

    public List<Hash> getEstablished() {
        List<Hash> rv;
        synchronized (_commSystemFacades) {
            rv = new ArrayList<>(_commSystemFacades.keySet());
        }
        Hash us = _context.routerHash();
        if (us != null)
            rv.remove(us);
        return rv;
    }

    /**
     * <p>The router wants us to send the given message to the peer.  Do so, or fire
     * off the failing job.
     */
    public void processMessage(OutNetMessage msg) {
        Hash peer = msg.getTarget().getIdentity().getHash();
        VMCommSystem peerSys = _commSystemFacades.get(peer);

        long now = _context.clock().now();
        // Recorded here or the send interval below is now - 0, i.e. 56 years, and
        // every transport.sendMessageSize sample gets bucketed in the year 2026+.
        msg.beginSend();
        long sendTime = now - msg.getSendBegin();

        boolean sendSuccessful = false;

        if (peerSys == null) {
            _context.jobQueue().addJob(msg.getOnFailedSendJob());
            _context.statManager().updateFrequency("transport.sendMessageFailureFrequency");
            _context.profileManager().messageFailed(msg.getTarget().getIdentity().getHash(), "vm");
        } else {
            _context.jobQueue().addJob(msg.getOnSendJob());
            _context.profileManager().messageSent(msg.getTarget().getIdentity().getHash(), "vm", sendTime, msg.getMessageSize());
            byte[] data = new byte[msg.getMessageSize()];
            msg.getMessageData(data);
            _context.statManager().addRateData("transport.sendMessageSize", data.length, sendTime);

            peerSys.receive(data, _context.routerHash());
            //_context.jobQueue().addJob(new SendJob(peerSys, msg.getMessage(), _context));
            sendSuccessful = true;
        }

        I2NPMessage dmsg = msg.getMessage();
        String type = dmsg.getClass().getName();
        _context.messageHistory().sendMessage(type, dmsg.getUniqueId(), dmsg.getMessageExpiration(), msg.getTarget().getIdentity().getHash(), sendSuccessful, null);

        msg.discardData();

        _context.statManager().addRateData("transport.sendProcessingTime", msg.getLifetime(), msg.getLifetime());
    }

    /** <p>Delivers a message received from another router. */
    private class ReceiveJob extends JobImpl {
        /** <p>The sender's hash. */
        private Hash _from;
        /** <p>The message bytes. */
        private byte[] _msg;
        /** <p>The receiving router's context. */
        private RouterContext _ctx;
        /**
         * <p>Holds a message to deliver to a job.
         *
         * @param from the hash of the sending router
         * @param msg the message bytes
         * @param us the local router context
         */
        public ReceiveJob(Hash from, byte[] msg, RouterContext us) {
            super(us);
            _ctx = us;
            _from = from;
            _msg = msg;
            // bah, ueberspeed!
            getTiming().setStartAfter(us.clock().now());
        }
        /** <p>Execute the job. */
        public void runJob() {
            I2NPMessageHandler handler = new I2NPMessageHandler(_ctx);
            try {
                I2NPMessage msg = handler.readMessage(_msg);
                int size = _msg.length;
                _ctx.profileManager().messageReceived(_from, "vm", 1, size);
                _ctx.statManager().addRateData("transport.receiveMessageSize", size, 1);

                _ctx.inNetMessagePool().add(msg, null, _from, 0);
            } catch (I2NPMessageException e) {
                _log.error("Error reading/formatting a VM message? Something is not right", e);
            }
        }
        /** <p>Return the name. */
        public String getName() { return "Receive Message"; }
    }

    /**
     * <p>We send messages between comms as bytes so that we strip any router-local
     * info.  For example, a router tags the # attempts to send through a
     * leaseSet, what type of tunnel a tunnelId is bound to, etc.
     * @param message the serialized I2NP message bytes to hand to the receive job
     * @param fromPeer the hash of the peer the bytes came from, used for profile accounting
     */
    public void receive(byte[] message, Hash fromPeer) {
        _context.jobQueue().addJob(new ReceiveJob(fromPeer, message, _context));
    }
    /** <p>Shut down and release resources. */

    public void shutdown() {
        _commSystemFacades.remove(_context.routerHash());
    }
    /** <p>Start up and initialize. */

    public void startup() {
        _commSystemFacades.put(_context.routerHash(), this);
    }
    /** <p>Restart the service. */

    public void restart() {
        _commSystemFacades.remove(_context.routerHash());
        _commSystemFacades.put(_context.routerHash(), this);
    }

    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {
        out.write("<p class=\"infohelp vmcomm\">Router is running without transports: <i>i2p.vmCommSystem=true</i></p>");
    }

    /**
     * <p>No transports, so no IPs to reverse-resolve.
     * @since 0.9.71+
     */
    @Override
    public boolean enableReverseLookups() {return false;}
}
