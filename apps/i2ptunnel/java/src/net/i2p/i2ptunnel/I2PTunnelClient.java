/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.IOException;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.StringTokenizer;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import net.i2p.I2PException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.EventDispatcher;
import net.i2p.util.PortMapper;

/**
 * <p>Standard I2P client tunnel that forwards local TCP connections to I2P destinations.
 * <p>
 * Listens on a local port and creates I2P connections to configured
 * destinations when clients connect. Supports multiple destinations with
 * random selection, configurable read timeouts, and port mapping
 * for services like SMTP and POP.
 * <p>
 * Handles destination resolution, connection management, and data forwarding
 * between local client socket and remote I2P destination.
 */
public class I2PTunnelClient extends I2PTunnelClientBase {

    /**
     * <p>List of Destination objects that we point at.
     * @deprecated why protected? Is anybody using out-of-tree? Protected from the beginning (2004)
     */
    @Deprecated
    protected List<Destination> dests;

    /**
     * <p>Replacement for dests.
     */
    private final List<I2PSocketAddress> _addrs;
    /**
     * <p>No read timeout, -1. The protocol is unknown here, so the application is
     * assumed to have its own timeout mechanism.
     */
    private static final long DEFAULT_READ_TIMEOUT = -1;
    /**
     * <p>
     * Idle timeout in milliseconds for I2P socket reads on new connections. &le; 0 means no timeout.
     */
    protected long readTimeout = DEFAULT_READ_TIMEOUT;
    /** <p>The thread running the tunnel's socket loop. */
    private InternalSocketRunner _isr;

    /**
     * <p>Create a standard client tunnel listening on localPort, forwarding to the
     * given destinations.
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call {@link #startRunning()} for that.
     *
     * @param localPort if 0, use any port, get actual port selected with getLocalPort()
     * @param destinations peers we target, comma- or space-separated. Since 0.9.9, each dest may be appended with :port
     * @param l the logging instance
     * @param ownDest whether to use an owned destination
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the I2PTunnel instance, supplying the context and listen host
     * @param pkf the path to a persistent private key file, or null to generate one
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelClient(int localPort, String destinations, Logging l,
                           boolean ownDest, EventDispatcher notifyThis,
                           I2PTunnel tunnel, String pkf) throws IllegalArgumentException {
        super(localPort, ownDest, l, notifyThis,
              "Standard client on " + tunnel.listenHost + ':' + localPort,
              tunnel, pkf);

        _addrs = new ArrayList<>(1);
        dests = new ArrayList<>(1);
        buildAddresses(destinations);

        if (_addrs.isEmpty()) {
            l.log("No valid target destinations found");
            notifyEvent("openClientResult", "error");
            // Nothing is listening for the above event, so it's useless
            // Maybe figure out where to put a waitEventValue("openClientResult") ??
            // In the meantime, let's do this the easy way

            throw new IllegalArgumentException("No valid target destinations found");
        }

        setName("Client." + getLocalPort());
        notifyEvent("openClientResult", "ok");
    }

    /**
     * <p>Parse the destination list from config.
     *
     * @param destinations comma or space separated destinations, ignored if null
     * @since 0.9.9 moved from constructor
     */
    private void buildAddresses(String destinations) {
        if (destinations == null)
            return;
        StringTokenizer tok = new StringTokenizer(destinations, ", ");
        synchronized(_addrs) {
            _addrs.clear();
            while (tok.hasMoreTokens()) {
                String destination = tok.nextToken();
                try {
                    // Try to resolve here but only log if it doesn't.
                    // Note that b32 _addrs will often not be resolvable at instantiation time.
                    // We will try again to resolve in clientConnectionRun()
                    I2PSocketAddress addr = new I2PSocketAddress(destination);
                    _addrs.add(addr);
                    if (addr.isUnresolved()) {
                        String name = addr.getHostName();
                        if (name.length() == 60 && name.endsWith(".b32.i2p"))
                            l.log("▲ Warning - Could not resolve " + name +
                                  ", perhaps it is not up, will retry when connecting.");
                        else
                            l.log("▲ Warning - Could not resolve " + name +
                                  ", you must add it to your addressbook for it to work.");
                    } else {
                        dests.add(addr.getAddress());
                    }
                } catch (IllegalArgumentException iae) {
                     l.log("✖ Bad destination " + destination + " - " + iae);
                }
            }
        }
    }

    /**
     * <p>Set the read idle timeout for newly-created connections (in
     * milliseconds).  After this time expires without data being reached from
     * the I2P network, the connection itself will be closed.
     * <p>
     * Less than or equal to 0 means forever.
     * Default -1 (forever) as of 0.9.36 for standard tunnels,
     * but extending classes may override.
     * Prior to that, default was 5 minutes, but did not work
     * due to streaming bugs.
     * <p>
     * Applies only to future connections;
     * calling this does not affect existing connections.
     *
     * @param ms the idle timeout in ms; zero or negative means forever
     */
    public void setReadTimeout(long ms) { readTimeout = ms; }

    /**
     * <p>Get the read idle timeout for newly-created connections (in
     * milliseconds).
     * <p>
     * Less than or equal to 0 means forever.
     * Default -1 (forever) as of 0.9.36 for standard tunnels,
     * but extending classes may override.
     * Prior to that, default was 5 minutes, but did not work
     * due to streaming bugs.
     *
     * @return the idle timeout in ms; zero or negative means forever
     */
    public long getReadTimeout() { return readTimeout; }

