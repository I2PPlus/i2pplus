package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>Class able to handle a SAM version 1 client connections.
 */
class SAMv1Handler extends SAMHandler implements SAMRawReceiver, SAMDatagramReceiver, SAMStreamReceiver {

    /**
     * <p>The SAM raw and datagram session, held after a successful HELLO.
     */
    protected SAMMessageSess rawSession;
    /**
     * <p>The session used for datagram style messages.
     */
    protected SAMMessageSess datagramSession;
    /**
     * <p>The session used for STREAM CONNECT connections.
     */
    protected SAMStreamSession streamSession;

    /**
     * <p>Return the raw session.
     * @return the raw session
     */
    protected final SAMMessageSess getRawSession() { return rawSession; }
    /**
     * <p>Return the datagram session.
     * @return the datagram session
     */
    protected final SAMMessageSess getDatagramSession() { return datagramSession; }
    /**
     * <p>Return the stream session.
     * @return the stream session
     */
    protected final SAMStreamSession getStreamSession() { return streamSession; }

    /**
     * <p>Identifier of this connection, unique among a router's SAM handlers.
     */
    protected final long _id;
    /** <p>Counts the sessions created. */
    private static final AtomicLong __id = new AtomicLong();
    /** <p>How long the first read may wait - 60 seconds. */
    private static final int FIRST_READ_TIMEOUT = 60*1000;
    /**
     * <p>Reply sent to a SESSION CREATE whose stream could not be established.
     */
    protected static final String SESSION_ERROR = "SESSION STATUS RESULT=I2P_ERROR";

    /**
     * <p>Create a new SAM version 1 handler.  This constructor expects
     * that the SAM HELLO message has been still answered (and
     * stripped) from the socket input stream.
     *
     * @param s Socket attached to a SAM client
     * @param verMajor SAM major version to manage (should be 1)
     * @param verMinor SAM minor version to manage
     * @param parent the SAM bridge managing this handler
     * @throws SAMException if the version is not supported
     * @throws IOException if an I/O error occurs
     */
    public SAMv1Handler(SocketChannel s, int verMajor, int verMinor,
                        SAMBridge parent) throws SAMException, IOException {
        this(s, verMajor, verMinor, new Properties(), parent);
    }
    /**
     * <p>Create a new SAM version 1 handler.  This constructor expects
     * that the SAM HELLO message has been still answered (and
     * stripped) from the socket input stream.
     *
     * @param s Socket attached to a SAM client
     * @param verMajor SAM major version to manage (should be 1)
     * @param verMinor SAM minor version to manage
     * @param i2cpProps properties to configure the I2CP connection (host, port, etc)
     * @param parent the SAM bridge managing this handler
     * @throws SAMException if the version is not supported
     * @throws IOException if an I/O error occurs
     */
    public SAMv1Handler(SocketChannel s, int verMajor, int verMinor,
                        Properties i2cpProps, SAMBridge parent) throws SAMException, IOException {
        super(s, verMajor, verMinor, i2cpProps, parent);
        _id = __id.incrementAndGet();
        if (_log.shouldDebug())
            _log.debug("SAM v1 handler created");

        if ( ! verifVersion() ) {
            throw new SAMException("BUG! Wrong protocol version!");
        }
    }

    /**
     * <p>Verify the SAM protocol version is supported by this handler.
     *
     * @return true if the major version matches this handler's version
     */
    public boolean verifVersion() {
        return (verMajor == 1);
    }

