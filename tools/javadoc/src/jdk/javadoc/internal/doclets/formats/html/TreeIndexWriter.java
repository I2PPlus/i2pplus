/*
 * Copyright (c) 2026, I2P+ developers. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details.
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

package jdk.javadoc.internal.doclets.formats.html;

import jdk.javadoc.internal.doclets.toolkit.util.DocFile;
import jdk.javadoc.internal.doclets.toolkit.util.DocFileIOException;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.List;
import java.util.Map;

import jdk.javadoc.internal.html.Content;

/**
 * <p>Writes the type tree that the sidebar browser loads.
 *
 * <p>The whole tree is emitted as a single {@code assets/js/tree.js}: every
 * documented package, and under each package its types and their nested types.
 * The structure itself lives in {@link TypeTreeModel}, which also renders the
 * same tree as the {@code <noscript>} fallback in the sidebar; this class only
 * turns that model into the script form the interactive tree consumes.
 *
 * <p>It is a script rather than JSON fetched at run time because a browser
 * refuses to {@code fetch} across origins and the {@code file:} scheme counts as
 * one. Opening the generated documentation straight off disk is how most readers
 * meet it, and a tree that silently stays empty there is worse than no tree at
 * all. A classic {@code <script src>} loads from a sibling directory without
 * that restriction, so the data is wrapped in an assignment and read from a
 * global.
 *
 * <p>One file is deliberate. The earlier form wrote one file per package, on the
 * reasoning that a reader expanding {@code net.i2p.data} should not pull the
 * whole catalogue. That saved bytes per expansion but cost a round trip per
 * branch, and left the sidebar filter able to see only the packages that had
 * already been opened - a search for a type in a package nobody had visited
 * found nothing. Grouping by package keeps the entire index near eighty
 * kilobytes, smaller than the type index the doclet already ships for the search
 * page, so the browser can hold the whole tree and search all of it in one go.
 */
public class TreeIndexWriter {

    /** <p>The global the emitted script assigns the index to. */
    private static final String GLOBAL = "window.javadocTypeTree";

    private final HtmlConfiguration configuration;

    /**
     * <p>Creates a tree index writer.
     *
     * @param configuration the configuration
     */
    public TreeIndexWriter(HtmlConfiguration configuration) {
        this.configuration = configuration;
    }

    /**
     * <p>Writes the tree index.
     *
     * @throws DocFileIOException if the file cannot be created or written
     */
    public void buildPage() throws DocFileIOException {
        TypeTreeModel model = TypeTreeModel.build(configuration);
        if (model.groups().isEmpty()) {
            // Nothing was documented; do not leave an empty index behind.
            return;
        }
        write(DocPaths.TREE_INDEX, renderScript(render(model)));
        writeNoScript(model);
    }

    /**
     * <p>Writes the shared script-off tree page. The sidebar's {@code <noscript>}
     * holds only an {@code <iframe>} pointing here, so the tree markup lives in
     * one file instead of being repeated on every page. The page is written at
     * the documentation root, so its links and stylesheet are relative to the
     * root; the links open in the top window so a click leaves the iframe.
     *
     * @param model the tree model
     * @throws DocFileIOException if the file cannot be created or written
     */
    private void writeNoScript(TypeTreeModel model) throws DocFileIOException {
        Content tree = model.toHtmlContent(DocPath.empty);
        if (tree == null) {
            return;
        }
        StringWriter body = new StringWriter();
        try {
            tree.write(body, "\n", false);
        } catch (IOException e) {
            throw new DocFileIOException(
                    DocFile.createFileForOutput(configuration, DocPaths.TREE_NOSCRIPT),
                    DocFileIOException.Mode.WRITE, e);
        }
        String page = """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Type tree</title>
                <link rel="stylesheet" type="text/css" href="assets/css/javadoc.css">
                </head>
                <body class="typeTree typeTreeNoScript">
                %s
                </body>
                </html>
                """.formatted(body);
        write(DocPaths.TREE_NOSCRIPT, page);
    }

    /**
     * <p>Renders the model as the JSON the interactive tree reads: the groups with
     * their package names, the labels of the packages that cannot be shown by
     * simple name alone, and a map from package to that package's types.
     *
     * @param model the tree model
     * @return the JSON text
     */
    private String render(TypeTreeModel model) {
        StringBuilder sb = new StringBuilder(128 * 1024);
        sb.append("{\"groups\":[");
        boolean first = true;
        for (TypeTreeModel.Group group : model.groups()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"k\":").append(quote(group.key()))
                    .append(",\"l\":").append(quote(group.label()))
                    .append(",\"p\":[");
            boolean inner = true;
            for (String name : group.packages()) {
                if (!inner) {
                    sb.append(',');
                }
                inner = false;
                sb.append(quote(name));
            }
            sb.append("]}");
        }
        sb.append("],\"labels\":{");
        first = true;
        for (Map.Entry<String, String> entry : model.labels().entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(quote(entry.getKey())).append(':').append(quote(entry.getValue()));
        }
        sb.append("},\"types\":{");
        first = true;
        for (Map.Entry<String, List<TypeTreeModel.TypeNode>> entry : model.types().entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(quote(entry.getKey())).append(":[")
                    .append(joinTypes(entry.getValue())).append(']');
        }
        return sb.append("}}").toString();
    }

    /**
     * <p>Renders a package's types as JSON objects, recursing into nested types.
     *
     * @param types the types
     * @return the comma-separated JSON
     */
    private String joinTypes(List<TypeTreeModel.TypeNode> types) {
        StringBuilder sb = new StringBuilder();
        for (TypeTreeModel.TypeNode type : types) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append("{\"l\":").append(quote(type.label()))
                    .append(",\"t\":").append(quote(type.kind()));
            if (!type.nested().isEmpty()) {
                sb.append(",\"n\":[").append(joinTypes(type.nested())).append(']');
            }
            sb.append('}');
        }
        return sb.toString();
    }

    /**
     * <p>Wraps the rendered index as a script that assigns it to a global.
     *
     * <p>Assigning is what lets the browser read the data without fetching it;
     * see the class documentation for why that matters under {@code file:}.
     *
     * @param json the rendered index
     * @return the script text
     */
    private static String renderScript(String json) {
        return GLOBAL + "=" + json + ";";
    }

    /**
     * <p>Quotes a string as a JSON string literal.
     *
     * <p>Package and type names cannot contain a quote or a control character,
     * but this output is hand-built rather than handed to a library, so the
     * escaping is spelled out rather than assumed.
     *
     * @param value the value to quote
     * @return the quoted value
     */
    static String quote(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private void write(DocPath name, String content) throws DocFileIOException {
        DocFile file = DocFile.createFileForOutput(configuration, name);
        try (Writer out = file.openWriter()) {
            out.write(content);
        } catch (IOException e) {
            throw new DocFileIOException(file, DocFileIOException.Mode.WRITE, e);
        }
    }
}