    /**
     * <p>Execute a runnable task, running inline when there is no runner pool to
     * avoid creating unnecessary threads, otherwise handing it to the pool.
     *
     * @param task the Thread task to execute
     * @return true if the task went to the pool and may still be running, in
     * which case the runner owns the sockets it was given
     * @since 0.9.72+
     */
    private boolean executeTask(Thread task) {
        ThreadPoolExecutor tpe = _executor;
        if (tpe != null) {
            tpe.execute(task);
            return true;
        }
        task.run();
        return false;
    }

    /**
     * <p>Handles an incoming local socket by selecting a remote destination and forwarding data.
     */
    protected void clientConnectionRun(Socket s) {
        I2PSocket i2ps = null;
        boolean handedOff = false;
        try {
            I2PSocketAddress addr = pickDestination();
            if (addr == null) {throw new UnknownHostException("No valid destination configured");}
            Destination clientDest = addr.getAddress();
            if (clientDest == null) {throw new UnknownHostException("Could not resolve " + addr.getHostName());}
            int port = addr.getPort();
            i2ps = createI2PSocket(clientDest, port);
            i2ps.setReadTimeout(readTimeout);
            I2PTunnelRunner t = new I2PTunnelRunner(s, i2ps, sockLock, null, null, mySockets,
                                (I2PTunnelRunner.FailCallback) null);
            t.setExecutor(_executor);
            // Execute task (inline when there is no runner pool)
            handedOff = executeTask(t);
        } catch (IOException ex) {
            if (_log.shouldWarn()) {
                _log.warn("Cannot reach the target -> Dropping the client connection" +
                          "\n* Port: " + getLocalPort() + " * Reason: " + DataHelper.messageOf(ex));
            }
        } catch (I2PException ex) {
            if (_log.shouldWarn()) {
                _log.warn("Cannot reach the target -> Dropping the client connection" +
                          "\n* Port: " + getLocalPort() + " * Reason: " + DataHelper.messageOf(ex));
            }
        } catch (RejectedExecutionException ree) {
            // The pool was saturated after the tunnel admitted this connection, so
            // no runner will ever see these sockets -> the finally below closes them.
            if (_log.shouldWarn())
                _log.warn("Dropping the client connection -> Runner pool saturated" +
                          "\n* Port: " + getLocalPort());
        } finally {
            // The runner closes both sockets when it ends, so ownership of them
            // travels with the task. Closing here after an async hand-off tore the
            // connection down before the runner had even started: the client saw
            // EOF with no greeting at all, and the runner died on the closed
            // socket's null streams.
            if (!handedOff) {
                closeSocket(s);
                if (i2ps != null) {
                    try {i2ps.close();}
                    catch (IOException ioe) { /* ignored */ }
                    synchronized (sockLock) {mySockets.remove(i2ps);}
                }
            }
        }
    }

    /**
     * <p>Picks one of the configured targets at random.
     *
     * @return the address to connect to, null if none is set
     */
    private final I2PSocketAddress pickDestination() {
        synchronized(_addrs) {
            int size = _addrs.size();
            if (size <= 0) {
                if (_log.shouldError()) {_log.error("Picking a client destination -> No targets configured");}
                return null;
            }
            if (size == 1) {return _addrs.get(0);}  // skip the rand in the most common case
            int index = _context.random().nextInt(size);
            return _addrs.get(index);
        }
    }

    /**
     * <p>Update the dests then call super.
     *
     * @since 0.9.9
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel) {return;}
        Properties props = tunnel.getClientOptions();
        // see TunnelController.setSessionOptions()
        String targets = props.getProperty("targetDestination");
        buildAddresses(targets);
        super.optionsUpdated(tunnel);
    }

    /**
     * <p>Actually start working on incoming connections.
     * Overridden to register with port mapper.
     *
     * @since 0.9.27
     */
    @Override
    public void startRunning() {
        super.startRunning();
        if (open) {
            I2PSocketAddress addr = pickDestination();
            if (addr != null) {
                String svc = null;
                String hostname = addr.getHostName();
                if ("smtp.postman.i2p".equals(hostname)) {svc = PortMapper.SVC_SMTP;}
                else if ("pop.postman.i2p".equals(hostname)) {svc = PortMapper.SVC_POP;}
                if (svc != null) {
                    _isr = new InternalSocketRunner(this);
                    _isr.start();
                    _context.portMapper().register(svc, getTunnel().listenHost, getLocalPort());
                }
            }
        }
    }

    /**
     * <p>Overridden to unregister with port mapper.
     *
     * @since 0.9.27
     */
    @Override
    public boolean close(boolean forced) {
        int port = getLocalPort();
        int reg = _context.portMapper().getPort(PortMapper.SVC_SMTP);
        if (reg == port) {
            _context.portMapper().unregister(PortMapper.SVC_SMTP);
        }
        reg = _context.portMapper().getPort(PortMapper.SVC_POP);
        if (reg == port) {
            _context.portMapper().unregister(PortMapper.SVC_POP);
        }
        boolean rv = super.close(forced);
        if (_isr != null) {
            _isr.stopRunning();
        }
        return rv;
    }
}
