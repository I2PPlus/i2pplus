package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A token's expiry is kept in the milliseconds it was handed in, not in 1024 ms
 * units squeezed into an int. An int of those units runs past its range in 2039,
 * and the unsigned read back on the way out turns an expired token into one that
 * looks further away than any other - every token the router holds at once.
 */
public class TokenExpiryTest {

    /**
     * <p>Holds the expiry cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public TokenExpiryTest() {
    }

    /**
     * <p>An expiry past the range of an int of 1024 ms units comes back exactly as
     * it went in, so the comparison against the clock is the comparison the
     * caller asked for.
     */
    @Test
    public void testExpiryPastTheIntHorizonRoundTrips() {
        // 2^31 units of 1024 ms is 2039-09-07; a token issued for two years out
        // is well past it
        long issued = 2_201_352_192_000L;
        long expires = issued + 2L * 365 * 24 * 60 * 60 * 1000L;
        EstablishmentManager.Token token = new EstablishmentManager.Token(42L, expires, issued);
        assertEquals(expires, token.getExpiration());
        assertEquals(issued, token.getWhenAdded());
    }

    /**
     * <p>A token issued today still expires today plus its lifetime - the
     * quantisation the old storage imposed was up to 1023 ms of slack, and a
     * token is accepted or refused against that number.
     */
    @Test
    public void testCurrentExpiryIsExact() {
        long now = System.currentTimeMillis();
        long expires = now + 60 * 60 * 1000L;
        EstablishmentManager.Token token = new EstablishmentManager.Token(7L, expires, now);
        assertEquals(expires, token.getExpiration());
        assertTrue(token.getExpiration() > now);
    }

    /**
     * <p>Two tokens ordered by expiry stay ordered across the horizon the old
     * storage wrapped at - the eviction order is taken from these values.
     */
    @Test
    public void testOrderingSurvivesTheHorizon() {
        long issued = 2_201_352_192_000L;
        EstablishmentManager.Token first =
            new EstablishmentManager.Token(1L, issued + 1000L, issued);
        EstablishmentManager.Token second =
            new EstablishmentManager.Token(2L, issued + 2000L, issued);
        assertTrue(first.getExpiration() < second.getExpiration());
    }
}
