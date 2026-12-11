package net.i2p.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

/**
 * <p>One-time notices produced during startup for the console to show.
 *
 * <p>The startup passes that reorganize the data directory run in the router,
 * before the client applications are loaded, and an application cannot see a
 * router class - i2ptunnel is built against the core jar alone. A notice handed
 * to the core is therefore the one way a router-side pass can put a line in an
 * application's own status display, and the application drains it when it
 * renders that display.
 *
 * <p>Notices are held in memory only, for the life of the JVM, and drained once:
 * the passes that produce them run once per installation, so a notice is shown
 * on the first page view after the startup that did the work, and never again.
 *
 * @since 0.9.72+
 */
public class MigrationNotices {

    /**
     * <p>Cap on what one startup may queue. A data directory with far more files
     * than this gets a summary line instead of the rest.
     */
    public static final int MAX_NOTICES = 40;

    /** <p>Queued notices, oldest first. */
    private static final LinkedList<String> _notices = new LinkedList<>();

    /**
     * <p>Not a service - all state is static.
     */
    private MigrationNotices() {}

    /**
     * <p>Queue one notice, unless the queue is already full.
     *
     * @param msg the line to show, a non-empty string
     */
    public static void add(String msg) {
        if (msg == null || msg.isEmpty()) {return;}
        synchronized (_notices) {
            if (_notices.size() < MAX_NOTICES) {_notices.add(msg);}
        }
    }

    /**
     * <p>Take every queued notice, emptying the queue so the same line is not shown
     * twice.
     *
     * @return the notices, oldest first, empty if none; never null
     */
    public static List<String> drain() {
        synchronized (_notices) {
            if (_notices.isEmpty()) {return Collections.emptyList();}
            List<String> rv = new ArrayList<>(_notices);
            _notices.clear();
            return rv;
        }
    }
}
