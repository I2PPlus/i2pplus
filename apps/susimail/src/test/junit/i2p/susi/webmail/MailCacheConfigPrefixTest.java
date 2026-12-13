package i2p.susi.webmail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.util.Properties;

import i2p.susi.util.Config;

import org.junit.Test;

/**
 * <p>Pins the config prefix the mail cache reads its settings under.
 *
 * <p>The prefix is static state on {@code Config}, and only {@code WebMail}'s static
 * initializer set it. A {@code MailCache} reached before any {@code WebMail} looked
 * up {@code pop3.leave.on.server} with no prefix at all, found nothing in the
 * shipped defaults (which name the key {@code susimail.pop3.leave.on.server}), and
 * read the setting as false. The shipped default is true, so the failure is in the
 * mail-loss direction: the server copy of every fetched message is deleted whatever
 * the operator has set.
 *
 * @since 0.9.72+
 */
public class MailCacheConfigPrefixTest {

    /**
     * <p>JUnit builds one instance per test method; the prefix under test is static
     * state, so each case states the prefix it needs rather than inheriting one.
     */
    public MailCacheConfigPrefixTest() {
    }

    /**
     * <p>Loading the cache with nothing else in sight still resolves the setting.
     * The fresh class loader is what makes that claim mean something: in this JVM
     * {@code WebMail} may already be initialized by another test and have set the
     * prefix, so it cannot show what {@code MailCache} does on its own. A loader
     * with no parent holds a private copy of both classes, and nothing else has
     * touched them.
     *
     * <p>The defaults are handed to that copy rather than read from it: a
     * {@code URLClassLoader} with no parent does not resolve a leading slash in a
     * resource name, which is a property of the harness, not of the webmail.
     *
     * @throws ClassNotFoundException if the private copy holds neither class
     * @throws NoSuchMethodException if {@code Config} lacks the accessor under test
     * @throws IllegalAccessException if the reflective call is refused
     * @throws InvocationTargetException if the call itself throws
     * @since 0.9.72+
     */
    @Test
    public void loadingTheCacheAloneResolvesTheLeaveOnServerSetting() throws Exception {
        URL webmail = MailCache.class.getProtectionDomain().getCodeSource().getLocation();
        CodeSource coreSource = net.i2p.util.I2PAppThread.class.getProtectionDomain()
                                                               .getCodeSource();
        URL core = coreSource.getLocation();
        ClassLoader isolated = new URLClassLoader(new URL[] {webmail, core}, null);

        // the defaults, in the private copy, under the name the shipped file uses
        Properties shipped = new Properties();
        shipped.setProperty("susimail.pop3.leave.on.server", "true");
        Class<?> cfg = Class.forName("i2p.susi.util.Config", true, isolated);
        cfg.getMethod("setShippedDefaultsForTest", Properties.class).invoke(null, shipped);
        // a prefix that resolves nothing, standing in for "WebMail never loaded"
        cfg.getMethod("setPrefix", String.class).invoke(null, "no-such-prefix");
        Method getProperty = cfg.getMethod("getProperty", String.class);
        assertNull("the unprefixed state must resolve nothing",
                   getProperty.invoke(null, "pop3.leave.on.server"));

        // loading the cache is what runs its initializer
        Class<?> cache = Class.forName("i2p.susi.webmail.MailCache", true, isolated);
        assertEquals("i2p.susi.webmail.MailCache", cache.getName());
        Object value = getProperty.invoke(null, "pop3.leave.on.server");
        assertNotNull("loading MailCache must set the config prefix it reads under", value);
        assertEquals("true", value);
    }

    /**
     * <p>The state that produced the defect: with no prefix set, the same lookup
     * finds nothing, and {@code Boolean.parseBoolean(null)} is false - which is
     * "delete from the server".
     */
    @Test
    public void withoutThePrefixTheSettingIsNotFound() {
        Config.setPrefix("nothing-at-all");
        assertNull("an unprefixed lookup must miss the shipped key",
                   Config.getProperty("pop3.leave.on.server"));
        Config.setPrefix("susimail");
        assertEquals("true", Config.getProperty("pop3.leave.on.server"));
    }
}
