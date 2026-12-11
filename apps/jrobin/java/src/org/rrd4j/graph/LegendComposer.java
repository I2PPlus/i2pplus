package org.rrd4j.graph;

import java.util.ArrayList;
import java.util.List;

/**
 * <p>Handles legend composition and layout for RRD graphs. Manages text positioning, alignment, and
 * spacing within the legend area.
 */
class LegendComposer implements RrdGraphConstants {
    /** <p>The graph definition being composed. */
    private final RrdGraphDef gdef;
    /** <p>Where the legend is drawn. */
    private final ImageWorker worker;

    /** <p>X-coordinate for legend placement */
    private final int legX;

    /** <p>Y-coordinate for legend placement */
    private int legY;

    /** <p>Available width for legend content */
    private final int legWidth;

    /** <p>Spacing between legend elements */
    private final double interLegendSpace;

    /** <p>Line height for legend text */
    private final double leading;

    /** <p>Line height for small legend text */
    private final double smallLeading;

    /** <p>Space around legend boxes */
    private final double boxSpace;

    /**
     * <p>Creates a legend composer with specified positioning and dimensions.
     *
     * @param generator graph generator for font and spacing calculations
     * @param legX x-coordinate for legend placement
     * @param legY y-coordinate for legend placement
     * @param legWidth available width for legend content
     */
    LegendComposer(RrdGraphGenerator generator, int legX, int legY, int legWidth) {
        this.gdef = generator.gdef;
        this.worker = generator.worker;
        this.legX = legX;
        this.legY = legY;
        this.legWidth = legWidth;
        interLegendSpace = generator.getInterlegendSpace();
        leading = generator.getLeading();
        smallLeading = generator.getSmallLeading();
        boxSpace = generator.getBoxSpace();
    }
    /**
     * <p>Lays out every valid graph comment as one or more legend lines
     * @return the legend y offset, left just below the block that was placed
     */

    int placeComments() {
        Line line = new Line();
        for (CommentText comment : gdef.comments) {
            if (comment.isValidGraphElement()) {
                if (!line.canAccommodate(comment)) {
                    line.layoutAndAdvance(false);
                    line.clear();
                }
                line.add(comment);
            }
        }
        line.layoutAndAdvance(true);
        return legY;
    }
    /**
     * <p>Line-style graph element with configurable width and color.
     */

    class Line {
        /** <p>The marker last processed. */
        private Markers lastMarker;
        /** <p>Width of the widest legend line so far. */
        private double width;
        /** <p>Leading spaces used to align the current line. */
        private int spaceCount;
        /** <p>True to skip right-justifying the values. */
        private boolean noJustification;
        /** <p>Comment lines waiting to be drawn. */
        private final List<CommentText> comments = new ArrayList<>();

        /**
         * <p>Creates an empty line, holding no comments and no measured width yet.
         */
        Line() {
            clear();
        }
        /**
         * <p>Discards the line's comments and resets its width and marker state
         */

        void clear() {
            lastMarker = null;
            width = 0;
            spaceCount = 0;
            noJustification = false;
            comments.clear();
        }
        /**
         * <p>Reports whether the line has room for the comment and may honour its alignment
         * @param comment the candidate comment, measured against the unused legend width
         * @return true if the line can still hold the comment and honour the current alignment
         */

        boolean canAccommodate(CommentText comment) {
            // always accommodate if empty
            if (comments.size() == 0) {
                return true;
            }
            // cannot accommodate if the last marker was \j, \l, \r, \c, \s
            if (lastMarker == Markers.ALIGN_LEFT_MARKER
                    || lastMarker == Markers.ALIGN_LEFTNONL_MARKER
                    || lastMarker == Markers.ALIGN_CENTER_MARKER
                    || lastMarker == Markers.ALIGN_RIGHT_MARKER
                    || lastMarker == Markers.ALIGN_JUSTIFIED_MARKER
                    || lastMarker == Markers.VERTICAL_SPACING_MARKER) {
                return false;
            }
            // cannot accommodate if line would be too long
            double commentWidth = getCommentWidth(comment);
            if (lastMarker != Markers.GLUE_MARKER) {
                commentWidth += interLegendSpace;
            }
            return width + commentWidth <= legWidth;
        }
        /**
         * <p>Appends a comment, widening the line and recording its marker as the new last marker
         * @param comment the comment to append, whose marker becomes the line's new last marker
         */

        void add(CommentText comment) {
            double commentWidth = getCommentWidth(comment);
            if (comments.size() > 0 && lastMarker != Markers.GLUE_MARKER) {
                commentWidth += interLegendSpace;
                spaceCount++;
            }
            width += commentWidth;
            lastMarker = comment.marker;
            noJustification |= lastMarker == Markers.NO_JUSTIFICATION_MARKER || lastMarker == null;
            comments.add(comment);
        }
        /**
         * <p>
         * Places the line's comments according to the last marker and advances the legend y offset
         * @param isLastLine true for the legend's closing line, which spreads the comments over the
                  full legend width even when no \J justification marker was given
         */

        void layoutAndAdvance(boolean isLastLine) {
            if (comments.size() > 0) {
                if (lastMarker == Markers.ALIGN_LEFT_MARKER
                        || lastMarker == Markers.ALIGN_LEFTNONL_MARKER) {
                    placeComments(legX, interLegendSpace);
                } else if (lastMarker == Markers.ALIGN_RIGHT_MARKER) {
                    placeComments(legX + legWidth - width, interLegendSpace);
                } else if (lastMarker == Markers.ALIGN_CENTER_MARKER) {
                    placeComments(legX + (legWidth - width) / 2.0, interLegendSpace);
                } else if (lastMarker == Markers.ALIGN_JUSTIFIED_MARKER) {
                    // anything to justify?
                    if (spaceCount > 0) {
                        placeComments(legX, (legWidth - width) / spaceCount + interLegendSpace);
                    } else {
                        placeComments(legX, interLegendSpace);
                    }
                } else if (lastMarker == Markers.VERTICAL_SPACING_MARKER) {
                    placeComments(legX, interLegendSpace);
                } else {
                    // nothing specified, align with respect to '\J'
                    if (noJustification || isLastLine) {
                        if (spaceCount > 0) {
                            placeComments(legX, (legWidth - width) / spaceCount + interLegendSpace);
                        } else {
                            placeComments(legX, interLegendSpace);
                        }
                    } else {
                        placeComments(legX, interLegendSpace);
                    }
                }
                if (!(lastMarker == Markers.ALIGN_LEFTNONL_MARKER)) {
                    if (lastMarker == Markers.VERTICAL_SPACING_MARKER) {
                        legY += smallLeading;
                    } else {
                        legY += leading;
                    }
                }
            }
        }

        /**
         * <p>Measures a comment line.
         *
         * @param comment the line to measure
         * @return its width, in pixels
         */
        private double getCommentWidth(CommentText comment) {
            double commentWidth =
                    worker.getStringWidth(comment.resolvedText, gdef.getFont(FONTTAG_LEGEND));
            if (comment instanceof LegendText) {
                commentWidth += boxSpace;
            }
            return commentWidth;
        }
        /**
         * <p>Assigns an x and y coordinate to each of the line's comments
         *
         * @param xStart the x coordinate of the first comment
         * @param space the gap to leave between consecutive comments
         */

        private void placeComments(double xStart, double space) {
            double x = xStart;
            for (CommentText comment : comments) {
                comment.x = (int) x;
                comment.y = legY;
                x += getCommentWidth(comment);
                if (comment.marker != Markers.GLUE_MARKER) {
                    x += space;
                }
            }
        }
    }
}
