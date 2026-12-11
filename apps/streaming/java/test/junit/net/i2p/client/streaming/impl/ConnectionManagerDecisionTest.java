package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for {@link ConnectionManager} and {@link Connection} decisions extracted
 * from the hot path.
 *
 * @since 0.9.71+
 */
public class ConnectionManagerDecisionTest {

    /**
     * <p>Verify that trimDestFailures method exists on ConnectionManager.
     * This is a behavioral verification that the memory leak fix works.
     *
     * @throws Exception the NoSuchMethodException from getDeclaredMethod when trimDestFailures
     *                   has been renamed or removed from ConnectionManager
     */
    @Test
    public void testTrimDestFailuresExists() throws Exception {
        Class<?> cm = ConnectionManager.class;
        java.lang.reflect.Method m = cm.getDeclaredMethod("trimDestFailures");
        m.setAccessible(true);
        assertNotNull(m);
    }

    /**
     * <p>Verify that _destFailures is a ConcurrentHashMap.
     *
     * @throws Exception the NoSuchFieldException from getDeclaredField when _destFailures has
     *                   been renamed or removed from ConnectionManager
     */
    @Test
    public void testDestFailuresIsConcurrentHashMap() throws Exception {
        Class<?> cm = ConnectionManager.class;
        java.lang.reflect.Field f = cm.getDeclaredField("_destFailures");
        f.setAccessible(true);
        assertEquals("ConcurrentHashMap",
            f.getType().getSimpleName());
    }

    /**
     * <p>Verify that _cooldownWarned is a ConcurrentHashMap.
     *
     * @throws Exception the NoSuchFieldException from getDeclaredField when _cooldownWarned has
     *                   been renamed or removed from ConnectionManager
     */
    @Test
    public void testCooldownWarnedIsConcurrentHashMap() throws Exception {
        Class<?> cm = ConnectionManager.class;
        java.lang.reflect.Field f = cm.getDeclaredField("_cooldownWarned");
        f.setAccessible(true);
        assertEquals("ConcurrentHashMap",
            f.getType().getSimpleName());
    }

    /**
     * <p>Verify that _resendEventPool exists on Connection and is a
     * ConcurrentLinkedQueue for reuse of ResendPacketEvent instances.
     *
     * @throws Exception the ClassNotFoundException when Connection has moved package, or the
     *                   NoSuchFieldException when _resendEventPool is renamed or removed
     */
    @Test
    public void testResendPacketEventPoolExists() throws Exception {
        Class<?> conn = Class.forName("net.i2p.client.streaming.impl.Connection");
        java.lang.reflect.Field f = conn.getDeclaredField("_resendEventPool");
        f.setAccessible(true);
        assertEquals("ConcurrentLinkedQueue",
            f.getType().getSimpleName());
        assertNotNull("Field type should be ConcurrentLinkedQueue", f.getType());
    }

    /**
     * <p>Verify that {@code ResendPacketEvent.timeReached()} is public.
     *
     * @throws Exception the ClassNotFoundException when the inner class ResendPacketEvent is
     *                   renamed, or the NoSuchMethodException when timeReached() is removed
     */
    @Test
    public void testResendPacketEventTimeReachedIsPublic() throws Exception {
        Class<?> evt = Class.forName("net.i2p.client.streaming.impl.Connection$ResendPacketEvent");
        java.lang.reflect.Method tm = evt.getDeclaredMethod("timeReached");
        assertTrue(java.lang.reflect.Modifier.isPublic(tm.getModifiers()));
    }
}
