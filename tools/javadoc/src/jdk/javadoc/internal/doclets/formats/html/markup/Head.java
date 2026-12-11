/*
 * Copyright (c) 2003, 2026, Oracle and/or its affiliates. All rights reserved.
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

package jdk.javadoc.internal.doclets.formats.html.markup;

import java.io.IOException;
import java.io.Writer;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import jdk.javadoc.internal.doclets.formats.html.HtmlConfiguration;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;
import jdk.javadoc.internal.html.Comment;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlTag;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Script;

/**
 * <p>An HTML {@code <head>} element.
 *
 * Many methods return the current object, to facilitate fluent builder-style usage.
 */
public class Head extends Content {
    private final Runtime.Version docletVersion;
    private final ZonedDateTime generatedDate;
    private final DocPath pathToRoot;
    private String title;
    private String charset;
    private final List<String> keywords;
    private String description;
    private boolean showTimestamp;
    private DocPath mainStylesheet;
    private List<DocPath> additionalStylesheets = List.of();
    private List<DocPath> localStylesheets = List.of();
    private boolean index;
    private Script mainBodyScript;
    // Scripts added via --add-script option
    private List<HtmlConfiguration.JavaScriptFile> additionalScripts = List.of();
    /** <p>Classic scripts under assets/js that this page loads deferred. */
    private final List<DocPath> deferredScripts = new ArrayList<>();
    private final List<Content> extraContent;
    private boolean addDefaultScript = true;
    private DocPath canonicalLink;

    /**
     * <p>Creates a {@code Head} object, for a given file and HTML version.
     * The file is used to help determine the relative paths to stylesheet and script files.
     * The HTML version is used to determine the appropriate form of a META element
     * recording the time the file was created.
     * The doclet version should also be provided for recording in the file.
     * @param path the path for the file that will include this HEAD element
     * @param docletVersion the doclet version
     */
    public Head(DocPath path, Runtime.Version docletVersion, ZonedDateTime generatedDate) {
        this.docletVersion = docletVersion;
        this.generatedDate = generatedDate;
        pathToRoot = path.parent().invert();
        keywords = new ArrayList<>();
        extraContent = new ArrayList<>();
    }

    /**
     * <p>Sets the title to appear in the TITLE element.
     *
     * @param title the title
     * @return this object
     */
    public Head setTitle(String title) {
        this.title = title;
        return this;
    }

    /**
     * <p>Sets the charset to be declared in a META {@code Content-TYPE} element.
     *
     * @param charset the charset
     * @return this object
     */
    // For temporary compatibility, this is currently optional.
    // Eventually, this should be a required call.
    public Head setCharset(String charset) {
        this.charset = charset;
        return this;
    }

    /**
     * <p>Sets the content for the description META element.
     */
    public Head setDescription(String description) {
        this.description = description;
        return this;
    }

    /**
     * <p>Adds a list of keywords to appear in META {@code keywords} elements.
     *
     * @param keywords the list of keywords, or null if none need to be added
     * @return this object
     */
    public Head addKeywords(List<String> keywords) {
        if (keywords != null) {
            this.keywords.addAll(keywords);
        }
        return this;
    }

    /**
     * <p>Sets whether or not timestamps should be recorded in the HEAD element.
     * The timestamp will be recorded in a comment, and in an appropriate META
     * element, depending on the HTML version specified when this object was created.
     *
     * @param timestamp true if timestamps should be be added.
     * @return this object
     */
    // For temporary backwards compatibility, if this method is not called,
    // no 'Generated by javadoc' comment will be added.
    public Head setTimestamp(boolean timestamp) {
        showTimestamp = timestamp;
        return this;
    }

    /**
     * <p>Sets the main and any additional stylesheets to be listed in the HEAD element.
     * The paths for the stylesheets must be relative to the root of the generated
     * documentation hierarchy.
     *
     * @param main the main stylesheet, or null to use the default
     * @param additional a list of any additional stylesheets to be included
     * @param local a list of module- or package-local stylesheets to be included
     * @return  this object
     */
    public Head setStylesheets(DocPath main, List<DocPath> additional, List<DocPath> local) {
        this.mainStylesheet = main;
        this.additionalStylesheets = additional;
        this.localStylesheets = local;
        return this;
    }

    /**
     * <p>Sets the list of additional script files to be added to the HEAD element.
     * The path for the script files must be relative to the root of the generated
     * documentation hierarchy.
     *
     * @param scripts the list of additional script files
     * @return this object
     */
    public Head setAdditionalScripts(List<HtmlConfiguration.JavaScriptFile> scripts) {
        this.additionalScripts = scripts;
        return this;
    }

