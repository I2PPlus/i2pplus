/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlTree;

import java.util.Locale;

/**
 * <p>A class used by various {@link HtmlDocletWriter} subclasses to build tables of contents.
 */
public class TableOfContents {
    private final HtmlDocletWriter writer;

    /**
     * <p>The qualified name of the type or package the page documents, which the
     * sidebar uses to open and highlight the right part of the type tree.
     * Null for pages that document no single element.
     */
    private String currentNode;

    /**
     * <p>Sets the type tree node for the page being documented.
     *
     * @param id the qualified name of the type or package, or {@code null}
     */
    public void setCurrentNode(String id) {
        this.currentNode = id;
    }

    /**
     * <p>Supported hierarchy levels for entries in the table of contents.
     */
    public enum Level {
        FIRST,
        SECOND,
        THIRD;

        /**
         * <p>{@return the appropriate level to represent the given HTML heading}
         */
        public static Level forHeading(String tag) {
            return switch (tag.toLowerCase(Locale.ROOT)) {
                case "h1" -> FIRST;
                case "h2" -> SECOND;
                case "h3" -> THIRD;
                default -> throw new IllegalArgumentException(tag);
            };
        }
    }

    /**
     * <p>Creates the sidebar for one page.
     *
     * @param writer the writer whose configuration, resources and current page
     *               the sidebar is built for
     */
    public TableOfContents(HtmlDocletWriter writer) {
        this.writer = writer;
    }

    /**
     * <p>Returns the sidebar: the type tree, plus whichever other panels this page
     * actually has something to put in.
     *
     * <p>The type tree is on every page, because it is the one part of the
     * sidebar that means the same thing everywhere; it is the site navigation,
     * not a reflection of whatever page you happen to be on. The other panel is
     * per page, and offered only where it has content: a writer may supply an
     * index of its own. A control is never rendered for a list that is absent,
     * so no page shows a button that does nothing.
     *
     * @return a content object
     */
    protected Content toContent() {
        var content = HtmlTree.NAV()
                .setStyle(HtmlStyles.toc)
                .put(HtmlAttr.ARIA_LABEL, writer.resources.getText("doclet.table_of_contents"));
        // The type tree leads: it is the global navigation, and the rest of the
        // sidebar is detail within the page. Only the script can populate it, so
        // the container starts empty.
        //
        // addUnchecked, not add: an element with no children is discardable and
        // would quietly drop out of the page, taking the list with it. The tree
        // container and its list are empty until the script fills them in, and
        // this is where they are given a place to land.
        content.addUnchecked(HtmlTree.DIV(HtmlStyles.typeTree)
                .put(HtmlAttr.DATA_CURRENT, currentNode == null ? "" : currentNode)
                .put(HtmlAttr.DATA_TREE, writer.pathToRoot.resolve(DocPaths.TREE_INDEX).getPath())
                .put(HtmlAttr.DATA_ROOT, writer.pathToRoot.getPath())
                .addUnchecked(HtmlTree.OL(HtmlStyles.treeList))
                // The interactive tree above is built by script. With script off
                // it never appears, so a noscript iframe loads the one shared
                // tree-noscript.html page, which holds the same tree as native
                // <details>. Only the iframe tag is written per page, so the tree
                // markup is not repeated across the whole documentation set.
                .addUnchecked(noscriptTree()));

        // No hide/show sidebar buttons. The draggable divider between the sidebar
        // and the text is the control for its width - it can be dragged to nothing,
        // which is what collapsing it means, and dragged back. Two extra buttons
        // gave a second way to do the same thing; the one in the sidebar sat at the
        // bottom of several thousand pixels of navigation, and the pair spent CSS
        // and markup on a state the divider already reaches.
        return content;
    }

    /**
     * <p>The script-off sidebar. The interactive tree is built by script, so with
     * script disabled it never appears; this points an {@code <iframe>} at the
     * one shared {@code tree-noscript.html} page that holds the same tree as
     * native {@code <details>}. Only the iframe tag is written into each page, so
     * the tree markup is not repeated across the whole documentation set.
     *
     * @return the noscript content
     */
    private Content noscriptTree() {
        var iframe = HtmlTree.IFRAME()
                .setId(HtmlIds.NOSCRIPT_TREE)
                .put(HtmlAttr.SRC, writer.pathToRoot.resolve(DocPaths.TREE_NOSCRIPT).getPath())
                .put(HtmlAttr.TITLE, "Type tree");
        // addUnchecked: the iframe carries only attributes, and add() would
        // treat an attribute-only element as discardable and drop it.
        return HtmlTree.NOSCRIPT().addUnchecked(iframe);
    }
}
