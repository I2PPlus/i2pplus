package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.channels.SocketChannel;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>SAM handler factory class.
 */
class SAMHandlerFactory {

    /**
     * <p>{@link #createSAMHandler} is static and the class holds only the protocol version and
     * handshake timeout, so an instance carries nothing.
     */
    SAMHandlerFactory() {}

    /** <p>SAM protocol version announced in the hello message */
    private static final String VERSION = "3.3";
    /** <p>Milliseconds to wait for the hello command */
    private static final int HELLO_TIMEOUT = 75 * 1000;

    /**
     * <p>Return the right SAM handler depending on the protocol version
     * required by the client.
     *
     * @param s Socket attached to SAM client
     * @param i2cpProps config options for our i2cp connection
     * @param parent the bridge owning this session, supplying the secure session for authentication
     * @return A SAM protocol handler, or null if the handshake never arrived or
     *         was refused, in which case the caller closes the socket
     * @throws SAMException if the secure session denied the connection, or the
     *                      handler could not be created
     */
    public static SAMHandler createSAMHandler(SocketChannel s, Properties i2cpProps,
                                              SAMBridge parent) throws SAMException {
        String line = null;
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(SAMHandlerFactory.class);
        SAMSecureSessionInterface secureSession = parent.secureSession();

        String peer = SAMHandler.remoteAddrPort(s);
        try {
            Socket sock = s.socket();
            sock.setKeepAlive(true);
            StringBuilder buf = new StringBuilder(128);
            ReadLine.readLine(sock, buf, HELLO_TIMEOUT);
            sock.setSoTimeout(0);
            line = buf.toString();
        } catch (SocketTimeoutException e) {
            if (log.shouldWarn()) {
                log.warn("No SAM handshake from " + peer + " -> Timed out waiting for 'HELLO VERSION'" +
                         "\n* Timeout: " + DataHelper.formatDuration(HELLO_TIMEOUT));
            }
            return null;
        } catch (IOException e) {
            if (log.shouldWarn()) {
                log.warn("No SAM handshake from " + peer + " -> Failed to read the handshake" +
                         "\n* Error: " + DataHelper.messageOf(e));
            }
            return null;
        } catch (RuntimeException e) {
            if (log.shouldError()) {
                log.error("Unexpected error reading the SAM handshake from " + peer, e);
            }
            return null;
        }
        // What version the client asked for, on the row that says a SAM client
        // connected at all - the address is the only thing that names it before
        // it creates a session
        if (log.shouldInfo() && line != null && !line.isEmpty()) {
            String lead = "SAM handshake from " + peer + " -> ";
            log.info(lead + SAMHandler.loggable(line, lead.length()));
        }

        // Message format: HELLO VERSION [MIN=v1] [MAX=v2]
        Properties props = SAMUtils.parseParams(line);
        if (!isHelloVersion((String) props.remove(SAMUtils.COMMAND),
                            (String) props.remove(SAMUtils.OPCODE))) {
            // Anything else is not SAM, a browser's "POST / HTTP/1.1" included,
            // and the lines that follow it would otherwise be run as SAM
            // commands by the handler this handshake opens.
            if (log.shouldWarn()) {
                log.warn("Refusing a SAM connection from " + peer +
                         " -> Handshake does not start with 'HELLO VERSION'");
            }
            SAMHandler.writeString("HELLO REPLY RESULT=I2P FAIL reason=\"not 'HELLO VERSION'\"\n", s);
            return null;
        }

        String minVer = props.getProperty("MIN");
        if (minVer == null) {minVer = "1";} // MIN optional as of 0.9.14

        String maxVer = props.getProperty("MAX");
        if (maxVer == null) {maxVer = "99.99";} // MAX optional as of 0.9.14

        String ver = chooseBestVersion(minVer, maxVer);

        if (ver == null) {
            if (log.shouldWarn()) {
                log.warn("Refusing a SAM connection from " + peer + " -> No SAM version in common" +
                         "\n* Client offers: " + minVer + " to " + maxVer);
            }
            SAMHandler.writeString("HELLO REPLY RESULT=NOVERSION\n", s);
            return null;
        }

        boolean authenticated = false;
        if (secureSession != null) {
            if (!secureSession.approveOrDenySecureSession(i2cpProps, props)) {
                // Answering RESULT=OK anyway left the session open and
                // unauthenticated, with the denial visible only in the log.
                log.logAlways(Log.WARN, "Refusing a SAM connection from " + peer +
                                        " -> Cancelled by user request");
                throw new SAMException("SAM connection cancelled by user request");
            }
            authenticated = true;
        }

        // Let's answer positively
        if (!SAMHandler.writeString("HELLO REPLY RESULT=OK VERSION=" + ver + "\n", s)) {
            throw new SAMException("Error writing to socket");
        }

        // ...and instantiate the right SAM handler
        int verMajor = getMajor(ver);
        int verMinor = getMinor(ver);
        SAMHandler handler;

        try {
            switch (verMajor) {
            case 1:
                handler = new SAMv1Handler(s, verMajor, verMinor, i2cpProps, parent);
                break;
            case 2:
                handler = new SAMv2Handler(s, verMajor, verMinor, i2cpProps, parent);
                break;
            case 3:
                handler = new SAMv3Handler(s, verMajor, verMinor, i2cpProps, parent);
                break;
            default:
                log.error("Cannot create the SAM handler -> Unknown SAM version * Version: " + verMajor);
                throw new SAMException("BUG! (in handler instantiation)");
            }
        } catch (IOException e) {
            log.error(Log.packRow("Creating the SAM handler failed -> The handler was not created",
                                  "Version: " + verMajor,
                                  Log.errorSegment(e)));
            throw new SAMException("IOException caught during SAM handler instantiation");
        }
        if (authenticated) {
            handler.setAuthUser(props.getProperty("USER"));
        }
        return handler;
    }