    /**
     * <p>Sets whether or not to include the supporting scripts and stylesheets for the
     * "search" feature.
     * If the feature is enabled, a {@code Script} must be provided into which some
     * JavaScript code will be injected, to be executed during page loading. The value
     * will be ignored if the feature is not enabled.
     *
     * @param index true if the supporting files are to be included
     * @param mainBodyScript the {@code Script} object, or null
     * @return this object
     */
    public Head setIndex(boolean index, Script mainBodyScript) {
        this.index = index;
        this.mainBodyScript = mainBodyScript;
        return this;
    }

    /**
     * <p>Specifies whether or not to add a reference to a default script to be included
     * in the HEAD element.
     * The default script will normally be included; this method may be used to prevent that.
     *
     * @param addDefaultScript whether or not a default script will be included
     * @return this object
     */
    public Head addDefaultScript(boolean addDefaultScript) {
        this.addDefaultScript = addDefaultScript;
        return this;
    }

    /**
     * <p>Adds a classic script from the assets directory to the HEAD element, deferred
     * so it runs after the document is parsed.
     *
     * <p>These are not part of the entry module's bundle: the build driver rewrites
     * that one file, and a script only a handful of pages ask for would otherwise
     * sit on every page's critical path.
     *
     * @param fileName the script's name under {@code assets/js}
     * @return this object
     */
    public Head addDeferredScript(DocPath fileName) {
        deferredScripts.add(fileName);
        return this;
    }

    /**
     * <p>Specifies a value for a
     * <a href="https://en.wikipedia.org/wiki/Canonical_link_element">canonical link</a>
     * in the {@code <head>} element.
     * @param link the value for the canonical link
     */
    public void setCanonicalLink(DocPath link) {
        this.canonicalLink = link;
    }

    /**
     * <p>Adds additional content to be included in the HEAD element.
     *
     * @param contents the content
     * @return this object
     */
    public Head addContent(Content... contents) {
        extraContent.addAll(Arrays.asList(contents));
        return this;
    }

    /**
     * <p>{@inheritDoc}
     *
     * @implSpec This implementation always returns {@code false}.
     *
     * @return {@code false}
     */
    @Override
    public boolean isEmpty() {
        return false;
    }

    @Override
    public boolean write(Writer out, String newline, boolean atNewline) throws IOException {
        return toContent().write(out, newline, atNewline);
    }

    /**
     * <p>Returns the HTML for the HEAD element.
     *
     * @return the HTML
     */
    private Content toContent() {
        var head = HtmlTree.of(HtmlTag.HEAD)
            .add(getGeneratedBy(showTimestamp, generatedDate))
            .add(HtmlTree.TITLE(title));

        head.add(HtmlTree.META("viewport", "width=device-width, initial-scale=1"));

        // Hide the controls that only work with script (the search box, the
        // interactive tree) when script is off. They carry the "script" class;
        // this style lives inside <noscript>, so a browser with script enabled
        // ignores it and shows them, while one with script disabled applies it
        // and drops them. Hiding rather than disabling: a greyed control that
        // cannot be used reads as broken, an absent one reads as not offered.
        head.add(HtmlTree.NOSCRIPT(
                HtmlTree.of(HtmlTag.STYLE).add(".script{display:none!important}")));

        if (charset != null) { // compatibility; should this be allowed?
            head.add(HtmlTree.META("Content-Type", "text/html", charset));
        }

        if (showTimestamp) {
            DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd");
            head.add(HtmlTree.META("dc.created", generatedDate.format(dateFormat)));
        }

        if (description != null) {
            head.add(HtmlTree.META("description", description));
        }

        for (String k : keywords) {
            head.add(HtmlTree.META("keywords", k));
        }

        if (canonicalLink != null) {
            var link = HtmlTree.of(HtmlTag.LINK)
                .put(HtmlAttr.REL, "canonical")
                .put(HtmlAttr.HREF, canonicalLink.getPath());
            head.add(link);
        }

        addStylesheets(head);
        addScripts(head);
        extraContent.forEach(head::add);

        return head;
    }

    private Comment getGeneratedBy(boolean timestamp, ZonedDateTime buildDate) {
        String text = "Generated by javadoc"; // marker string, deliberately not localized
        text += " (" + docletVersion.feature() + ")";
        if (timestamp) {
            DateTimeFormatter fmt =
                    DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss zzz yyyy").withLocale(Locale.US);
            text += " on " + buildDate.format(fmt);
        }
        return new Comment(text);
    }

