/*
 * Copyright (c) 2022, 2026, Oracle and/or its affiliates. All rights reserved.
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

import jdk.javadoc.internal.doclets.formats.html.Navigation.PageMode;
import jdk.javadoc.internal.doclets.formats.html.markup.BodyContents;
import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.doclets.toolkit.util.DocFileIOException;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.ContentBuilder;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlId;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Text;


/**
 * <p>Generates the search landing page for the generated API documentation.
 */
public class SearchWriter extends HtmlDocletWriter {

    /**
     * <p>Constructor to construct SearchWriter object.
     * @param configuration the configuration
     */
    public SearchWriter(HtmlConfiguration configuration) {
        super(configuration, DocPaths.SEARCH_PAGE);
    }

    @Override
    public void buildPage() throws DocFileIOException {
        String title = resources.getText("doclet.Window_Search_title");
        HtmlTree body = getBody(getWindowTitle(title));
        ContentBuilder searchFileContent = new ContentBuilder();
        addSearchFileContents(searchFileContent);
        body.add(new BodyContents()
                .setHeader(getHeader(PageMode.SEARCH, null, getNavBarTitle()))
                .addMainContent(searchFileContent)
                .setSideContent(tableOfContents.toContent())
                .setFooter(getFooter()));
        printHtmlDocument(null, "search", body);
    }

    /**
     * <p>Adds the search file contents to the content tree.
     */
    protected void addSearchFileContents(Content contentTree) {

        contentTree
                // The whole search widget below runs on script. With script off
                // it is hidden (the "script" class), and this says why the box is
                // not there instead of leaving an empty page.
                .add(HtmlTree.NOSCRIPT(HtmlTree.P(Text.of(
                        "Search needs JavaScript, which is turned off in this browser."))))
                .add(HtmlTree.DIV(HtmlTree.INPUT(HtmlAttr.InputType.TEXT, HtmlId.of("searchPageInput"))
                                .put(HtmlAttr.PLACEHOLDER, resources.getText("doclet.search_placeholder"))
                                .put(HtmlAttr.ARIA_LABEL, resources.getText("doclet.search_in_documentation"))
                                .put(HtmlAttr.AUTOCOMPLETE, "off")
                                .put(HtmlAttr.SPELLCHECK, "false"))
                        .add(HtmlTree.INPUT(HtmlAttr.InputType.RESET, HtmlId.of("searchPageReset"))
                                .put(HtmlAttr.TABINDEX, "-1")
                                .put(HtmlAttr.VALUE, resources.getText("doclet.search_reset")))
                        .setId(HtmlId.of("searchBox"))
                        .addStyle(HtmlStyles.script))
                .add(HtmlTree.DIV(HtmlTree.DIV(HtmlIds.SEARCH_RESULT_CONTAINER)
                                .addUnchecked(Text.EMPTY))
                        .setId(HtmlIds.SEARCH_RESULT_SECTION)
                        .put(HtmlAttr.STYLE, "display: none;"));
    }

}
