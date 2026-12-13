package net.i2p.router.web;

import static org.junit.Assert.*;

import java.util.Arrays;

import org.junit.Test;

/**
 * <p>Pins how a shell service's argument list is parsed: the two display options in
 * both forms, and what happens to a malformed line.
 *
 * <p>The parser used to take the value of {@code -shellservice.name} from
 * {@code args[i + 1]} with no bound check, so an option left in the last position of
 * a plugins.config line threw {@code ArrayIndexOutOfBoundsException} out of the
 * plugin's constructor, and a line holding only options reached
 * {@code procArgs.get(0)} on an empty list and threw {@code IndexOutOfBoundsException}
 * there. Neither message named the plugin or the arguments, so the console showed an
 * index exception for what is a typo in a config line.
 *
 * @since 0.9.72+
 */
public class ShellServiceArgsTest {

    /**
     * <p>JUnit builds one instance per test method; the parser is static and holds
     * nothing between methods.
     */
    public ShellServiceArgsTest() {
    }

    /**
     * <p>An option in the last position has no value to take: it is dropped, the
     * command list is untouched, and the name falls back to the default.
     */
    @Test
    public void optionInLastPositionIsDropped() {
        ShellService.ShellArgs parsed =
                ShellService.trimArgs(new String[] {"/bin/echo", "-shellservice.name"}, null);
        assertEquals("the command must survive a trailing option",
                     Arrays.asList("/bin/echo"), parsed.procArgs);
        assertEquals("unnamedClient", parsed.name);
        assertEquals("unnamedClient", parsed.displayName);
    }

    /**
     * <p>The display-name option has the same bound, and its fallback is the name
     * that was resolved, not the default.
     */
    @Test
    public void displayOptionInLastPositionFallsBackToTheName() {
        ShellService.ShellArgs parsed =
                ShellService.trimArgs(new String[] {"-shellservice.name=svc",
                                                    "/bin/echo",
                                                    "-shellservice.displayname"}, null);
        assertEquals("svc", parsed.name);
        assertEquals("the display name must fall back to the parsed name",
                     "svc", parsed.displayName);
        assertEquals(Arrays.asList("/bin/echo"), parsed.procArgs);
    }

    /**
     * <p>The space-separated form still consumes its value, so the value is not left
     * behind in the command list.
     */
    @Test
    public void spaceSeparatedOptionsConsumeTheirValues() {
        ShellService.ShellArgs parsed =
                ShellService.trimArgs(new String[] {"/bin/echo",
                                                    "-shellservice.name", "svc",
                                                    "-shellservice.displayname", "My Service",
                                                    "arg1"}, null);
        assertEquals("svc", parsed.name);
        assertEquals("My Service", parsed.displayName);
        assertEquals("neither option nor its value may reach the command list",
                     Arrays.asList("/bin/echo", "arg1"), parsed.procArgs);
    }

    /**
     * <p>The {@code =} form parses without consuming the next argument.
     */
    @Test
    public void equalsFormParsesWithoutConsumingTheNextArgument() {
        ShellService.ShellArgs parsed =
                ShellService.trimArgs(new String[] {"-shellservice.name=svc", "/bin/echo"}, null);
        assertEquals("svc", parsed.name);
        assertEquals(Arrays.asList("/bin/echo"), parsed.procArgs);
    }

    /**
     * <p>A line of options only leaves no command at all. The parser reports that as
     * an empty list; the constructor turns it into a message naming the arguments
     * rather than an index exception.
     */
    @Test
    public void optionsOnlyLeaveNoCommand() {
        ShellService.ShellArgs parsed =
                ShellService.trimArgs(new String[] {"-shellservice.name=svc",
                                                    "-shellservice.displayname=Svc"}, null);
        assertTrue("no command may be invented out of an options-only line",
                   parsed.procArgs.isEmpty());
    }
}