    private void addStylesheets(HtmlTree head) {
        // Declared rather than left to the browser's automatic probe at the site
        // root: the favicon lives under assets/, so nothing declares it unless
        // this does. Two icons are declared: with no script the browser picks by
        // the media query, and the theme script re-points both at the reader's
        // chosen theme - which may differ from the OS - by rewriting each media.
        head.add(HtmlTree.of(HtmlTag.LINK)
                .put(HtmlAttr.ID, "favicon-light")
                .put(HtmlAttr.REL, "icon")
                .put(HtmlAttr.HREF, pathToRoot.resolve(DocPaths.FAVICON).getPath()));
        head.add(HtmlTree.of(HtmlTag.LINK)
                .put(HtmlAttr.ID, "favicon-dark")
                .put(HtmlAttr.REL, "icon")
                .put(HtmlAttr.MEDIA, "(prefers-color-scheme: dark)")
                .put(HtmlAttr.HREF, pathToRoot.resolve(DocPaths.FAVICON_DARK).getPath()));
        if (mainStylesheet == null) {
            // The fork ships no default stylesheet: every build supplies one with
            // --main-stylesheet, because the I2P theme exists only as that file.
            // Continuing here would emit pages that link a stylesheet which was
            // never copied, so the site would render unstyled - which is exactly
            // the failure nobody notices until it is published.
            throw new IllegalStateException(
                    "no main stylesheet configured; pass --main-stylesheet");
        }
        addStylesheet(head, DocPaths.ASSETS_CSS.resolve(mainStylesheet));

        // Additional sheets are copied into assets/css beside the main one, so they
        // resolve under the same prefix. The source pages add their own sheet here
        // rather than through a second link tag, so every page reaches the head
        // through this one path.
        for (DocPath sheet : additionalStylesheets) {
            addStylesheet(head, DocPaths.ASSETS_CSS.resolve(sheet));
        }

        // A local sheet belongs to the page's own doc-files directory and carries
        // that path already, so it gets no prefix.
        for (DocPath sheet : localStylesheets) {
            addStylesheet(head, sheet);
        }
    }

    private void addStylesheet(HtmlTree head, DocPath stylesheet) {
        head.add(HtmlTree.LINK("stylesheet", "text/css",
                pathToRoot.resolve(stylesheet).getPath()));
    }

    private void addScripts(HtmlTree head) {
        // The theme bootstrap and the progress bar come before the entry script: the
        // bootstrap settles the palette before the first paint, and the bar has to be
        // running while the bundle and the images are still arriving.
        if (index && pathToRoot != null) {
            addSearchPreloads(head);
            addBootstrapScript(head, pathToRoot);
            addProgressScript(head);
        }
        if (addDefaultScript) {
            addDeferredScriptElement(head, DocPaths.MAIN_JS);
        }
        for (DocPath script : deferredScripts) {
            addDeferredScriptElement(head, script);
        }
        for (HtmlConfiguration.JavaScriptFile javaScriptFile : additionalScripts) {
            addScriptElement(head, javaScriptFile);
        }
    }

    /**
     * <p>Declares the search script and the five index files it reads, so the browser
     * fetches them while the page is still being built.
     *
     * Nothing in the markup references those files: the entry script injects them
     * once the document is parsed, so the browser cannot discover them until the
     * bundle has itself arrived and run. That leaves the largest of them,
     * member-search-index.js, starting its fetch after the stylesheets and the
     * images, and the page reveal waits on the load event, which counts those
     * subresources. Declaring them here lets all six be fetched beside the rest of
     * the page, and the injected scripts then read from cache.
     *
     * The hrefs are exactly the paths search-index.js will request, so the
     * preload is the same request rather than a second one. DocPaths spells the
     * index files with their assets/js prefix already on and search.js without
     * it, so the prefix is added only where it is missing.
     */
    private void addSearchPreloads(HtmlTree head) {
        DocPath assets = DocPaths.ASSETS_JS;
        DocPath[] preloaded = {
            assets.resolve(DocPaths.SEARCH_JS),
            DocPaths.MODULE_SEARCH_INDEX_JS,
            DocPaths.PACKAGE_SEARCH_INDEX_JS,
            DocPaths.TYPE_SEARCH_INDEX_JS,
            DocPaths.TAG_SEARCH_INDEX_JS,
            DocPaths.MEMBER_SEARCH_INDEX_JS,
        };
        for (DocPath script : preloaded) {
            head.add(HtmlTree.of(HtmlTag.LINK)
                    .put(HtmlAttr.REL, "preload")
                    .put(HtmlAttr.AS, "script")
                    .put(HtmlAttr.HREF, pathToRoot.resolve(script).getPath()));
        }
    }

