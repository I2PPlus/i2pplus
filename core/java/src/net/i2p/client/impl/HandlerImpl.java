package net.i2p.client.impl;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.I2PAppContext;
import net.i2p.util.Log;

/**
 * <p>Base class for handling I2CP messages.
 *
 */
abstract class HandlerImpl implements I2CPMessageHandler {
    /** <p>The logger. */
    protected final Log _log;
    /** <p>The message type this handler is registered for. */
    private final int _type;
    /** <p>The application context. */
    protected final I2PAppContext _context;

    /**
     * <p>Store the app context and handler message type.
     *
     * @param context the application context, whose log manager supplies the handler logger
     * @param type the I2CP message type this handler is registered for
     */
    public HandlerImpl(I2PAppContext context, int type) {
        _context = context;
        _type = type;
        _log = context.logManager().getLog(getClass());
    }

    /**
     * <p>Return the message type.
     *
     * @return the message type this handler was registered for
     */
    @Override
    public int getType() {
        return _type;
    }
}
