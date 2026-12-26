package net.i2p.router.naming;

import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.Test;

import net.i2p.data.Destination;

/**
 * <p>How many destinations one host may carry is bounded by the blockfile, not
 * by taste.
 *
 * <p>The naming database stores a host's whole destination list as one value,
 * and the span that stores it writes the value's length as a 16-bit count and
 * drops, rather than truncates, anything longer. Each destination in the list
 * costs its raw key plus its properties, whose values may each be up to
 * {@code MAX_VALUE_LENGTH}, so a list of eight with two max-size properties each
 * costs more than the count can carry and the host loses every destination it
 * had. These cases pin the cap below the point where that happens. From
 * internal report J-016.
 *
 * @since 0.9.72+
 */
public class BlockfileNamingServiceDestsPerHostTest {

    /** <p>Largest value a blockfile span stores, the 16-bit length it writes. */
    private static final int VALUE_LENGTH_LIMIT = 65535;

    /**
     * <p>Properties carried by each destination. Two is what makes the list
     * large enough to measure: one max-size property per destination stays inside
     * the limit even at eight destinations.
     */
    private static final int PROPS_PER_DEST = 2;

    /** <p>Stock EdDSA destination used for every member of the list. */
    private static final String DEST_B64 =
        "-KR6qyfPWXoN~F3UzzYSMIsaRy4quickbrownfoxXSzUQXQdi2Af1TV2UMH3PpPuNu-GwrqihwmLSkPFg4fv4yQQ"
        + "Y3E10VeQVuI67dn5vlan3NGMsjqxoXTSHHt7C3nX3szXK90JSoO~tRMDl1xyqtKm94-RpIyNcLXofd0H6b02683C"
        + "QIjb-7JiCpDD0zharm6SU54rhdisIUVXpi1xYgg2pKVpssL~KCp7RAGzpt2rSgz~RHFsecqGBeFwJdiko-6CYW~t"
        + "cBcigM8ea57LK7JjCFVhOoYTqgk95AG04-hfehnmBtuAFHWklFyFh88x6mS9sbVPvi-am4La0G0jvUJw9a3wQ67j"
        + "Mr6KWQ~w~bFe~FDqoZqVXl8t88qHPIvXelvWw2Y8EMSF5PJhWw~AZfoWOA5VQVYvcmGzZIEKtFGE7bgQf3rFtJ2F"
        + "Atig9XXBsoLisHbJgeVb29Ew5E7bkwxvEe9NYkIqvrKvUAt1i55we0Nkt6xlEdhBqg6xXOyIAAAA";

    /** <p>Class name of the entry the naming service stores for one host. */
    private static final String ENTRY_CLASS =
        "net.i2p.router.naming.BlockfileNamingService$DestEntry";

    /** <p>Class name of the serializer that writes that entry to the database. */
    private static final String SERIALIZER_CLASS =
        "net.i2p.router.naming.BlockfileNamingService$DestEntrySerializerV4";

    /**
     * <p>Runs the destination-cap cases; JUnit instantiates one of these per test.
     */
    public BlockfileNamingServiceDestsPerHostTest() {}

    /**
     * <p>An entry holding exactly the cap's worth of destinations, each with
     * max-size properties, still fits the length the span writes.
     *
     * @throws Exception if the private serializer or its constants cannot be read
     */
    @Test
    public void anEntryAtTheCapFitsTheBlockfileValueLength() throws Exception {
        int cap = readInt("MAX_DESTS_PER_HOST");
        int size = serializedSize(cap);
        // The properties have to be as big as the database allows, or the case
        // measures a list that would never overflow anyway.
        assertTrue("entry of " + cap + " dests is only " + size + " bytes, too small to overflow",
                   size > cap * maxValueLength());
        assertTrue(cap + " dests serialize to " + size + " bytes, over the " + VALUE_LENGTH_LIMIT +
                   " the span stores", size <= VALUE_LENGTH_LIMIT);
    }

    /**
     * <p>The eight destinations allowed before the cap was lowered do not fit,
     * which is what the cap is there to prevent.
     *
     * @throws Exception if the private serializer or its constants cannot be read
     */
    @Test
    public void eightDestinationsOverflowTheBlockfileValueLength() throws Exception {
        int cap = readInt("MAX_DESTS_PER_HOST");
        assertTrue("cap of " + cap + " no longer sits below the eight that overflow", cap < 8);
        int size = serializedSize(8);
        assertTrue("8 dests serialize to " + size + " bytes, which the span stores after all",
                   size > VALUE_LENGTH_LIMIT);
    }

    /**
     * <p>Serializes an entry for one host carrying n destinations, each with
     * {@link #PROPS_PER_DEST} properties of the longest value the database
     * accepts.
     *
     * @param n destinations to store, at least one
     * @return length in bytes of the value the naming service would write
     * @throws Exception if the entry cannot be built or serialized
     */
    private static int serializedSize(int n) throws Exception {
        String big = maxValue();
        Destination d = new Destination(DEST_B64);
        Class<?> entryCls = Class.forName(ENTRY_CLASS);
        Constructor<?> ctor = entryCls.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object entry = ctor.newInstance();
        List<Destination> dests = new ArrayList<>(n);
        List<Properties> propsList = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Properties p = new Properties();
            for (int j = 0; j < PROPS_PER_DEST; j++)
                p.setProperty("key" + j, big);
            dests.add(d);
            propsList.add(p);
        }
        set(entry, "dest", dests.get(0));
        set(entry, "props", propsList.get(0));
        if (n > 1) {
            set(entry, "destList", dests);
            set(entry, "propsList", propsList);
        }
        Class<?> serCls = Class.forName(SERIALIZER_CLASS);
        Constructor<?> serCtor = serCls.getDeclaredConstructor();
        serCtor.setAccessible(true);
        Method getBytes = serCls.getMethod("getBytes", Object.class);
        getBytes.setAccessible(true);
        return ((byte[]) getBytes.invoke(serCtor.newInstance(), entry)).length;
    }

    /**
     * <p>Longest property value the naming service accepts.
     *
     * @return maximum value length in characters
     * @throws Exception if the constant cannot be read
     */
    private static int maxValueLength() throws Exception {
        return readInt("MAX_VALUE_LENGTH");
    }

    /**
     * <p>A property value of the maximum accepted length.
     *
     * @return the value, one character repeated up to the maximum
     * @throws Exception if the maximum length cannot be read
     */
    private static String maxValue() throws Exception {
        int max = maxValueLength();
        StringBuilder sb = new StringBuilder(max);
        for (int i = 0; i < max; i++)
            sb.append('v');
        return sb.toString();
    }

    /**
     * <p>Reads one of the naming service's private limits, so the test follows
     * the code instead of repeating it.
     *
     * @param name field name of the constant to read
     * @return the constant's value
     * @throws Exception if the field does not exist or is not an int
     */
    private static int readInt(String name) throws Exception {
        Field f = BlockfileNamingService.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    /**
     * <p>Sets one field of the package-private entry the serializer consumes.
     *
     * @param entry the entry to modify
     * @param name field name to set
     * @param value value to store in that field
     * @throws Exception if the field does not exist
     */
    private static void set(Object entry, String name, Object value) throws Exception {
        Field f = entry.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(entry, value);
    }
}