    /**
     * <p>A short script in the document head that settles the theme before the page
     * paints, and publishes the path back to the documentation root that the main
     * script needs to address assets.
     *
     * It deliberately depends on nothing. This used to be a call at the end of
     * the body to {@code initTheme()} and {@code loadScripts()}, both of which are
     * defined in script.js; when that file failed to arrive - a 404, a wrong
     * permission, a machine offline - the call threw a ReferenceError, the theme
     * was never chosen at all, and the sidebar rendered in the light palette on top
     * of a dark page. The main script now initialises itself on DOMContentLoaded,
     * so nothing here has to call into it.
     */
    private void addBootstrapScript(HtmlTree head, DocPath pathToRoot) {
        String ptrPath = pathToRoot.isEmpty() ? "." : pathToRoot.getPath();
        Script script = new Script();
        script.append("const pathtoroot=")
                .appendStringLiteral(ptrPath + "/")
                // "theme", the key the theme module reads and writes. This read used to
                // name a different key, so a preference the reader had already
                // chosen was invisible here and the page painted in the OS theme
                // before the theme module corrected it a moment later.
                .append(";(function(){document.documentElement.classList.add(\"js\");")
                .append("try{var t=localStorage.getItem(\"theme\");")
                .append("if(t!==\"light\"&&t!==\"dark\")")
                .append("t=matchMedia(\"(prefers-color-scheme: dark)\").matches?\"dark\":\"light\";")
                .append("document.documentElement.setAttribute(\"data-theme\",t)")
                .append("}catch(e){}})();");
        head.add(script.asContent());
    }

    /**
     * <p>Adds the top progress bar and starts it. The script is deliberately blocking
     * and placed ahead of the entry module: the bar has to be painting while the
     * stylesheet, the module graph and the images are still arriving, so it cannot
     * be deferred the way a module is. It is small and cached, so the cost is a
     * single round-trip before the first paint.
     *
     * The bar uses the library's own themes - midnight on a dark page, classic
     * otherwise - chosen from the {@code data-theme} the bootstrap script has just
     * set, so the colour is right before the stylesheet arrives. The library hides
     * the bar on the window load event.
     */
    private void addProgressScript(HtmlTree head) {
        DocPath progressx = pathToRoot.resolve(DocPaths.ASSETS_JS).resolve("progressx.js");
        head.add(HtmlTree.SCRIPT(progressx.getPath()));
        Script show = new Script();
        show.append("progressx.show(document.documentElement.getAttribute(\"data-theme\")")
                .append("===\"dark\"?\"midnight\":\"classic\");");
        head.add(show.asContent());
    }

    /**
     * <p>Adds the entry point as a classic deferred script.
     *
     * <p>The build driver bundles the module sources into this one file, and a
     * classic script is what makes the documentation readable straight from the
     * file system: browsers refuse to load ES modules over {@code file:} (each
     * file URL is its own opaque origin, so the module fetch fails the CORS
     * check before it starts), which leaves a double-clicked {@code index.html}
     * without search, tabs, or theme. {@code defer} keeps the execution order
     * the module had: after parsing, after the inline bootstrap has defined
     * {@code pathtoroot}, and before {@code DOMContentLoaded}.
     */
    private void addDeferredScriptElement(HtmlTree head, DocPath filePath) {
        DocPath scriptFile = pathToRoot.resolve(DocPaths.ASSETS_JS).resolve(filePath);
        head.add(HtmlTree.SCRIPT(scriptFile.getPath())
                .put(HtmlAttr.DEFER, ""));
    }

    /**
     * <p>Adds a script copied in by {@code --add-script}, declaring it as an ES
     * module when {@link HtmlConfiguration.JavaScriptFile} says it is one.
     *
     * @param head   the head element to add the tag to
     * @param script the script and the way it must be loaded
     */
    private void addScriptElement(HtmlTree head, HtmlConfiguration.JavaScriptFile script) {
        DocPath scriptFile = pathToRoot.resolve(DocPaths.ASSETS_JS).resolve(script.path());
        HtmlTree scriptTag = HtmlTree.SCRIPT(scriptFile.getPath());
        if (script.isModule()) {
            // same reason as the entry module: a module without crossorigin is a
            // different resource than the one a preload declared
            head.add(scriptTag.put(HtmlAttr.TYPE, "module").put(HtmlAttr.CROSSORIGIN, "anonymous"));
        } else {
            head.add(scriptTag);
        }
    }
}