    /**
     * <p>Handle a SAM v1 client connection by reading and dispatching commands
     * in a loop until the connection is closed or an error occurs.
     */
    public void handle() {
        String msg = null;
        String domain = null;
        String opcode = null;
        boolean canContinue = false;
        Properties props;
        final StringBuilder buf = new StringBuilder(128);

        this.thread.setName("SAMv1" + ThreadNames.seq(_id));
        if (_log.shouldDebug())
            _log.debug("SAM v1 handler loop running");

        try {
            boolean gotFirstLine = false;
            while (true) {
                if (shouldStop()) {
                    if (_log.shouldDebug())
                        _log.debug("Stop requested for the SAM v1 handler");
                    break;
                }

                SocketChannel clientSocketChannel = getClientSocket();
                // One condition, one row: either half means the client is gone.
                // A client hanging up is ordinary operation for a SAM server, so
                // it is DEBUG, not a row the operator sees once per connection.
                if (clientSocketChannel == null || clientSocketChannel.socket() == null) {
                    if (_log.shouldDebug())
                        _log.debug("The SAM client closed the connection");
                    break;
                }
                buf.setLength(0);
                // first time, set a timeout
                try {
                    Socket sock = clientSocketChannel.socket();
                    ReadLine.readLine(sock, buf, gotFirstLine ? 0 : FIRST_READ_TIMEOUT);
                    sock.setSoTimeout(0);
                } catch (SocketTimeoutException ste) {
                    writeString(SESSION_ERROR, "command timeout, bye");
                    break;
                }
                msg = buf.toString();

                if (_log.shouldDebug()) {
                    int spc = msg.indexOf(' ');
                    _log.debug("Command from " + getRemoteAddrPort() + " -> " +
                               (spc > 0 ? msg.substring(0, spc) : msg));
                }
                props = SAMUtils.parseParams(msg);
                domain = (String) props.remove(SAMUtils.COMMAND);
                if (domain == null) {
                    if (_log.shouldDebug())
                        _log.debug("Skipped an empty line in the SAM command stream");
                    continue;
                }
                opcode = (String) props.remove(SAMUtils.OPCODE);
                if (opcode == null) {
                    if (_log.shouldDebug())
                        _log.debug("Skipped a malformed SAM command");
                    break;
                }
                if (_log.shouldDebug()) {
                    _log.debug("Parsed a SAM command -> Domain: " + domain + " * Command: " + opcode);
                }
                gotFirstLine = true;
                if (domain.equals("STREAM")) {
                    canContinue = execStreamMessage(opcode, props);
                } else if (domain.equals("DATAGRAM")) {
                    canContinue = execDatagramMessage(opcode, props);
                } else if (domain.equals("RAW")) {
                    canContinue = execRawMessage(opcode, props);
                } else if (domain.equals("SESSION")) {
                    if (i2cpProps != null)
                        props.putAll(i2cpProps); // make sure we've got the i2cp settings
                    canContinue = execSessionMessage(opcode, props);
                } else if (domain.equals("DEST")) {
                    canContinue = execDestMessage(opcode, props);
                } else if (domain.equals("NAMING")) {
                    canContinue = execNamingMessage(opcode, props);
                } else {
                    if (_log.shouldWarn())
                        _log.warn("Skipped a command in an unknown domain (Domain: " + domain + ")");
                    break;
                }

                if (!canContinue) {
                    break;
                }
            }
        } catch (IOException e) {
            if (_log.shouldDebug())
                _log.debug("Processing a SAM command failed -> " + DataHelper.messageOf(e) +
                           "\n* Command: " + SAMHandler.loggable(msg, 2));
        } catch (SAMException e) {
            _log.error("Processing a SAM command failed unexpectedly -> " + DataHelper.messageOf(e) +
                       "\n* Command: " + SAMHandler.loggable(msg, 2));
        } catch (RuntimeException e) {
            _log.error("Processing a SAM command failed unexpectedly" +
                       "\n* Command: " + SAMHandler.loggable(msg, 2), e);
        } finally {
            if (_log.shouldDebug())
                _log.debug("Stopping the SAM v1 handler loop");
            try {
                closeClientSocket();
            } catch (IOException e) {
                if (_log.shouldWarn())
                    _log.warn("Closing the SAM client socket failed -> " + DataHelper.messageOf(e));
            }
            if (rawSession != null) {
                rawSession.close();
            }
            if (datagramSession != null) {
                datagramSession.close();
            }
            if (streamSession != null) {
                streamSession.close();
            }
        }
    }

