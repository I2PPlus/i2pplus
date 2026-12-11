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
import net.i2p.data.DataStructure;
import net.i2p.data.StructureTest;

/**
 * <p>Tests AbuseReason data structure serialization.
 *
 */
public class AbuseReasonTest extends StructureTest {
    @Override
    public DataStructure createDataStructure() throws DataFormatException {
        AbuseReason res = new AbuseReason();
        res.setReason("Because they're mean");
        return res;
    }

    @Override
    public DataStructure createStructureToRead() {
        return new AbuseReason();
    }
}
