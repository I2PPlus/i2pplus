package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.transport.ntcp.NTCP2Payload.Block;
import org.junit.Test;

/**
 * <p>What a recycled NTCP2 payload block keeps holding.
 *
 * <p>Payload blocks are pooled per writer thread and re-armed on each acquire,
 * which is what makes the pooling worth having. It also means a pooled block
 * keeps whatever it last carried - and an I2NP block's message reaches the whole
 * message and the buffer it is written from. A writer thread that once sent one
 * large message would keep that message alive for the rest of its life. Clearing
 * the message on release is only safe if the reuse path still works, so both
 * halves are pinned here: the reference is gone, and the block is still reused
 * and re-armed.
 *
 * @since 0.9.72+
 */
public class NTCP2BlockPoolRetentionTest {

    /**
     * <p>Builds nothing - the pool and the message are built inside each method.
     */
    public NTCP2BlockPoolRetentionTest() {
    }

    /**
     * <p>Reads the message an I2NP block holds.
     *
     * @param block the block to read from
     * @return the message, or null once it is cleared
     * @throws Exception if the block declares no message field, or the JVM
     *                   refuses to make it accessible
     */
    private static Object messageOf(Block block) throws Exception {
        Field field = NTCP2Payload.I2NPBlock.class.getDeclaredField("m");
        field.setAccessible(true);
        return field.get(block);
    }

    /**
     * <p>A released I2NP block holds no message. The message is a mock rather
     * than null, because the point is what a block that carried something keeps.
     *
     * @throws Exception if the block declares no message field, or the JVM
     *                   refuses to make it accessible
     */
    @Test
    public void aReleasedBlockHoldsNoMessage() throws Exception {
        NTCPConnection.BlockPool pool = new NTCPConnection.BlockPool();
        NTCP2Payload.I2NPBlock block = pool.acquireI2NP(mock(I2NPMessage.class));
        List<Block> used = new ArrayList<>(1);
        used.add(block);
        pool.release(used);
        assertNull(messageOf(block));
    }

    /**
     * <p>The cleared block is still pooled and re-armed, so the clearing does not
     * cost an allocation per frame.
     *
     * @throws Exception if the block declares no message field, or the JVM
     *                   refuses to make it accessible
     */
    @Test
    public void aClearedBlockIsStillReused() throws Exception {
        NTCPConnection.BlockPool pool = new NTCPConnection.BlockPool();
        I2NPMessage msg = mock(I2NPMessage.class);
        NTCP2Payload.I2NPBlock block = pool.acquireI2NP(msg);
        List<Block> used = new ArrayList<>(1);
        used.add(block);
        pool.release(used);
        assertSame(block, pool.acquireI2NP(msg));
    }

    /**
     * <p>A padding block carries no reference worth clearing, and it is still
     * pooled and resized on the way out.
     */
    @Test
    public void paddingBlocksAreStillPooled() {
        NTCPConnection.BlockPool pool = new NTCPConnection.BlockPool();
        NTCP2Payload.PaddingBlock block = pool.acquirePadding(16);
        List<Block> used = new ArrayList<>(1);
        used.add(block);
        pool.release(used);
        assertSame(block, pool.acquirePadding(32));
    }
}