    /**
     * <p>Parse and execute a SESSION message.
     *
     * @param opcode the SESSION sub-command (e.g. CREATE)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    protected boolean execSessionMessage(String opcode, Properties props) {

        String dest = "BUG!";

        try{
            if (opcode.equals("CREATE")) {
                if ((rawSession != null) || (datagramSession != null)
                    || (streamSession != null)) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected SESSION CREATE -> This connection already has a session");
                    return writeString(SESSION_ERROR, "Session already exists");
                }
                if (props.isEmpty()) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected SESSION CREATE -> No parameters given");
                    return writeString(SESSION_ERROR, "No parameters for SESSION CREATE");
                }

                dest = (String) props.remove("DESTINATION");
                if (dest == null) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected SESSION CREATE -> No destination given");
                    return writeString(SESSION_ERROR, "DESTINATION not specified");
                }

                String destKeystream = null;

                if (dest.equals("TRANSIENT")) {
                    if (_log.shouldDebug())
                        _log.debug("SESSION CREATE -> Using a transient destination");
                    ByteArrayOutputStream priv = new ByteArrayOutputStream(640);
                    SAMUtils.genRandomKey(priv, null);

                    destKeystream = Base64.encode(priv.toByteArray());
                } else {
                    destKeystream = bridge.getKeystream(dest);
                    if (destKeystream == null) {
                        if (_log.shouldDebug())
                            _log.debug("SESSION CREATE -> Creating the destination given by the client");
                        ByteArrayOutputStream baos = new ByteArrayOutputStream(640);
                        SAMUtils.genRandomKey(baos, null);
                        destKeystream = Base64.encode(baos.toByteArray());
                        bridge.addKeystream(dest, destKeystream);
                    } else {
                        if (_log.shouldDebug())
                            _log.debug("SESSION CREATE -> Reusing the destination given by the client");
                    }
                }

                String style = (String) props.remove("STYLE");
                if (style == null) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected SESSION CREATE -> No style given");
                    return writeString(SESSION_ERROR, "No SESSION STYLE specified");
                }

        // Unconditionally override what the client may have set
        // (iMule sets BestEffort) as None is more efficient
        // and the client has no way to access delivery notifications
        props.setProperty(I2PClient.PROP_RELIABILITY, I2PClient.PROP_RELIABILITY_NONE);

                if (style.equals("RAW")) {
                    rawSession = new SAMRawSession(destKeystream, props, this);
                    rawSession.start();
                } else if (style.equals("DATAGRAM")) {
                    datagramSession = new SAMDatagramSession(destKeystream, props, this, 1);
                    datagramSession.start();
                } else if (style.equals("STREAM")) {
                    String dir = (String) props.remove("DIRECTION");
                    if (dir == null) {
                        if (_log.shouldDebug())
                            _log.debug("SESSION CREATE -> No direction given, accepting both ways");
                        dir = "BOTH";
                    } else if (!dir.equals("CREATE") && !dir.equals("RECEIVE")
                               && !dir.equals("BOTH")) {
                        if (_log.shouldWarn())
                            _log.warn("SESSION CREATE -> An unknown direction, accepting both ways (Direction: " +
                                   dir + ")");
                        return writeString(SESSION_ERROR, "Unknown DIRECTION parameter");
                    }

                    streamSession = newSAMStreamSession(destKeystream, dir,props);
                    streamSession.start();
                } else {
                    if (_log.shouldWarn())
                        _log.warn("SESSION CREATE -> An unknown style (Style: " + style + ')');
                    return writeString(SESSION_ERROR, "Unrecognized SESSION STYLE");
                }
                return writeString("SESSION STATUS RESULT=OK DESTINATION="
                                   + dest + "\n");
            } else {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SESSION command -> An unknown sub-command (Command: " +
                                   opcode + ')');
                return writeString(SESSION_ERROR, "Unrecognized opcode");
            }
        } catch (DataFormatException e) {
            _log.error("Rejected SESSION CREATE -> The destination is not valid" +
                       " * Error: " + DataHelper.messageOf(e));
            return writeString("SESSION STATUS RESULT=INVALID_KEY" + "\n* Error: " + e.getMessage());
        } catch (I2PSessionException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR + "\n* Error: " + e.getMessage());
        } catch (SAMException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR + "\n* Error: " + e.getMessage());
        } catch (IOException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR + "\n* Error: " + e.getMessage());
        }
    }


  /**
   * <p>Opens a stream session for the destination named on the command line.
   *
   * @param destKeystream the destination and key parameters from the command line
   * @param direction whether the session is client or server
   * @param props the parameters of the session
   * @return the new stream session
   * @throws IOException if the session cannot talk to the router
   * @throws DataFormatException if the destination keys are invalid
   * @throws SAMException if the session cannot be set up
   */
  private SAMStreamSession newSAMStreamSession(String destKeystream, String direction, Properties props )
    throws IOException, DataFormatException, SAMException {
    return new SAMStreamSession(destKeystream, direction, props, this);
  }

