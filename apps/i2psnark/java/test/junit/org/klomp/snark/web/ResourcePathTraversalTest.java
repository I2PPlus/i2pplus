package org.klomp.snark.web;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Contract tests for {@link BasicServlet#hasTraversalElement(String)}, the
 * guard in front of the snark console's path-to-file resolution.
 *
 * <p>A torrent's name is chosen by whoever made the torrent, and runs of dots
 * are ordinary in real names — "Examples...2025", "Movie..1080p.mkv". The
 * substring test this replaces rejected any path holding two dots in a row, so
 * every page and every file of those torrents 404ed: the request never reached
 * the torrent lookup at all. Only a path element that is exactly "." or ".."
 * can walk out of the directory a torrent is served from, and that is what is
 * rejected here.
 *
 * @since 0.9.72+
 */
public class ResourcePathTraversalTest {

    /**
     * <p>JUnit creates one instance per test method; the predicate under test is
     * static, so the instance carries no state.
     */
    public ResourcePathTraversalTest() {
    }

    /**
     * <p>The regression: a torrent name whose dots run together is a name, not a
     * traversal, and its detail page must resolve.
     */
    @Test
    public void allowsDotsInsideAName() {
        assertFalse(BasicServlet.hasTraversalElement(
                "/Kofler M. Linux Guide. Essential Commands and Examples...2025/"));
        assertFalse(BasicServlet.hasTraversalElement("/Movie..1080p.mkv"));
        assertFalse(BasicServlet.hasTraversalElement("/a...b/c..d/e.f"));
        assertFalse(BasicServlet.hasTraversalElement("/..."));
    }

    /**
     * <p>An element that is exactly ".." is the traversal the guard exists for —
     * what an encoded separator such as {@code /name/..%2f} decodes to.
     */
    @Test
    public void rejectsParentDirectoryElement() {
        assertTrue(BasicServlet.hasTraversalElement("/Banksy/.."));
        assertTrue(BasicServlet.hasTraversalElement("/Banksy/../other"));
        assertTrue(BasicServlet.hasTraversalElement("/.."));
        assertTrue(BasicServlet.hasTraversalElement(".."));
    }

    /**
     * <p>A lone "." element is a direction as well, and rejecting it costs
     * nothing: a torrent's own name is never "." after filtering.
     */
    @Test
    public void rejectsCurrentDirectoryElement() {
        assertTrue(BasicServlet.hasTraversalElement("/Banksy/./file"));
        assertTrue(BasicServlet.hasTraversalElement("/Banksy/."));
        assertTrue(BasicServlet.hasTraversalElement("/."));
        assertTrue(BasicServlet.hasTraversalElement("."));
    }

    /**
     * <p>Ordinary paths, including the empty path, a bare root and a trailing
     * slash, carry no direction element.
     */
    @Test
    public void allowsOrdinaryPaths() {
        assertFalse(BasicServlet.hasTraversalElement("/"));
        assertFalse(BasicServlet.hasTraversalElement(""));
        assertFalse(BasicServlet.hasTraversalElement("/i2psnark/"));
        assertFalse(BasicServlet.hasTraversalElement("/torrent/dir/file.mp4"));
    }

    /**
     * <p>No path is not a traversal — the callers test for null separately and
     * the guard must not turn a missing path into a rejection.
     */
    @Test
    public void allowsNullPath() {
        assertFalse(BasicServlet.hasTraversalElement(null));
    }
}
