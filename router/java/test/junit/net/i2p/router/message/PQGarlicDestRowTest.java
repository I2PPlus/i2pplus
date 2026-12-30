package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.GeneralSecurityException;

import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyGenerator;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;

import org.junit.Test;

/**
 * <p>The row written when a post-quantum garlic message produces no cloves.
 *
 * <p>The row described the session instead of naming the destination: {@code Our session with
 * it: classic only} is written by the plain-ratchet branch, and a plain ratchet key manager
 * holding a post-quantum key is exactly what a PQ-only destination is built with, so the row
 * asserted the opposite of the session it was holding. 681,832 of these failures on a live
 * router in 3h30m named nothing at all - no destination, no peer - so a reader could not tell
 * which of their services the traffic was aimed at.
 *
 * @since 0.9.72+
 */
public class PQGarlicDestRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public PQGarlicDestRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>The cause on every one of the 681,832 live rows. */
    private static final String CAUSE = "No session tags available";

    /** <p>The payload size that appeared most often in the sampled live rows. */
    private static final int SIZE = 2354;

    /**
     * <p>The router's own key manager has no destination, and a row that printed an empty
     * bracket would put a broken link where the destination belongs.
     */
    @Test
    public void theRouterKeyManagerNamesNoDestination() {
        assertEquals("no segment for the router's own SKM", "", GarlicMessageParser.pqDecryptDestSegment(null));
    }

    /**
     * <p>A client destination is named by eight characters of base32 in brackets - the only
     * form the console linkifier turns into a link, and the form that resolves to this
     * destination's lease set page.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void theSegmentBracketsEightBase32Characters() throws GeneralSecurityException {
        Destination dest = dest();
        String segment = GarlicMessageParser.pqDecryptDestSegment(dest);
        String tag = dest.toBase32().substring(0, 8);
        assertEquals("Destination: [" + tag + "]", segment);
        assertTrue("the tag is base32: " + segment, segment.matches("Destination: \\[[a-z2-7]{8}\\]"));
    }

    /**
     * <p>The segment never asserts a session type. The claim it replaces was false for a PQ-only
     * destination, and the cause already says what the session is missing.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void theSegmentNeverClaimsASessionType() throws GeneralSecurityException {
        String segment = GarlicMessageParser.pqDecryptDestSegment(dest());
        assertFalse("no session claim: " + segment, segment.toLowerCase().contains("session"));
        assertFalse("no key-type claim: " + segment, segment.contains("classic"));
    }

    /**
     * <p>The measured live row, with the destination in it. It keeps one arrow, names the
     * destination and the payload size, and every emitted line stays inside the page.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void theRowNamesTheDestinationAndStaysInsideThePage() throws GeneralSecurityException {
        String segment = GarlicMessageParser.pqDecryptDestSegment(dest());
        String row = GarlicMessageParser.pqDecryptFailRow(EncType.MLKEM768_X25519, CAUSE, SIZE,
                                                          segment, "");
        assertEquals("one arrow: " + row, 1, row.split("->").length - 1);
        assertTrue("the destination is named: " + row, row.contains(segment));
        assertTrue("the payload size is there: " + row, row.contains("Data size: 2354 bytes"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A destination with no keys yet renders no base32 at all, and the helper writes no
     * segment rather than an empty bracket - a bare {@code []} reads as a broken link and
     * names nothing.
     */
    @Test
    public void anUnfilledDestinationWritesNoSegment() {
        assertEquals("no segment for a destination with no keys",
                     "", GarlicMessageParser.pqDecryptDestSegment(new Destination()));
    }

    /**
     * <p>The bare tag is the same eight characters the segment carries, and two destinations
     * give two different ones - the throttle key for this row is built from the tag, so a
     * minute of traffic to one service must not silence another service's failures.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void twoDestinationsGiveTwoTags() throws GeneralSecurityException {
        Destination one = dest();
        Destination two = dest();
        String segment = GarlicMessageParser.pqDecryptDestSegment(one);
        String tag = GarlicMessageParser.pqDecryptDestTag(one);
        assertEquals("the segment is the tag in brackets: " + segment,
                     "Destination: [" + tag + "]", segment);
        assertEquals("the tag is stable for one destination",
                     tag, GarlicMessageParser.pqDecryptDestTag(one));
        assertFalse("distinct destinations, distinct keys: " + tag,
                    tag.equals(GarlicMessageParser.pqDecryptDestTag(two)));
    }

    /**
     * <p>The router's own key manager has no destination, and its throttle key stays the bare
     * one rather than gaining a trailing separator with nothing after it.
     */
    @Test
    public void theRouterKeyManagerGivesNoTag() {
        assertEquals("", GarlicMessageParser.pqDecryptDestTag(null));
        assertEquals("", GarlicMessageParser.pqDecryptDestTag(new Destination()));
    }

    /**
     * <p>A Destination with an encryption key, a signing key and an empty certificate - the
     * minimum that renders a base32 tag.
     *
     * @return the destination
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    private static Destination dest() throws GeneralSecurityException {
        Object[] enc = KeyGenerator.getInstance().generatePKIKeypair();
        Object[] sig = KeyGenerator.getInstance().generateSigningKeypair();
        Destination dest = new Destination();
        dest.setPublicKey((PublicKey) enc[0]);
        dest.setSigningPublicKey((SigningPublicKey) sig[0]);
        dest.setCertificate(new Certificate());
        return dest;
    }
}