    /**
     * <p>Parse and execute a DEST message.
     *
     * @param opcode the DEST sub-command (e.g. GENERATE)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
  protected boolean execDestMessage(String opcode, Properties props) {

        if (opcode.equals("GENERATE")) {
            String sigTypeStr = props.getProperty("SIGNATURE_TYPE");
            SigType sigType;
            if (sigTypeStr != null) {
                sigType = SigType.parseSigType(sigTypeStr);
                if (sigType == null) {
                    writeString("DEST REPLY RESULT=I2P_ERROR MESSAGE=\"SIGNATURE_TYPE " +
                                sigTypeStr + " unsupported\"\n");
                    return false;
                }
            } else {
                sigType = SigType.DSA_SHA1;
            }

            ByteArrayOutputStream priv = new ByteArrayOutputStream(663);
            ByteArrayOutputStream pub = new ByteArrayOutputStream(391);

            SAMUtils.genRandomKey(priv, pub, sigType);
            return writeString("DEST REPLY"
                               + " PUB="
                               + Base64.encode(pub.toByteArray())
                               + " PRIV="
                               + Base64.encode(priv.toByteArray())
                               + "\n");
        } else {
            writeString("DEST REPLY RESULT=I2P_ERROR MESSAGE=\"DEST GENERATE required\"");
            if (_log.shouldWarn())
                _log.warn("Rejected a DEST command -> An unknown sub-command (Command: " + opcode + ')');
            return false;
        }
    }

    /**
     * <p>Parse and execute a NAMING message.
     *
     * @param opcode the NAMING sub-command (e.g. LOOKUP)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
  protected boolean execNamingMessage(String opcode, Properties props) {
        if (opcode.equals("LOOKUP")) {
            String name = props.getProperty("NAME");
            if (name == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a NAMING LOOKUP -> No name given");
                return writeString("NAMING REPLY RESULT=KEY_NOT_FOUND NAME=\"\" MESSAGE=\"Must specify NAME\"\n");
            }

            Destination dest = null;
            if (name.equals("ME")) {
                if (rawSession != null) {
                    dest = rawSession.getDestination();
                } else if (streamSession != null) {
                    dest = streamSession.getDestination();
                } else if (datagramSession != null) {
                    dest = datagramSession.getDestination();
                } else {
                    if (_log.shouldWarn())
                        _log.warn("Rejected a NAMING LOOKUP for our own name -> No session yet");
                    return false;
                }
            } else {
                try {
                    if (name.length() >= 516 || !name.toLowerCase(Locale.US).endsWith(".b32.i2p")) {
                        // out of session
                    dest = SAMUtils.getDest(name);
                    } else if (streamSession != null) {
                        // lookup in-session so the router will use the client tunnels to get the LS
                        // and put the LS in the client's netdb
                        dest = streamSession.lookupDest(name);
                    } else if (datagramSession != null) {
                        dest = datagramSession.lookupDest(name);
                    } else if (rawSession != null) {
                        dest = rawSession.lookupDest(name);
                    } else {
                        // out of session
                        // leaseset will end up in the main netdb
                        // and will have to be looked up again by the router if a message is sent to it.
                        dest = SAMUtils.getDest(name);
                    }
                } catch (I2PSessionException e) {
                    return writeString("NAMING REPLY RESULT=KEY_NOT_FOUND NAME=" + name, e.getMessage());
                } catch (DataFormatException e) {
                    return writeString("NAMING REPLY RESULT=KEY_NOT_FOUND NAME=" + name, e.getMessage());
                }
            }

            if (dest == null) {
                return writeString("NAMING REPLY RESULT=KEY_NOT_FOUND NAME=" + name + "\n");
            }

            return writeString("NAMING REPLY RESULT=OK NAME=" + name
                               + " VALUE="
                               + dest.toBase64()
                               + "\n");
        } else {
            if (_log.shouldWarn())
                _log.warn("Rejected a NAMING command -> An unknown sub-command (Command: " +
                                   opcode + ')');
            return false;
        }
    }


    /**
     * <p>Parse and execute a DATAGRAM message.
     *
     * @param opcode the DATAGRAM sub-command (e.g. SEND)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    protected boolean execDatagramMessage(String opcode, Properties props) {
        if (datagramSession == null) {
            _log.error("Rejected a DATAGRAM command -> No datagram session on this connection");
            return false;
        }
        return execDgOrRawMessage(false, opcode, props);
    }

    /**
     * <p>Parse and execute a RAW message.
     *
     * @param opcode the RAW sub-command (e.g. SEND)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    protected boolean execRawMessage(String opcode, Properties props) {
        if (rawSession == null) {
            _log.error("Rejected a RAW command -> No raw session on this connection");
            return false;
        }
        return execDgOrRawMessage(true, opcode, props);
    }


    /**
     * <p>Runs a datagram or raw message command.
     *
     * @param isRaw true for the raw message form
     * @param opcode the name of the command
     * @param props the parameters of the command
     * @return true if the command ran
     */
    private boolean execDgOrRawMessage(boolean isRaw, String opcode, Properties props) {
        if (opcode.equals("SEND")) {
            if (props.isEmpty()) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> No parameters given");
                return false;
            }

            String dest = props.getProperty("DESTINATION");
            if (dest == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> No destination given");
                return false;
            }

            int size;
            String strsize = props.getProperty("SIZE");
            if (strsize == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> No size given");
                return false;
            }
            try {
                size = Integer.parseInt(strsize);
            } catch (NumberFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> The size given is not a number * Given: " + strsize);
                return false;
            }
            boolean ok = isRaw ? checkSize(size) : checkDatagramSize(size);
            if (!ok) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> That size is out of protocol limits (Size: " + size + " bytes)");
                return false;
            }
            int fromPort = I2PSession.PORT_UNSPECIFIED;
            int toPort = I2PSession.PORT_UNSPECIFIED;
            int proto;
            if (isRaw) {
                proto = I2PSession.PROTO_DATAGRAM_RAW;
                String s = props.getProperty("PROTOCOL");
                if (s != null) {
                    try {
                        proto = Integer.parseInt(s);
                    } catch (NumberFormatException e) {
                        if (_log.shouldWarn())
                            _log.warn("Ignored a SEND protocol that is not a number (Protocol: " + s + ")");
                    }
                }
            } else {
                proto = I2PSession.PROTO_DATAGRAM;
            }
            String s = props.getProperty("FROM_PORT");
            if (s != null) {
                try {
                    fromPort = Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    if (_log.shouldWarn())
                        _log.warn("Ignored a SEND port that is not a number (Port: " + s + ")");
                }
            }
            s = props.getProperty("TO_PORT");
            if (s != null) {
                try {
                    toPort = Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    if (_log.shouldWarn())
                        _log.warn("Ignored a SEND port that is not a number (Port: " + s + ")");
                }
            }

