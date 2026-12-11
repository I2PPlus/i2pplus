/*
 * Copyright (c) 2001, 2024, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package jdk.javadoc.internal.doclets.formats.html;

import java.io.IOException;
import java.io.LineNumberReader;
import java.io.Reader;

import javax.lang.model.element.TypeElement;
import javax.tools.FileObject;

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.doclets.toolkit.Resources;
import jdk.javadoc.internal.doclets.toolkit.util.SimpleDocletException;
import jdk.javadoc.internal.doclets.toolkit.util.Utils;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Text;

/**
 * <p>Renders a documented type's own source file as one pane of numbered lines, to be
 * embedded at the foot of that type's page.
 *
 * <p>This is the only copy of the source in the documentation: there is no
 * {@code src-html/} tree of standalone pages. The per-member snippets are ranges
 * the script cuts out of this one block, and the block and the controls that ask
 * for it are hidden together when no script runs - reading source is a script's
 * job, and a browser that runs none gets the prose without paying for the code.</p>
 */
public class SourceToHTMLConverter {

    /**
     * <p>The line break written between two lines of source, so the pane's own text
     * holds real newlines and a copied snippet pastes as code.
     */
    private static final String NEW_LINE = Text.NL;

    /**
     * <p>Utility class: no instance.
     */
    private SourceToHTMLConverter() {
    }

    /**
     * <p>A type's source, rendered as one pane of numbered lines.
     *
     * @param block the pane, a {@code div.sourceContainer} with one span per line
     * @param lines the number of lines it holds
     */
    public record RenderedSource(HtmlTree block, int lines) {
    }

    /**
     * <p>Reads the type's file and renders it as one pane.
     *
     * <p>Each line is its own span, numbered in the gutter and given an id of its
     * line number: that is how a member's snippet finds the lines it is made of,
     * and the generator does the splitting rather than the script, so the pane is
     * correct before a byte of script has arrived.</p>
     *
     * @param configuration the doclet configuration
     * @param te the type whose file is read
     * @return the pane and its line count, or null if the type has no readable source
     * @throws SimpleDocletException if there is a problem reading the source file
     */
    public static RenderedSource sourceBlock(HtmlConfiguration configuration, TypeElement te)
            throws SimpleDocletException {
        if (te == null) {
            return null;
        }
        Utils utils = configuration.utils;
        FileObject fo = utils.getFileObject(te);
        if (fo == null) {
            return null;
        }
        Resources resources = configuration.docResources;
        try (Reader r = fo.openReader(true)) {
            int lineno = 1;
            String line;
            var pre = HtmlTree.PRE();
            try (var reader = new LineNumberReader(r)) {
                while ((line = reader.readLine()) != null) {
                    addLineNo(pre, lineno);
                    addLine(pre, utils, line, lineno);
                    lineno++;
                }
            }
            var div = HtmlTree.DIV(HtmlStyles.sourceContainer, pre);
            // The gutter is as wide as the largest line number in the block, counted
            // in characters, and the stylesheet sizes itself from that. A fixed three
            // digit rule would push the code out of alignment on the several classes
            // here run past 999 lines - the largest runs past 16000.
            div.put(HtmlAttr.STYLE, "--line-digits:" + digitCount(lineno - 1));
            return new RenderedSource(div, lineno - 1);
        } catch (IOException e) {
            String message = resources.getText("doclet.exception.read.file", fo.getName());
            throw new SimpleDocletException(message, e);
        }
    }

    /**
     * <p>Adds one line number to the gutter of the pane.
     *
     * @param pre the content to which the line number will be added
     * @param lineno the number of the line this gutter entry stands for
     */
    private static void addLineNo(HtmlTree pre, int lineno) {
        // No leading zeros: the stylesheet right-aligns a gutter as wide as the
        // largest number on the page, so the numbers line up without any padding in
        // the markup, and every line of a 16000-line class costs fewer bytes.
        var span = HtmlTree.SPAN(HtmlStyles.sourceLineNo);
        span.add(Integer.toString(lineno));
        pre.add(span);
    }

    /**
     * <p>{@return the number of digits in a value, which is the width in characters of
     * the widest line number a page can show}
     *
     * @param value the largest line number on the page
     */
    private static int digitCount(int value) {
        return Integer.toString(Math.max(value, 1)).length();
    }

    /**
     * <p>Adds one line of source to the pane, as a span a snippet can be cut from.
     *
     * @param pre the content to which the line will be added
     * @param utils used to expand tabs the same way every other page does
     * @param line the line of source to add
     * @param currentLineNo the number of that line, for its id
     */
    private static void addLine(HtmlTree pre, Utils utils, String line, int currentLineNo) {
        if (line != null) {
            var anchor = HtmlTree.SPAN_ID(
                    HtmlIds.forLine(currentLineNo),
                    Text.of(utils.replaceTabs(line)));
            pre.addUnchecked(anchor);
            pre.add(NEW_LINE);
        }
    }
}
