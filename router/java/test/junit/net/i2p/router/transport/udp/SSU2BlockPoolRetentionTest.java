package net.i2p.router.transport.udp;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.i2p.router.transport.udp.SSU2Payload.Block;
import org.junit.Test;

/**
 * <p>What a recycled SSU2 payload block keeps holding.
 *
 * <p>Payload blocks are pooled per thread and re-armed on each acquire, which is
 * what makes the pooling worth having. It also means a pooled block keeps
 * whatever it last carried - and the message state every one of these blocks
 * holds reaches the whole outbound message and its fragment buffers. An SSU2
 * sender thread that once built one large message would keep that message alive
 * for the rest of its life. Clearing the state on release is only safe if the
 * reuse path still works, so both halves are pinned here: the reference is gone,
 * and the block is still reused and re-armed.
 *
 * @since 0.9.72+
 */
public class SSU2BlockPoolRetentionTest {

    /**
     * <p>Builds nothing - the pool and the message state are built inside each
     * method.
     */
    public SSU2BlockPoolRetentionTest() {
    }

    /**
     * <p>Reads the message state a block holds.
     *
     * @param block the block to read from
     * @param owner the class declaring the field
     * @return the state, or null once it is cleared
     * @throws Exception if the class declares no such field, or the JVM refuses
     *                   to make it accessible
     */
    private static Object stateOf(Block block, Class<?> owner) throws Exception {
        Field field = owner.getDeclaredField("m");
        field.setAccessible(true);
        return field.get(block);
    }

    /**
     * <p>Acquires one block of each pooled type against a real message state,
     * then returns all three.
     *
     * @param pool the pool to use
     * @param state the message state the blocks are built with
     * @throws Exception if a block holds no message-state field
     */
    private static void writeAndRelease(PacketBuilder2.BlockPool pool, OutboundMessageState state)
        throws Exception {
        List<Block> used = new ArrayList<>(3);
        used.add(pool.acquireI2NP(state));
        used.add(pool.acquireFirstFrag(state));
        used.add(pool.acquireFollowFrag(state, 3));
        pool.release(used);
    }

    /**
     * <p>A released block holds no message state. The state is a mock rather than
     * null, because the point is what a block that carried something keeps.
     *
     * @throws Exception if a block declares no message-state field, or the JVM
     *                   refuses to make it accessible
     */
    @Test
    public void aReleasedBlockHoldsNoMessageState() throws Exception {
        PacketBuilder2.BlockPool pool = new PacketBuilder2.BlockPool();
        OutboundMessageState state = mock(OutboundMessageState.class);
        SSU2Payload.I2NPBlock i2np = pool.acquireI2NP(state);
        SSU2Payload.FirstFragBlock first = pool.acquireFirstFrag(state);
        SSU2Payload.FollowFragBlock follow = pool.acquireFollowFrag(state, 3);
        List<Block> used = new ArrayList<>(3);
        used.add(i2np);
        used.add(first);
        used.add(follow);
        pool.release(used);
        assertNull(stateOf(i2np, SSU2Payload.I2NPBlock.class));
        assertNull(stateOf(first, SSU2Payload.FirstFragBlock.class));
        assertNull(stateOf(follow, SSU2Payload.FollowFragBlock.class));
    }

    /**
     * <p>The blocks are still pooled and re-armed after being cleared: the reuse
     * path hands back the same instance and sets its state again, so clearing on
     * release cannot cost an allocation per packet.
     *
     * @throws Exception if a block holds no message-state field
     */
    @Test
    public void aClearedBlockIsStillReused() throws Exception {
        PacketBuilder2.BlockPool pool = new PacketBuilder2.BlockPool();
        OutboundMessageState state = mock(OutboundMessageState.class);
        writeAndRelease(pool, state);
        SSU2Payload.I2NPBlock reused = pool.acquireI2NP(state);
        List<Block> again = new ArrayList<>(1);
        again.add(reused);
        pool.release(again);
        assertSame(reused, pool.acquireI2NP(state));
        SSU2Payload.FollowFragBlock follow = pool.acquireFollowFrag(state, 4);
        again.set(0, follow);
        pool.release(again);
        assertSame(follow, pool.acquireFollowFrag(state, 5));
    }
}
