package net.i2p.i2ptunnel.udp;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import net.i2p.I2PAppContext;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;

/**
 * <p>UDP source implementation for streaming data.
 */
public class UDPSource implements Source, Runnable {
    /** <p>The socket datagrams are read from. */
    protected final DatagramSocket sock;
    /** <p>The consumer each received datagram is passed to. */
    protected Sink sink;
    /** <p>The thread that reads from the socket and forwards to the sink. */
    protected final Thread thread;
    /** <p>The local port this source is bound to. */
    private final int port;
    /** <p>Maximum UDP packet size. */
    public static final int MAX_SIZE = 15360;

    /**
     * <p>Creates a source listening on the specified port.
     *
     * @param port the local UDP port to listen on
     * @throws RuntimeException if the DatagramSocket cannot be opened
     */
    public UDPSource(int port) {
        try {
            this.sock = new DatagramSocket(port);
        } catch (IOException e) {
            throw new RuntimeException("failed to listen...", e);
        }
        this.port = port;
        this.thread = new I2PAppThread(this, "UDPSource");
    }

    /**
     * <p>Creates a source using an existing socket (e.g., from {@link UDPSink}).
     *
     * @param sock the DatagramSocket to receive on
     */
    public UDPSource(DatagramSocket sock) {
        this.sock = sock;
        port = sock.getLocalPort();
        this.thread = new I2PAppThread(this, "UDPSource");
    }

    /**
     * <p>Sets the sink for received UDP datagrams.
     *
     * @param sink the sink to receive processed datagrams
     * @since 0.9.53
     */
    @Override
    public void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * <p>Starts the source thread to begin receiving UDP datagrams.
     *
     * @since 0.9.53
     */
    public void start() {
        this.thread.start();
    }

    /**
     * <p>Receives UDP datagrams in a loop and forwards them to the configured sink.
     */
    public void run() {
        byte[] buf = new byte[MAX_SIZE];
        DatagramPacket pack = new DatagramPacket(buf, buf.length);
        while(true) {
            try {
                this.sock.receive(pack);

                Sink s = this.sink;
                if (s == null)
                    break;

                byte[] nbuf = new byte[pack.getLength()];

                System.arraycopy(pack.getData(), 0, nbuf, 0, nbuf.length);

                s.send(null, port, 0, nbuf);
            } catch(Exception e) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
                if (log.shouldWarn())
                    log.warn("Sending a datagram failed -> Stopping the source" +
                             Log.errorWords(e));
                break;
            }
        }
    }

    /**
     * <p>Local port of the DatagramSocket we are receiving on.
     *
     * @return the local port of the DatagramSocket we are receiving on
     * @since 0.9.53
     */
    public int getPort() {
        return port;
    }

    /**
     * <p>Stops the source thread and closes the socket.
     *
     * @since 0.9.53
     */
    public void stop() {
        this.sock.close();
    }
}