            try {
                DataInputStream in = new DataInputStream(getClientSocket().socket().getInputStream());
                byte[] data = new byte[size];

                in.readFully(data);

                SAMMessageSess sess = isRaw ? rawSession : datagramSession;
                if (!sess.sendBytes(dest, data, proto, fromPort, toPort) && _log.shouldWarn())
                    _log.warn((isRaw ? "Sending raw bytes" : "Sending datagram bytes") +
                              " -> The peer did not take them" +
                              "\n* To: " + SAMHandler.loggable(dest, 6) +
                              " * Size: " + size + " bytes");
                return true;
            } catch (EOFException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> Too few bytes from the client" +
                              " * Expected: " + size + " bytes" + Log.errorWords(e));
                return false;
            } catch (IOException e) {
                if (_log.shouldWarn())
                    _log.warn("Parsing a SEND message failed -> Rejecting the command" +
                              Log.errorWords(e));
                return false;
            } catch (DataFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a SEND -> The destination is not valid" +
                              Log.errorWords(e));
                return false;
            } catch (I2PSessionException e) {
                _log.error("Sending a message failed -> " + DataHelper.messageOf(e));
                return false;
            }
        } else {
            if (_log.shouldWarn())
                _log.warn("Rejected a command -> An unknown sub-command (Command: " + opcode + ')');
            return false;
        }
    }

    /**
     * <p>Parse and execute a STREAM message.
     *
     * @param opcode the STREAM sub-command (e.g. SEND, CONNECT, CLOSE)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    protected boolean execStreamMessage(String opcode, Properties props) {
        if (streamSession == null) {
            _log.error("Rejected a STREAM command -> No stream session on this connection");
            return false;
        }

        if (opcode.equals("SEND")) {
            return execStreamSend(props);
        } else if (opcode.equals("CONNECT")) {
            return execStreamConnect(props);
        } else if (opcode.equals("CLOSE")) {
            return execStreamClose(props);
        } else {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> An unknown sub-command (Command: " +
                                   opcode + ')');
            return false;
        }
    }

  /**
   * <p>Parse and execute a STREAM SEND message.
   *
   * @param props the parsed message properties
   * @return true if the handler should continue processing commands
   */
  protected boolean execStreamSend(Properties props) {
        if (props.isEmpty()) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM SEND -> No parameters given");
            return false;
        }

        int id; {
            String strid = props.getProperty("ID");
            if (strid == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM SEND -> No stream id given");
                return false;
            }
            try {
                id = Integer.parseInt(strid);
            } catch (NumberFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM SEND -> The stream id is not a number (ID: " + strid + ')');
                return false;
            }
        }

        int size; {
            String strsize = props.getProperty("SIZE");
            if (strsize == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM SEND -> No size given");
                return false;
            }
            try {
                size = Integer.parseInt(strsize);
            } catch (NumberFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM SEND -> The size given is not a number" +
                              " * Given: " + strsize);
                return false;
            }
            if (!checkSize(size)) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM SEND -> That size is out of protocol" +
                              " limits (Size: " + size + " bytes)");
                return false;
            }
        }

        try {
            if (!streamSession.sendBytes(id, getClientSocket().socket().getInputStream(), size)) {
                if (_log.shouldWarn())
                    _log.warn("Sending stream bytes failed -> No stream took them" +
                          " * ID: " + id + " * Size: " + size + " bytes");
                // a message send failure is no reason to drop the SAM session
                // for style=stream, tell the client the stream failed, and kill the virtual connection..
                boolean rv = writeString("STREAM CLOSED RESULT=CANT_REACH_PEER ID=" + id + " MESSAGE=\"Send of " + size + " bytes failed\"\n");
                streamSession.closeConnection(id);
                return rv;
            }

            return true;
        } catch (EOFException e) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM SEND -> Too few bytes from the client" +
                          " * Expected: " + size + " bytes");
            return false;
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Parsing a STREAM SEND message failed -> Rejecting the command" +
                          Log.errorWords(e));
            return false;
        }
    }

  /**
   * <p>Parse and execute a STREAM CONNECT message.
   *
   * @param props the parsed message properties
   * @return true if the handler should continue processing commands
   */
  protected boolean execStreamConnect(Properties props) {
        if (props.isEmpty()) {
            if (_log.shouldWarn())
                _log.warn("Rejected STREAM CONNECT -> No parameters given");
            return false;
        }

        int id; {
            String strid = (String) props.remove("ID");
            if (strid == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> No stream id given");
                return false;
            }
            try {
                id = Integer.parseInt(strid);
            } catch (NumberFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> The stream id is not usable (ID: " + strid + ')');
                return false;
            }
            if (id < 1) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> The stream id is not usable (ID: " + strid + ')');
                return false;
            }
        }

        String dest = (String) props.remove("DESTINATION");
        if (dest == null) {
            if (_log.shouldWarn())
                _log.warn("Rejected STREAM CONNECT -> No destination given");
            return false;
        }

        try {
            try {
                if (!streamSession.connect(id, dest, props)) {
                    if (_log.shouldWarn())
                        _log.warn("Rejected STREAM CONNECT -> That stream id is already in use (ID: " + id + ')');
                    return false;
                }
            } catch (DataFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> The destination is not valid");
                notifyStreamOutgoingConnection ( id, "INVALID_KEY", null );
            } catch (SAMInvalidDirectionException e) {
                if (_log.shouldWarn())
                    _log.warn("STREAM CONNECT failed -> " + DataHelper.messageOf(e) + " * ID: " + id);
                notifyStreamOutgoingConnection ( id, "INVALID_DIRECTION", null );
            } catch (ConnectException e) {
                if (_log.shouldWarn())
                    _log.warn("STREAM CONNECT failed -> " + DataHelper.messageOf(e) + " * ID: " + id);
                notifyStreamOutgoingConnection ( id, "CONNECTION_REFUSED", null );
            } catch (NoRouteToHostException e) {
                if (_log.shouldWarn())
                    _log.warn("STREAM CONNECT failed -> " + DataHelper.messageOf(e) + " * ID: " + id);
                notifyStreamOutgoingConnection ( id, "CANT_REACH_PEER", null );
            } catch (InterruptedIOException e) {
                if (_log.shouldWarn())
                    _log.warn("STREAM CONNECT failed -> " + DataHelper.messageOf(e) + " * ID: " + id);
                notifyStreamOutgoingConnection ( id, "TIMEOUT", null );
            } catch (I2PException e) {
                if (_log.shouldWarn())
                    _log.warn("STREAM CONNECT failed -> " + DataHelper.messageOf(e) + " * ID: " + id);
                notifyStreamOutgoingConnection ( id, "I2P_ERROR", null );
            }
        } catch (IOException e) {
            return false;
        }

        return true;
    }

  /**
   * <p>Parse and execute a STREAM CLOSE message.
   *
   * @param props the parsed message properties
   * @return true if the handler should continue processing commands
   */
  protected boolean execStreamClose(Properties props) {
        if (props.isEmpty()) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM CLOSE -> No parameters given");
            return false;
        }

        int id; {
            String strid = props.getProperty("ID");
            if (strid == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM CLOSE -> No stream id given");
                return false;
            }
            try {
                id = Integer.parseInt(strid);
            } catch (NumberFormatException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM CLOSE -> The stream id is not a number (ID: " + strid + ')');
                return false;
            }
        }

        boolean closed = streamSession.closeConnection(id);
        if ( (!closed) && (_log.shouldWarn()) )
            _log.warn("Closed no stream -> No stream with that id (ID: " + id + ')');
        return true;
    }

    /**
     * <p>Check whether a size is inside the limits allowed by this protocol.
     *
     * @param size the payload length in bytes, which must fall between 1 and 32768 inclusive
     * @return true if the size is within stream protocol limits
     */
    private boolean checkSize(int size) {
        return ((size >= 1) && (size <= 32768));
    }

    /**
     * <p>Check whether a size is inside the limits allowed by this protocol.
     *
     * @param size the payload length in bytes, which must fall between 1 and 31744 inclusive
     * @return true if the size is within datagram protocol limits
     */
    private boolean checkDatagramSize(int size) {
        return ((size >= 1) && (size <= 31744));
    }

    /**
     * <p>Receive raw bytes from the network and forward them to the SAM client.
     *
     * @param data the received raw data
     * @param proto the protocol number
     * @param fromPort the source port
     * @param toPort the destination port
     * @throws IOException if writing to the client socket fails
     */
    public void receiveRawBytes(byte[] data, int proto, int fromPort, int toPort) throws IOException {
        if (rawSession == null) {
            _log.error("Dropped incoming raw bytes -> No raw session on this connection");
            return;
        }

        ByteArrayOutputStream msg = new ByteArrayOutputStream(64 + data.length);

        String msgText = "RAW RECEIVED SIZE=" + data.length;
        msg.write(DataHelper.getASCII(msgText));
        if ((verMajor == 3 && verMinor >= 2) || verMajor > 3) {
            msgText = " PROTOCOL=" + proto + " FROM_PORT=" + fromPort + " TO_PORT=" + toPort;
            msg.write(DataHelper.getASCII(msgText));
        }
        msg.write((byte) '\n');
        msg.write(data);

        if (_log.shouldDebug())
            _log.debug("Replied to the SAM client -> " + SAMHandler.loggable(msgText));

        writeBytes(ByteBuffer.wrap(msg.toByteArray()));
    }

    /**
     * <p>Stop receiving raw bytes and close the client socket.
     */
    public void stopRawReceiving() {
        if (_log.shouldDebug())
            _log.debug("Stopping the raw receive path for the SAM client");

        if (rawSession == null) {
            _log.error("Stopped no raw receive -> No raw session on this connection");
            return;
        }

        try {
            closeClientSocket();
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Closing the SAM client socket failed -> " + DataHelper.messageOf(e));
        }
    }

    /**
     * <p>Receive datagram bytes from the network and forward them to the SAM client.
     *
     * @param sender the destination of the datagram sender
     * @param data the received datagram data
     * @param proto the protocol number
     * @param fromPort the source port
     * @param toPort the destination port
     * @throws IOException if writing to the client socket fails
     */
    public void receiveDatagramBytes(Destination sender, byte[] data, int proto,
                                     int fromPort, int toPort) throws IOException {
        if (datagramSession == null) {
            _log.error("Dropped an incoming datagram -> No datagram session on this connection");
            return;
        }

        ByteArrayOutputStream msg = new ByteArrayOutputStream(100 + data.length);

        String msgText = "DATAGRAM RECEIVED DESTINATION=" + sender.toBase64()
                         + " SIZE=" + data.length;
        msg.write(DataHelper.getASCII(msgText));
        if ((verMajor == 3 && verMinor >= 2) || verMajor > 3) {
            msgText = " FROM_PORT=" + fromPort + " TO_PORT=" + toPort;
            msg.write(DataHelper.getASCII(msgText));
        }
        msg.write((byte) '\n');

        if (_log.shouldDebug())
            _log.debug("Replied to the SAM client -> " + SAMHandler.loggable(msgText));
        msg.write(data);
        msg.flush();
        writeBytes(ByteBuffer.wrap(msg.toByteArray()));
    }

    /**
     * <p>Throws {@link UnsupportedOperationException} — a v1 or v2 handler only
     * ever builds a DG1 datagram session, so a sender known only by hash, as
     * DG3 delivers them, cannot arrive here.
     *
     * @throws UnsupportedOperationException always, on every call
     * @since 0.9.72+
     */
    public void receiveDatagramBytes(Hash sender, byte[] data, int proto,
                                     int fromPort, int toPort) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Stop receiving datagram bytes and close the client socket.
     */
    public void stopDatagramReceiving() {
        if (_log.shouldDebug())
            _log.debug("Stopping the datagram receive path for the SAM client");

        if (datagramSession == null) {
            _log.error("Stopped no datagram receive -> No datagram session on this connection");
            return;
        }

        try {
            closeClientSocket();
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Closing the SAM client socket failed -> " + DataHelper.messageOf(e));
        }
    }

    /**
     * <p>Notify the SAM client of the result of a stream SEND operation.
     *
     * @param id the stream connection ID
     * @param result the result code (e.g. OK, TIMEOUT)
     * @param bufferState the current buffer state
     * @throws IOException if writing to the client socket fails
     */
    public void streamSendAnswer( int id, String result, String bufferState ) throws IOException {
        if ( streamSession == null ) {
            _log.error("Dropped a stream send result -> No stream session on this connection");
            return;
        }

        if ( !writeString ( "STREAM SEND ID=" + id
                        + " RESULT=" + result
                        + " STATE=" + bufferState
                        + "\n" ) ) {
            throw new IOException ( "Error notifying connection to SAM client" );
        }
    }


    /**
     * <p>Notify the SAM client that the stream send buffer is free for more data.
     *
     * @param id the stream connection ID
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamSendBufferFree( int id ) throws IOException {
        if ( streamSession == null ) {
            _log.error("Dropped a stream buffer notice -> No stream session on this connection");
            return;
        }

        if ( !writeString ( "STREAM READY_TO_SEND ID=" + id + "\n" ) ) {
            throw new IOException ( "Error notifying connection to SAM client" );
        }
    }


    /**
     * <p>Notify the SAM client of an incoming stream connection.
     *
     * @param id the stream connection ID
     * @param d the destination of the remote peer
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamIncomingConnection(int id, Destination d) throws IOException {
        if (streamSession == null) {
            _log.error("Dropped an incoming stream -> No stream session on this connection");
            return;
        }

        if (!writeString("STREAM CONNECTED DESTINATION="
                         + d.toBase64()
                         + " ID=" + id + "\n")) {
            throw new IOException("Error notifying connection to SAM client");
        }
    }

    /**
     * <p>Report the result of an outgoing stream connection.
     *
     * @param msg may be null
     */
    public void notifyStreamOutgoingConnection ( int id, String result, String msg ) throws IOException {
        if ( streamSession == null ) {
            _log.error("Dropped a stream connect result -> No stream session on this connection");
            return;
        }

        String msgString = createMessageString(msg);
        if ( !writeString ( "STREAM STATUS RESULT="
                        + result
                        + " ID=" + id
                        + msgString
                        + "\n" ) ) {
            throw new IOException ( "Error notifying connection to SAM client" );
        }
    }

    /**
     * <p>Create a string to be appended to a status.
     *
     * @param msg may be null
     * @return non-null, "" if msg is null, MESSAGE=msg or MESSAGE="msg a BC"
     * with leading space if msg is non-null
     * @since 0.9.20
     */
    protected static String createMessageString(String msg) {
        String rv;
        if ( msg != null ) {
            msg = msg.replace("\n", " ");
            msg = msg.replace("\r", " ");
            if (!msg.startsWith("\"")) {
                msg = msg.replace("\"", "");
                if (msg.contains(" ") || msg.contains("\t"))
                    msg = '"' + msg + '"';
            }
            rv = " MESSAGE=" + msg;
        } else {
            rv = "";
        }
        return rv;
    }

    /**
     * <p>Write a string and message, escaping the message.
     * Writes s + createMessageString(msg) + \n.
     *
     * @param s The string, non-null
     * @param msg the message to escape and append as a MESSAGE= field, or null for no message
     * @return true if the composed line was written to the client socket
     * @since 0.9.25
     */
    protected boolean writeString(String s, String msg) {
        return writeString(s + createMessageString(msg) + '\n');
    }

    /**
     * <p>Receive stream bytes from the network and forward them to the SAM client.
     *
     * @param id the stream connection ID
     * @param data the received data
     * @throws IOException if writing to the client socket fails
     */
    public void receiveStreamBytes(int id, ByteBuffer data) throws IOException {
        if (streamSession == null) {
            _log.error("Dropped incoming stream bytes -> No stream session on this connection");
            return;
        }

        String msgText = "STREAM RECEIVED ID=" + id +" SIZE=" + data.remaining() + "\n";
        if (_log.shouldDebug())
            _log.debug("Replied to the SAM client -> " + SAMHandler.loggable(msgText));

        ByteBuffer prefix = ByteBuffer.wrap(DataHelper.getASCII(msgText));

        Object writeLock = getWriteLock();
        synchronized (writeLock) {
            while (prefix.hasRemaining()) socket.write(prefix);
            while (data.hasRemaining()) socket.write(data);
            socket.socket().getOutputStream().flush();
        }
    }

    /**
     * <p>Notify the SAM client that a stream connection has been disconnected.
     *
     * @param id the stream connection ID
     * @param result the result code (e.g. OK, TIMEOUT)
     * @param msg optional message, may be null
     * @throws IOException if writing to the client socket fails
     */
    public void notifyStreamDisconnection(int id, String result, String msg) throws IOException {
        if (streamSession == null) {
            _log.error("Dropped a stream close notice -> No stream session on this connection");
            return;
        }

        String msgString = createMessageString(msg);
        if (!writeString("STREAM CLOSED ID=" + id + " RESULT=" + result + msgString + '\n')) {
            throw new IOException("Error notifying disconnection to SAM client");
        }
    }

    /**
     * <p>Stop receiving stream bytes and close the client socket.
     */
    public void stopStreamReceiving() {
        if (_log.shouldDebug())
            _log.debug("Stopping the stream receive path for the SAM client");

        if (streamSession == null) {
            _log.error("Stopped no stream receive -> No stream session on this connection");
            return;
        }

        try {
            closeClientSocket();
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Closing the SAM client socket failed -> " + DataHelper.messageOf(e));
        }
    }
}
