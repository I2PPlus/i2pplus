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
import java.nio.channels.SocketChannel;
import java.util.Properties;
import net.i2p.data.DataFormatException;

/*
 * Class able to handle a SAM version 2 client connection.
 *
 */

/** <p>SAM version 2 handler. */
class SAMv2Handler extends SAMv1Handler implements SAMRawReceiver, SAMDatagramReceiver, SAMStreamReceiver
{

        /**
         * <p>Create a new SAM version 2 handler with default I2CP properties.
         * This constructor expects that the SAM HELLO message has been still
         * answered (and stripped) from the socket input stream.
         *
         * @param s Socket attached to a SAM client
         * @param verMajor SAM major version to manage (should be 2)
         * @param verMinor SAM minor version to manage
         * @param parent bridge holding the shared SAM server state this handler joins
         * @throws SAMException if the version is not supported
         * @throws IOException if an I/O error occurs
         */
        public SAMv2Handler(SocketChannel s, int verMajor, int verMinor,
                             SAMBridge parent) throws SAMException, IOException
        {
            this(s, verMajor, verMinor, new Properties(), parent);
        }

        /**
         * <p>Create a new SAM version 2 handler. This constructor expects that the SAM
         * HELLO message has already been answered and stripped from the socket input
         * stream.
         *
         * @param s Socket attached to a SAM client
         * @param verMajor SAM major version to manage (should be 2)
         * @param verMinor SAM minor version to manage
         * @param i2cpProps properties to configure the I2CP connection (host, port, etc)
         * @param parent bridge holding the shared SAM server state this handler joins
         * @throws SAMException if the version is not supported
         * @throws IOException if an I/O error occurs
         */
        public SAMv2Handler(SocketChannel s, int verMajor, int verMinor,
                            Properties i2cpProps, SAMBridge parent) throws SAMException, IOException
        {
            super(s, verMajor, verMinor, i2cpProps, parent);
        }

        /**
         * <p>Verify the SAM protocol version is supported by this handler.
         *
         * @return true if the major version matches this handler's version
         */
        @Override
        /** <p>Verify SAM protocol version. */
        public boolean verifVersion()
        {
            return (verMajor == 2);
        }

        /**
         * <p>New SAMv2 stream session.
         *
         * @param destKeystream the destination and private key stream of the peer
         * @param direction the STREAM connection direction, "INBOUND" or "OUTBOUND"
         * @param props the parsed STREAM message properties, including the port and options
         * @return the newly created STREAM session
         * @throws IOException if the destination cannot be read from the keystream
         * @throws DataFormatException if the keystream is not in the expected key file format
         * @throws SAMException if a session with this nickname is already registered
         */
        SAMStreamSession newSAMv2StreamSession(String destKeystream, String direction, Properties props )
                throws IOException, DataFormatException, SAMException
        {
            return new SAMv2StreamSession(destKeystream, direction, props, this);
        }

        /**
         * <p>Parse and execute a STREAM message.
         *
         * @param opcode the STREAM sub-command
         * @param props the parsed message properties
         * @return true if the handler should continue processing commands
         */
        @Override
        /** <p>Execute STREAM message. */
        protected boolean execStreamMessage ( String opcode, Properties props )
        {
            if ( getStreamSession() == null )
            {
                _log.error("Rejected a STREAM command -> No stream session on this connection");
                return false;
            }

            if ( opcode.equals ( "SEND" ) )
            {
                return execStreamSend ( props );
            }
            else if ( opcode.equals ( "CONNECT" ) )
            {
                return execStreamConnect ( props );
            }
            else if ( opcode.equals ( "CLOSE" ) )
            {
                return execStreamClose ( props );
            }
            else if ( opcode.equals ( "RECEIVE") )
            {
                return execStreamReceive( props );
            }
            else
            {
                if (_log.shouldWarn())
                    _log.warn("Rejected a STREAM command -> An unknown sub-command" +
                              " (Command: " + opcode + ')');
                return false;
            }
        }

        /**
         * <p>Execute STREAM RECEIVE message.
         *
         * @param props the parameters parsed from the message
         * @return true if the receive was set up, false if the parameters were bad
         */
        private boolean execStreamReceive ( Properties props )
        {
            if (props.isEmpty())
            {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM RECEIVE -> No parameters given");
                return false;
            }

            int id;

            {
                String strid = props.getProperty ( "ID" );

                if ( strid == null )
                {
                    if (_log.shouldWarn())
                        _log.warn("Rejected STREAM RECEIVE -> No stream id given");
                    return false;
                }

                try
                {
                    id = Integer.parseInt ( strid );
                }
                catch ( NumberFormatException e )
                {
                    if (_log.shouldWarn())
                        _log.warn("Rejected STREAM RECEIVE -> The stream id is not a" +
                                  " number (ID: " + strid + ')');
                    return false;
                }
            }

            boolean nolimit = false;

            long limit = 0;
            {
                String strsize = props.getProperty ( "LIMIT" );

                if ( strsize == null )
                {
                    if (_log.shouldWarn())
                        _log.warn("Rejected STREAM RECEIVE -> No limit given");
                    return false;
                }

                if ( strsize.equals( "NONE" ) )
                {
                    nolimit = true;
                }
                else
                {
                    try
                    {
                        limit = Long.parseLong ( strsize );
                    }
                    catch ( NumberFormatException e )
                    {
                        if (_log.shouldWarn())
                            _log.warn("Rejected STREAM RECEIVE -> The limit is not a number" +
                                      " * Given: " + strsize);
                        return false;
                    }

                    if ( limit < 0 )
                    {
                        if (_log.shouldWarn())
                            _log.warn("Rejected STREAM RECEIVE -> That limit is out of protocol" +
                              " limits (Limit: " + limit + " bytes)");
                        return false;
                    }
                }
            }

            getStreamSession().setReceiveLimit ( id, limit, nolimit );

            return true;
        }

}
