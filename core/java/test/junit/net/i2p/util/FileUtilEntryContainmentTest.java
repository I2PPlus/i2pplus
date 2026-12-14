package net.i2p.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests {@link FileUtil#isEntryInsideTarget}, the containment test
 * {@link FileUtil#extractZip} runs on every entry name before it writes anything.
 * An archive names its paths with {@code /} separators and a {@code ..} segment is
 * how a zip-slip archive escapes the directory it is unpacked into, so the
 * predicate has to count segments rather than look for a substring: the shape it
 * replaces refused every name carrying two dots anywhere, including a plain
 * filename like a..b.jar, while letting a Windows-style {@code ..\..\evil} through
 * on the one platform where the backslash is a separator.
 *
 * <p>No filesystem is touched - the predicate is a function of the name alone.
 *
 * @since 0.9.72+
 */
public class FileUtilEntryContainmentTest {

    /**
     * <p>Runs the containment cases; it holds no state.
     */
    public FileUtilEntryContainmentTest() {}

    /**
     * <p>Whether a name is expected to stay inside the extraction directory.
     *
     * @param name the entry name to test
     * @param expected true if the name is expected to be accepted
     */
    private static void check(String name, boolean expected) {
        assertEquals("entry [" + name + "] expected " + expected, expected,
                     FileUtil.isEntryInsideTarget(name));
    }

    /**
     * <p>A name that only carries two dots inside a filename is an ordinary file,
     * and a {@code ..} that walks back and comes back down stays inside the target.
     * Both were refused by the substring test this replaces, which is why an archive
     * holding a file named a..b.jar failed an update outright.
     */
    @Test
    public void aNameThatOnlyLooksLikeTraversalIsAccepted() {
        for (String name : new String[] {"lib/a..b.jar", "a..b", "....", "a/..b/c",
                                         "lib/../lib/i2p.jar", "a/b/../../c",
                                         "./lib/i2p.jar", "./x", "lib/./x/./y",
                                         "/lib/i2p.jar", "/x", "lib/", "lib//x",
                                         "a/b/c", "docs/themes/console.css", ""}) {
            check(name, true);
        }
    }

    /**
     * <p>A {@code ..} segment that leaves the extraction directory is refused, on
     * either separator, including the single step to the parent of the target and
     * the archive that walks out only after going down first.
     */
    @Test
    public void aNameThatLeavesTheTargetDirectoryIsRefused() {
        for (String name : new String[] {"..", "../", "../evil.txt",
                                         "../../etc/passwd", "lib/../../evil",
                                         "a/b/../../../c", "..\\evil.txt",
                                         "..\\..\\evil.txt", "lib\\..\\..\\evil",
                                         "x/..\\..\\y"}) {
            check(name, false);
        }
    }

    /**
     * <p>A {@code ..} that ends back at the target directory itself, rather than
     * above it, is inside it: the entry describes the extraction directory, not a
     * path outside it.
     */
    @Test
    public void aNameEndingBackAtTheTargetDirectoryIsAccepted() {
        for (String name : new String[] {"lib/..", "lib/../", "a/../b/.."}) {
            check(name, true);
        }
    }
}
