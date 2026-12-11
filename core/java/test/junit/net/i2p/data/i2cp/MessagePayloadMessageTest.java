package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.Payload;
import net.i2p.data.PayloadTest;

/**
 * <p>Test harness for loading / storing SendMessageMessage objects.
 *
 */
public class MessagePayloadMessageTest extends I2CPTstBase {
    @Override
    public I2CPMessageImpl createDataStructure() throws DataFormatException {
        return new MessagePayloadMessage(321, 123, (Payload) (new PayloadTest()).createDataStructure());
    }

    @Override
    public I2CPMessageImpl createStructureToRead() {
        return new MessagePayloadMessage();
    }
}
