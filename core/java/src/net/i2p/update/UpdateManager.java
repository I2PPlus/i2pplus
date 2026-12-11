package net.i2p.update;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * <p>The central resource coordinating updates.
 * This must be registered with the context.
 * <p>
 * The UpdateManager starts and stops all updates,
 * and controls notification to the user.
 *
 * @since 0.9.4
 */
public interface UpdateManager {

    /**
     * <p>The name we register with the ClientAppManager.
     *
     * @since 0.9.12
     */
    public static final String APP_NAME = "update";

    /**
     * <p>Call once for each type/method pair.
     *
     * @param updater the Updater to be told when a newer version appears
     * @param type the update type
     * @param method the update method
     * @param priority higher values are notified first
     */
    public void register(Updater updater, UpdateType type, UpdateMethod method, int priority);

    /**
     * <p>Register a checker for updates.
     *
     * @param checker the Checker to poll for a newer version
     * @param type the update type
     * @param method the update method
     * @param priority higher values are polled first
     */
    public void register(Checker checker, UpdateType type, UpdateMethod method, int priority);

    /**
     * <p>Unregister an updater.
     *
     * @param updater the Updater to stop notifying
     * @param type the update type
     * @param method the update method
     */
    public void unregister(Updater updater, UpdateType type, UpdateMethod method);

    /**
     * <p>Unregister a checker.
     *
     * @param checker the Checker to stop polling
     * @param type the update type
     * @param method the update method
     */
    public void unregister(Checker checker, UpdateType type, UpdateMethod method);

    /**
     * <p>Register a post-processor for this UpdateType and SU3File file type.
     *
     * @param upp update post processor
     * @param type only ROUTER_SIGNED_SU3 and ROUTER_DEV_SU3 are currently supported
     * @param fileType a SU3File TYPE_xxx constant, 1-255, TYPE_ZIP not supported.
     * @since 0.9.51
     */
    public void register(UpdatePostProcessor upp, UpdateType type, int fileType);

    /**
     * <p>Start the update manager.
     */
    public void start();

    /**
     * <p>Shutdown the update manager.
     */
    public void shutdown();

    /**
     * <p>Called by the Checker, either after check() was called, or it found out on its own.
     * Use this if there is only one UpdateMethod; otherwise use the Map method below.
     *
     * @param task the running check or download this report concerns
     * @param newsSource who told us
     * @param type the UpdateType selecting which update is being reported on
     * @param id plugin name for plugins, ignored otherwise
     * @param method How to get the new version
     * @param updateSources Where to get the new version
     * @param newVersion The new version available
     * @param minVersion The minimum installed version to be able to update to newVersion
     * @return true if we didn't know already
     */
    public boolean notifyVersionAvailable(UpdateTask task, URI newsSource, UpdateType type, String id, UpdateMethod method, List<URI> updateSources, String newVersion, String minVersion);

    /**
     * <p>Called by the Checker, either after check() was called, or it found out on its own.
     * Checkers must use this method if there are multiple UpdateMethods discoverd simultaneously.
     *
     * @param task the running check or download this report concerns
     * @param newsSource who told us
     * @param type the UpdateType selecting which update is being reported on
     * @param id plugin name for plugins, ignored otherwise
     * @param sourceMap Mapping of methods to sources
     * @param newVersion The new version available
     * @param minVersion The minimum installed version to be able to update to newVersion
     * @return true if we didn't know already
     * @since 0.9.6
     */
    public boolean notifyVersionAvailable(UpdateTask task, URI newsSource, UpdateType type, String id, Map<UpdateMethod, List<URI>> sourceMap, String newVersion, String minVersion);

    /**
     * <p>A new version is available but cannot be downloaded or installed due to some constraint.
     * The manager should notify the user.
     * Called by the Checker, either after check() was called, or it found out on its own.
     *
     * @param task the running check or download this report concerns
     * @param newsSource who told us
     * @param type the UpdateType selecting which update is being reported on
     * @param id plugin name for plugins, ignored otherwise
     * @param newVersion The new version available
     * @param message A translated message to be displayed to the user, non-null
     * @since 0.9.9
     */
    public void notifyVersionConstraint(UpdateTask task, URI newsSource, UpdateType type, String id, String newVersion, String message);

    /**
     * <p>
     * Called by the Checker after check() was called and all {@link #notifyVersionAvailable} callbacks are finished.
     *
     * @param task the running check or download this report concerns
     * @param newer notifyVersionAvailable was called
     * @param success check succeeded (newer or not)
     */
    public void notifyCheckComplete(UpdateTask task, boolean newer, boolean success);

    /**
     * <p>Notify of progress update.
     *
     * @param task the running check or download this report concerns
     * @param status translated message to show to the user, may contain HTML
     */
    public void notifyProgress(UpdateTask task, String status);