    /**
     * <p>Whether the command and opcode parsed out of a handshake line are the
     * {@code HELLO VERSION} every other SAM command depends on. The comparison
     * is exact: SAM commands are upper case, and a browser's
     * {@code POST / HTTP/1.1} parses as the command {@code POST}, which is not
     * this.
     *
     * @param command the COMMAND value parsed out of the line, may be null
     * @param opcode the OPCODE value parsed out of the line, may be null
     * @return true only if the line is a SAM hello
     * @since 0.9.72+
     */
    static boolean isHelloVersion(String command, String opcode) {
        return "HELLO".equals(command) && "VERSION".equals(opcode);
    }

    /**
     * <p>Choose the best SAM protocol version supported by both client and server.
     *
     * @param minVer minimum version the client supports
     * @param maxVer maximum version the client supports
     * @return "x.y" the best version we can use, or null on failure
     */
    private static String chooseBestVersion(String minVer, String maxVer) {
        if (VersionComparator.comp(VERSION, minVer) >= 0 &&
            VersionComparator.comp(VERSION, maxVer) <= 0)
            return VERSION;
        if (VersionComparator.comp("3.2", minVer) >= 0 &&
            VersionComparator.comp("3.2", maxVer) <= 0)
            return "3.2";
        if (VersionComparator.comp("3.1", minVer) >= 0 &&
            VersionComparator.comp("3.1", maxVer) <= 0)
            return "3.1";
        // in VersionComparator, "3" < "3.0" so
        // use comparisons carefully
        if (VersionComparator.comp("3.0", minVer) >= 0 &&
            VersionComparator.comp("3", maxVer) <= 0)
            return "3.0";
        if (VersionComparator.comp("2.0", minVer) >= 0 &&
            VersionComparator.comp("2", maxVer) <= 0)
            return "2.0";
        if (VersionComparator.comp("1.0", minVer) >= 0 &&
            VersionComparator.comp("1", maxVer) <= 0)
            return "1.0";
        return null;
    }

    /**
     * <p>Get the major protocol version from a version string.
     *
     * @param ver version string in "major.minor" format
     * @return the major version number, or -1 on error
     */
    private static int getMajor(String ver) {
        if (ver == null) {return -1;}
        int dot = ver.indexOf('.');
        if (dot == 0) {return -1;}
        if (dot > 0) {ver = ver.substring(0, dot);}
        try {return Integer.parseInt(ver);}
        catch (NumberFormatException e) {return -1;}
    }

    /**
     * <p>Get the minor protocol version from a version string.
     *
     * @param ver version string in "major.minor" format
     * @return the minor version number, or -1 on error
     */
    private static int getMinor(String ver) {
        if ((ver == null) || (ver.indexOf('.') < 0)) {return -1;}
        try {
            String major = ver.substring(ver.indexOf('.') + 1);
            return Integer.parseInt(major);
        } catch (NumberFormatException e) {return -1;}
        catch (ArrayIndexOutOfBoundsException e) {return -1;}
    }

}
