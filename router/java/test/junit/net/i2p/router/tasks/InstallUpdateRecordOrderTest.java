package net.i2p.router.tasks;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Assume;
import org.junit.Test;

/**
 * <p>Tests the order {@code installUpdates()} makes its two durable writes in: the
 * archive is extracted first, and the record that an update was installed is
 * written only once that succeeded. Written before the extract, an update that
 * failed halfway was still recorded as installed with the running version
 * pinned as the previous one, so nothing retried and the console reported a
 * version the router was not running.
 *
 * <p>The path runs at startup against a real Router with the new jars already on
 * disk, which no unit test can drive, so the pin is on the source: the extract
 * call must precede the save, the save must sit behind the success check, and
 * the record must still be built before the extract, since reading
 * {@code RouterVersion} loads that class and after the extract this JVM runs old
 * classes over new jars.
 *
 * @since 0.9.72+
 */
public class InstallUpdateRecordOrderTest {

    /**
     * <p>Runs the ordering checks; it holds no state.
     */
    public InstallUpdateRecordOrderTest() {}

    /**
     * <p>The body of {@code installUpdates()}, read out of the source file, up to
     * and including the line that closes it.
     *
     * @return the method body
     * @throws Exception if the source file cannot be read
     */
    private static String installUpdatesBody() throws Exception {
        File src = new File("router/java/src/net/i2p/router/tasks/InstallUpdate.java");
        if (!src.isFile()) {src = new File("src/net/i2p/router/tasks/InstallUpdate.java");}
        Assume.assumeTrue("source not available", src.isFile());
        String[] lines = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8).split("\n");
        StringBuilder buf = new StringBuilder(8192);
        boolean in = false;
        for (String line : lines) {
            if (!in) {
                if (line.contains("public static void installUpdates(Router r)")) {in = true;}
                else {continue;}
            }
            buf.append(line).append('\n');
            if (line.equals("    }")) {break;}
        }
        if (!in) {fail("installUpdates() not found in the source");}
        return buf.toString();
    }

    /**
     * <p>The extract happens before anything is written to the config, and the
     * write is guarded by the extract's own result.
     *
     * @throws Exception if the source file cannot be read
     */
    @Test
    public void theRecordIsWrittenOnlyAfterASuccessfulExtract() throws Exception {
        String body = installUpdatesBody();
        int extract = body.indexOf("FileUtil.extractZip(updateFile");
        int save = body.indexOf("r.saveConfig(config");
        assertTrue("no extract call found", extract >= 0);
        assertTrue("no config write found", save >= 0);
        assertTrue("the record must be written after the extract", extract < save);
        int guard = body.indexOf("if (ok)", extract);
        assertTrue("the write must sit behind the extract's result", guard >= 0 && guard < save);
    }

    /**
     * <p>The record is still built before the extract, so every class it needs is
     * loaded while the running classes and the jars on disk still agree.
     *
     * @throws Exception if the source file cannot be read
     */
    @Test
    public void theRecordIsBuiltBeforeTheExtract() throws Exception {
        String body = installUpdatesBody();
        int extract = body.indexOf("FileUtil.extractZip(updateFile");
        int built = body.indexOf("config.put(\"router.previousVersion\"");
        assertTrue("the record is not built at all", built >= 0);
        assertTrue("the record must be built before the extract", built < extract);
    }
}