    /**
     * <p>Notify of progress update with size information.
     *
     * @param task the running check or download this report concerns
     * @param status translated message to show to the user, may contain HTML
     * @param downloaded bytes received so far, for the progress bar
     * @param totalSize expected total bytes, for the progress bar
     */
    public void notifyProgress(UpdateTask task, String status, long downloaded, long totalSize);

    /**
     * <p>Not necessarily the end if there are more URIs to try.
     *
     * @param task the running check or download this report concerns
     * @param reason a short translated description of what went wrong
     * @param t may be null
     */
    public void notifyAttemptFailed(UpdateTask task, String reason, Throwable t);

    /**
     * <p>The task has finished and failed.
     *
     * @param task the running check or download this report concerns
     * @param reason a short translated description of what went wrong
     * @param t may be null
     */
    public void notifyTaskFailed(UpdateTask task, String reason, Throwable t);

    /**
     * <p>An update has been downloaded but not verified.
     * The manager will verify it.
     * Caller should delete the file upon return, unless it will share it with others,
     * e.g. on a torrent.
     *
     * @param task the running check or download this report concerns
     * @param actualVersion may be higher (or lower?) than the version requested
     * @param file a valid format for the task's UpdateType
     * @return true if valid, false if corrupt
     */
    public boolean notifyComplete(UpdateTask task, String actualVersion, File file);

    /**
     * <p>Is an update available?
     * Blocking.
     * An available update may still have a constraint or lack sources.
     *
     * @param type the UpdateType of this request
     * @return new version or null if nothing newer is available
     * @since 0.9.21
     */
    public String checkAvailable(UpdateType type);

    /**
     * <p>Is an update available?
     * Blocking.
     * An available update may still have a constraint or lack sources.
     *
     * @param type the UpdateType of this request
     * @param maxWait max time to block
     * @return new version or null if nothing newer is available
     * @since 0.9.21
     */
    public String checkAvailable(UpdateType type, long maxWait);

    /**
     * <p>Is an update available?
     * Blocking.
     * An available update may still have a constraint or lack sources.
     *
     * @param type the UpdateType of this request
     * @param id id of this request
     * @param maxWait max time to block
     * @return new version or null if nothing newer is available
     * @since 0.9.21
     */
    public String checkAvailable(UpdateType type, String id, long maxWait);

    /**
     * <p>Is a router update being downloaded?
     *
     * @return true iff router update is being downloaded
     * @since 0.9.21
     */
    public boolean isUpdateInProgress();

    /**
     * <p>Is a router update being downloaded?
     *
     * @param type the UpdateType of this request
     * @return true iff router update is being downloaded
     * @since 0.9.21
     */
    public boolean isUpdateInProgress(UpdateType type);

    /**
     * <p>Is a router update being downloaded?
     *
     * @param type the UpdateType of this request
     * @param id of this request
     * @return true iff router update is being downloaded
     * @since 0.9.21
     */
    public boolean isUpdateInProgress(UpdateType type, String id);

    /**
     * <p>Non-blocking. Does not check.
     * Fails if check or update already in progress.
     * If returns true, then call {@link #isUpdateInProgress()} in a loop.
     *
     * @param type the UpdateType of this request
     * @return true if task started
     * @since 0.9.21
     */
    public boolean update(UpdateType type);

    /**
     * <p>Non-blocking. Does not check.
     * Fails if check or update already in progress.
     * If returns true, then call isUpdateInProgress() in a loop.
     *
     * @param type the UpdateType of this request
     * @param id id of this request
     * @return true if task started
     * @since 0.9.21
     */
    public boolean update(UpdateType type, String id);

    /**
     * <p>Non-blocking. Does not check.
     * Fails if check or update already in progress.
     * If returns true, then call isUpdateInProgress() in a loop.
     *
     * @param type the UpdateType of this request
     * @param maxTime not honored by all Updaters
     * @return true if task started
     * @since 0.9.21
     */
    public boolean update(UpdateType type, long maxTime);

    /**
     * <p>Non-blocking. Does not check.
     * Fails if check or update already in progress.
     * If returns true, then call isUpdateInProgress() in a loop.
     *
     * @param type the UpdateType of this request
     * @param id id of this request
     * @param maxTime not honored by all Updaters
     * @return true if task started
     * @since 0.9.21
     */
    public boolean update(UpdateType type, String id, long maxTime);

    /**
     * <p>The status on any update current or last finished.
     *
     * @return status or ""
     * @since 0.9.21
     */
    public String getStatus();

    /**
     * <p>Tell the UpdateManager that a version is already installed.
     *
     * @param type the UpdateType whose installed version is being recorded or cleared
     * @param id subtype for plugins, or ""
     * @param version null to remove from installed
     * @since 0.9.45
     */
    public void notifyInstalled(UpdateType type, String id, String version);

    /**
     * <p>For debugging.
     *
     * @param out writer to output to
     * @throws IOException if writing fails
     */
    public void renderStatusHTML(Writer out) throws IOException;
}
