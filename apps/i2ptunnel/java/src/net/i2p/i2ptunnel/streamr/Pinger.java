package net.i2p.i2ptunnel.streamr;

import net.i2p.I2PAppContext;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;

/**
 * <p>
 * Connectivity tester that pings streamr destinations at regular intervals to monitor network status.
 */
public class Pinger implements Source, Runnable {
    /** <p>The destination that carries the ping messages. */
    protected Sink sink;
    /** <p>The thread running the ping loop. */
    protected final Thread thread;
    /** <p>Held while waiting for the next ping. */
    private final Object waitlock = new Object();
    /** <p>True while the ping loop should keep running. */
    protected volatile boolean running;
    /** <p>Logger for this class. */
    private final Log log;
    /** <p>UDP port the pings are sent from. */
    private final int fromPort;

    /**
     * <p>Creates a pinger for the given I2CP from port.
     *
     * @param ctx the application context supplying the router log manager
     * @param fromPort the I2CP from port
     * @since 0.9.53 added ctx and fromPort params
     */
    public Pinger(I2PAppContext ctx, int fromPort) {
        this.thread = new I2PAppThread(this, "TunPinger");
        log = ctx.logManager().getLog(getClass());
        this.fromPort = fromPort;
    }

    /**
     * <p>Sets the destination sink for ping messages.
     * @param sink the sink to receive ping messages
     * @since 0.9.53
     */
    @Override
    public void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * <p>Starts the pinger thread to send periodic subscribe messages.
     * @since 0.9.53
     */
    public void start() {
        this.running = true;
        this.thread.start();
    }

    /**
     * <p>Stops the pinger thread and sends an unsubscribe message.
     * @since 0.9.53
     */
    public void stop() {
        this.running = false;
        synchronized(this.waitlock) {
            this.waitlock.notifyAll();
        }
        // send unsubscribe-message
        Sink s = this.sink;
        if (s == null)
            return;
        byte[] data = new byte[1];
        data[0] = 1;
        try {
            s.send(null, fromPort, 0, data);
            if (log.shouldDebug())
                log.debug("Sent unsubscribe from port " + fromPort);
        } catch (RuntimeException re) { /* ignored */ }
    }

    /**
     * <p>Main run loop that periodically sends subscribe messages.
     * Runs until {@link #stop()} is called.
     * @since 0.9.53
     */
    @Override
    public void run() {
        // send subscribe-message
        byte[] data = new byte[1];
        data[0] = 0;
        int i = 0;
        while(this.running) {
            try {
                this.sink.send(null, fromPort, 0, data);
                if (log.shouldDebug())
                    log.debug("Sent subscribe from port " + fromPort);
            } catch (RuntimeException re) {
                if (log.shouldWarn())
                    log.warn("Sending a subscribe datagram failed -> Stopping the pinger" +
                             Log.errorWords(re));
                break;
            }
            synchronized(this.waitlock) {
                int delay = 10000;
                if (i < 5) {
                    i++;
                    delay = 2000;
                }
                try {
                    this.waitlock.wait(delay);
                } catch(InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}
