package net.i2p.sam;

/**
 * <p>A V3 session.
 *
 * @since 0.9.25 moved from {@link SAMv3Handler}
 */
interface Session extends SAMMessageSess {
    /**
     * <p>The nickname the client registered this session under, which is the key
     * it is filed and removed by in the SessionsDB.
     *
     * @return the registered nickname
     */
    String getNick();
}

