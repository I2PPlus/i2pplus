/*
 * I2P - An anonymous, secure, and fully-distributed communication network.
 *
 * ShellCommand.java
 * 2004 The I2P Project
 * http://www.i2p.net
 * This code is public domain.
 */

package net.i2p.util;

import net.i2p.I2PAppContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * <p>Passes a command to the OS shell for execution and manages the input and
 * output.
 *
 * @since 0.9.3
 */
@SuppressWarnings("PMD.CloseResource")
public class ShellCommand {

    /**
     * <p>No command is running; each execute* call starts its own CommandThread and waits
     * for it, so nothing is pending at construction.
     */
    public ShellCommand() {}

    /**
     * <p>Holds the result of a shell command.
     *
     * @since 0.9.3
     */
    private static class Result {
        /** <p>Holds a command's exit status and output. */
        private Result() {}
        /** <p>False if the command exited with an error. */
        public volatile boolean commandSuccessful;
    }

    /**
     * <p>Executes a shell command in its own thread.
     *
     */
    private class CommandThread extends I2PAppThread {
        /** <p>The command to run, a String or a String array. */
        private final Object shellCommand;
        /** <p>Environment for the command, null to inherit. */
        private final String[] envp;
        /** <p>Collects the command's exit code and output. */
        private final Result result;

        /**
         * <p>Runs the shell command in a thread with an explicit environment.
         *
         * @param shellCommand either a String or a String[] (since 0.8.3)
         * @param envp environment entries as NAME=value strings, or null to inherit
         * @param res holder for the exit status, written when the thread runs
         */
        CommandThread(Object shellCommand, String[] envp, Result res) {
            super("ShellExec");
            this.shellCommand = shellCommand;
            this.envp = envp;
            this.result = res;
        }

        @Override
        public void run() {
            result.commandSuccessful = execute(shellCommand, envp);
        }
    }

    /**
     * <p>Consumes stream data. Instances of this class, when given the
     * <code>STDOUT</code> and <code>STDERR</code> input streams of a
     * {@code Runtime.exec()} process for example, will prevent blocking
     * during a {@code Process.waitFor()} loop and thereby allow the
     * process to exit properly. This class makes no attempt to preserve the
     * consumed data.
     *
     */
    private static class StreamConsumer extends I2PAppThread {
        /** <p>The stream being consumed. */
        private final BufferedReader bufferedReader;

        /**
         * <p>Reads a stream on its own thread.
         *
         * @param inputStream the stream to consume
         */
        public StreamConsumer(InputStream inputStream) {
            super("ShellConsm");
            InputStreamReader inputStreamReader = new InputStreamReader(inputStream, StandardCharsets.UTF_8);
            this.bufferedReader = new BufferedReader(inputStreamReader);
        }

        @Override
        public void run() {
            try {
                while (bufferedReader.readLine() != null) {
                    // Just like a Hoover.
                }
            } catch (IOException e) {
                // Don't bother.
            }
        }
    }

    /**
     * <p>Passes a command to the shell for execution. This method blocks until
     * all of the command's resulting shell processes have completed. Any output
     * produced by the executed command will not be displayed.
     *
     * @param  commandArray The command for the shell to execute,
     * as a String[].
     * See {@code Runtime.exec(}String[]) for more info.
     *
     * @return              <code>true</code> if the spawned shell process
     * returns an exit status of 0 (indicating success),
     * else <code>false</code>.
     *
     * @since 0.9.38
     */
    public boolean executeSilentAndWait(String[] commandArray) {
        return execute(commandArray, null);
    }

    /**
     * <p>Passes a command to the shell for execution. This method blocks until
     * all of the command's resulting shell processes have completed unless a
     * specified number of seconds has elapsed first. Any output produced by the
     * executed command will not be displayed.
     * <p>
     * Warning, no good way to quote or escape spaces in arguments when shellCommand is a String.
     * Use a String array for best results, especially on Windows.
     *
     * @param  shellCommand The command for the shell to execute, as a String.
     * You can't quote arguments successfully.
     * See {@code Runtime.exec(}String) for more info.
     *
     * @param  seconds      The method will return <code>true</code> if this
     * number of seconds elapses without the process
     * returning an exit status. A value of <code>0</code>
     * here disables waiting.
     *
     * @return              <code>true</code> if the spawned shell process
     * returns an exit status of 0 (indicating success),
     * OR if the time expires,
     * else <code>false</code>.
     */
    public boolean executeSilentAndWaitTimed(String shellCommand, int seconds) {
        return executeSAWT(shellCommand, null, seconds);
    }

    /**
     * <p>Passes a command to the shell for execution. This method blocks until
     * all of the command's resulting shell processes have completed unless a
     * specified number of seconds has elapsed first. Any output produced by the
     * executed command will not be displayed.
     *
     * @param  commandArray The command for the shell to execute,
     * as a String[].
     * See {@code Runtime.exec(}String[]) for more info.
     *
     * @param  seconds      The method will return <code>true</code> if this
     * number of seconds elapses without the process
     * returning an exit status. A value of <code>0</code>
     * here disables waiting.
     *
     * @return              <code>true</code> if the spawned shell process
     * returns an exit status of 0 (indicating success),
     * OR if the time expires,
     * else <code>false</code>.
     *
     * @since 0.8.3
     */
    public boolean executeSilentAndWaitTimed(String[] commandArray, int seconds) {
        return executeSAWT(commandArray, null, seconds);
    }

    /**
     * <p>Execute the command array with an explicit environment, waiting for
     * completion with a timeout, e.g. to hand a password to keytool via
     * {@code -storepass:env} instead of the visible command line.
     *
     * @param commandArray the command and its arguments
     * @param envp environment entries as NAME=value strings, replacing the
     * inherited environment (include those entries you want to keep), or null to inherit it
     * @param seconds the maximum time to wait, in seconds
     * @return true if the spawned process returns an exit status of 0 (indicating success),
     * OR if the time expires, else false
     *
     * @since 0.9.71+
     */
    public boolean executeSilentAndWaitTimed(String[] commandArray, String[] envp, int seconds) {
        return executeSAWT(commandArray, envp, seconds);
    }

    /**
     * <p>Execute the command, timing it for the debug log.
     *
     * @param shellCommand a command string or a String[] command array
     * @param envp the environment for the command, or null to inherit the current one
     * @param seconds how long to wait for the command to finish, 0 or less to wait forever
     * @return true if the command succeeded or the wait timed out, false if it failed
     * @since 0.8.3
     */
    private boolean executeSAWT(Object shellCommand, String[] envp, int seconds) {
        String name = null;
        long begin = 0;
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(ShellCommand.class);
        if (log.shouldDebug()) {
            if (shellCommand instanceof String) {
                name = (String) shellCommand;
            } else if (shellCommand instanceof String[]) {
                String[] arr = (String[]) shellCommand;
                name = Arrays.toString(arr);
            }
            begin = System.currentTimeMillis();
        }
        Result result = new Result();
        Thread commandThread = new CommandThread(shellCommand, envp, result);
        commandThread.start();
        try {
            if (seconds > 0) {
                commandThread.join((long) seconds * 1000);
                if (commandThread.isAlive()) {
                    if (log.shouldDebug()) log.debug("ShellCommand gave up waiting for \"" + name + "\" after " + seconds + " seconds");
                    return true;
                }
            }
        } catch (InterruptedException e) {
            // Wake up, time to die.
        }
        if (log.shouldDebug()) log.debug("ShellCommand returning " + result.commandSuccessful + " for \"" + name + "\" after " + (System.currentTimeMillis() - begin) + " ms");
        return result.commandSuccessful;
    }

    /**
     * <p>Just does exec, this is NOT a test of ShellCommand.
     *
     * @param args the command to run as an exec() argument array; ignored when
     *             empty, which prints the usage line instead
     */
    public static void main(String[] args) {
        if (args.length <= 0) {
            System.err.println("Usage: ShellCommand commandline");
            return;
        }
        try {
            Runtime.getRuntime().exec(args);
        } catch (IOException ioe) {
            ioe.printStackTrace();
        }
        return;
    }

    /**
     * <p>Executes the command with an explicit environment and waits for it to
     * complete. The process is destroyed if the wait is interrupted.
     *
     * @param shellCommand either a String or a String[] (since 0.8.3) - quick hack
     * @param envp environment entries as NAME=value strings, or null to inherit
     * @return true if the process exited with status 0, else false
     */
    private boolean execute(Object shellCommand, String[] envp) {
        Process process;
        String name = null; // for debugging only
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(ShellCommand.class);
        try {
            // easy way so we don't have to copy this whole method
            if (shellCommand instanceof String) {
                name = (String) shellCommand;
                if (log.shouldDebug()) log.debug("ShellCommand exec \"" + name + "\"");
                process = Runtime.getRuntime().exec(name, envp);
            } else if (shellCommand instanceof String[]) {
                String[] arr = (String[]) shellCommand;
                if (log.shouldDebug()) {
                    name = Arrays.toString(arr);
                    log.debug("ShellCommand exec \"" + name + "\"");
                }
                process = Runtime.getRuntime().exec(arr, envp);
            } else {
                throw new ClassCastException("shell command must be a String or a String[]");
            }
            Thread processStderrConsumer = new StreamConsumer(process.getErrorStream());
            processStderrConsumer.start();
            Thread processStdoutConsumer = new StreamConsumer(process.getInputStream());
            processStdoutConsumer.start();
            if (log.shouldDebug()) log.debug("ShellCommand waiting for \"" + name + '\"');
            try {
                process.waitFor();
            } catch (InterruptedException e) {
                if (log.shouldWarn()) {
                    log.warn("Waiting for the command to exit was interrupted -> Destroying the process" +
                             "\n* Command: " + name + Log.errorWords(e));
                }
                process.destroy();
                return false;
            }
            if (log.shouldDebug()) log.debug("ShellCommand exit value is " + process.exitValue() + " for \"" + name + '\"');
            if (process.exitValue() > 0) return false;
        } catch (IOException e) {
            // probably IOException, file not found from exec()
            if (log.shouldWarn()) {
                log.warn("Executing the command failed -> The command never started" +
                         "\n* Command: " + name + Log.errorWords(e));
            }
            return false;
        }
        return true;
    }
}
