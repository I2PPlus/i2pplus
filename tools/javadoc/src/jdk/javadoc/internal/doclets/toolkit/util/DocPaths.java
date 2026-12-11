/*
 * Copyright (c) 1998, 2026, Oracle and/or its affiliates. All rights reserved.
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

package jdk.javadoc.internal.doclets.toolkit.util;

import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;

/**
 * <p>Standard DocPath objects.
 */
public class DocPaths {
    private final String moduleSeparator;
    private final Utils utils;

    public DocPaths(Utils utils) {
        this.utils = utils;
        moduleSeparator = "/module-";
    }

    /** <p>The name of the file for all classes index. */
    public static final DocPath ALLCLASSES_INDEX = DocPath.create("allclasses-index.html");

    /** <p>The name of the file for all packages index. */
    public static final DocPath ALLPACKAGES_INDEX = DocPath.create("allpackages-index.html");

    /** <p>The name of the sub-directory for storing class usage info. */
    public static final DocPath CLASS_USE = DocPath.create("class-use");

    /** <p>The name of the file for constant values. */
    public static final DocPath CONSTANT_VALUES = DocPath.create("constant-values.html");

    /** <p>The name of the subdirectory for user-provided additional documentation files. */
    public static final DocPath DOC_FILES = DocPath.create("doc-files");

    /** <p>The name of the file for the element list. */
    public static final DocPath ELEMENT_LIST = DocPath.create("assets/element-list");

    /** <p>The name of the svg file showing a magnifying glass on the search box. */
    public static final DocPath GLASS_SVG = DocPath.create("search.svg");

    /** <p>The name of the main index file. */
    public static final DocPath INDEX = DocPath.create("index.html");

    /** <p>The entry-point module a page loads; it imports every other module. */
    public static final DocPath MAIN_JS = DocPath.create("main.js");

    /** <p>The top progress bar, loaded blocking in the head ahead of the entry module. */
    public static final DocPath PROGRESSX_JS = DocPath.create("progressx.js");

    /** <p>The safe-storage module. */
    public static final DocPath STORAGE_JS = DocPath.create("storage.js");

    /** <p>The theme module. */
    public static final DocPath THEME_JS = DocPath.create("theme.js");

    /** <p>The summary-table tabs and categories module. */
    public static final DocPath TABLE_TABS_JS = DocPath.create("table-tabs.js");

    /** <p>The sidebar resize and view-switching module. */
    public static final DocPath SIDEBAR_JS = DocPath.create("sidebar.js");

    /** <p>The lazy type-tree module. */
    public static final DocPath TYPE_TREE_JS = DocPath.create("type-tree.js");

    /** <p>The search-index loading module. */
    public static final DocPath SEARCH_INDEX_JS = DocPath.create("search-index.js");

    /** <p>The name of the downwards pointing angle icon. */
    public static final DocPath DOWN_SVG = DocPath.create("down.svg");

    /** <p>The name of the link icon file. */
    public static final DocPath LINK_SVG = DocPath.create("link.svg");

    /** <p>The name of the external link icon. */
    public static final DocPath EXTERNAL_LINK_SVG = DocPath.create("external-link.svg");

    /** <p>The name of the magnifying glass icon for the dark theme. */
    public static final DocPath GLASS_DARK_SVG = DocPath.create("search.svg");

    /** <p>The name of the closing cross icon for the dark theme. */
    public static final DocPath X_DARK_SVG = DocPath.create("x-dark.svg");

    /** <p>The name of the icon marking a package on tabs. */
    public static final DocPath PACKAGE_SVG = DocPath.create("package.svg");

    /** <p>The name of the right pointing angle icon. */
    public static final DocPath RIGHT_SVG = DocPath.create("right.svg");

    /** <p>The name of the moon icon for the dark theme. */
    public static final DocPath MOON_SVG = DocPath.create("moon.svg");

    /** <p>The name of the sun icon for the light theme. */
    public static final DocPath SUN_SVG = DocPath.create("sun.svg");

    /** <p>The name of the member search index js file. */
    public static final DocPath MEMBER_SEARCH_INDEX_JS = DocPath.create("assets/js/member-search-index.js");

    /** <p>The name of the module search index js file. */
    public static final DocPath MODULE_SEARCH_INDEX_JS = DocPath.create("assets/js/module-search-index.js");

    /** <p>The name of the file for the overview summary. */
    public static final DocPath OVERVIEW_SUMMARY = DocPath.create("overview-summary.html");

    /** <p>The name of the file for the overview tree. */
    public static final DocPath OVERVIEW_TREE = DocPath.create("overview-tree.html");

    /** <p>The name of the file for the package list. This is to support the legacy mode. */
    public static final DocPath PACKAGE_LIST = DocPath.create("package-list");

    /** <p>The name of the package search index js file. */
    public static final DocPath PACKAGE_SEARCH_INDEX_JS = DocPath.create("assets/js/package-search-index.js");

    /** <p>The name of the file for the package summary. */
    public static final DocPath PACKAGE_SUMMARY = DocPath.create("package-summary.html");

    /** <p>The name of the file for the package tree. */
    public static final DocPath PACKAGE_TREE = DocPath.create("package-tree.html");

    /** <p>The name of the file for the package usage info. */
    public static final DocPath PACKAGE_USE = DocPath.create("package-use.html");

    /** <p>The name of the doc-file for restricted methods. */
    public static final DocPath RESTRICTED_DOC = DocPath.create("RestrictedMethods.html");

    /** <p>The name of the directory for the stylesheets. */
    public static final DocPath ASSETS_CSS = DocPath.create("assets/css");
    // The icon artwork imported by the main stylesheet: masks must be data
    // URIs to survive file://, so they live apart from the hand-written CSS.
    public static final DocPath IMAGES_CSS = DocPath.create("images.css");

    /**
     * <p>The stylesheet the source views carry: the code pane, the line-number gutter,
     * the controls that open a snippet, and the syntax colours. Copied only when
     * {@code -linksource} is on, because no page asks for it otherwise.
     */
    public static final DocPath SOURCE_CSS = DocPath.create("source.css");

    /**
     * <p>The Java syntax highlighter and snippet opener the source views load. A
     * classic script rather than part of the entry module: it is dead weight on the
     * pages of a build that embeds no source, and only the class pages carry source
     * to colour.
     */
    public static final DocPath SYNTAX_JS = DocPath.create("syntax.js");

    /** <p>The name of the favicon, declared from every page rather than probed at the root. */
    public static final DocPath FAVICON = DocPath.create("assets/img/favicon.ico");

    /** <p>The dark-theme favicon, chosen by the browser's media query without script
     * and re-pointed by the theme script when the reader's choice differs from the OS. */
    public static final DocPath FAVICON_DARK = DocPath.create("assets/img/favicon-dark.png");

    /** <p>The name of the directory for the images referenced from a page or a stylesheet. */
    public static final DocPath ASSETS_IMG = DocPath.create("assets/img");

    /** <p>The name of the directory for the scripts and the search indexes they load. */
    public static final DocPath ASSETS_JS = DocPath.create("assets/js");

    /** <p>The name of the file for search page. */
    public static final DocPath SEARCH_PAGE = DocPath.create("search.html");

    /** <p>The sidebar type tree index. */
    public static final DocPath TREE_INDEX = DocPath.create("assets/js/tree.js");
    public static final DocPath TREE_NOSCRIPT = DocPath.create("tree-noscript.html");

    /**
     * <p>Returns the path for a type element.
     * For example, if the type element is {@code java.lang.Object},
     * the path is {@code java/lang/Object.html}.
     *
     * @param typeElement the type element
     * @return the path
     */
    public DocPath forClass(TypeElement typeElement) {
        return (typeElement == null)
                ? DocPath.empty
                : forPackage(utils.containingPackage(typeElement)).resolve(forName(typeElement));
    }

    /**
     * <p>Returns the path for the simple name of a type element.
     * For example, if the type element is {@code java.lang.Object},
     * the path is {@code Object.html}.
     *
     * @param typeElement the type element
     * @return the path
     */
    public DocPath forName(TypeElement typeElement) {
        return (typeElement == null)
                ? DocPath.empty
                : new DocPath(utils.getSimpleName(typeElement) + ".html");
    }

    public static DocPath forModule(ModuleElement mdle) {
        return mdle == null || mdle.isUnnamed()
                ? DocPath.empty
                : DocPath.create(mdle.getQualifiedName().toString());
    }

    /**
     * <p>Returns the path for the package of a type element.
     * For example, if the type element is {@code java.lang.Object},
     * the path is {@code java/lang}.
     *
     * @param typeElement the type element
     * @return the path
     */
    public DocPath forPackage(TypeElement typeElement) {
        return (typeElement == null)
                ? DocPath.empty
                : forPackage(utils.containingPackage(typeElement));
    }

    /**
     * <p>Returns the path for a package.
     * For example, if the package is {@code java.lang},
     * the path is {@code java/lang}.
     *
     * @param pkgElement the package element
     * @return the path
     */
    public DocPath forPackage(PackageElement pkgElement) {
        if (pkgElement == null || pkgElement.isUnnamed()) {
            return DocPath.empty;
        }

        DocPath pkgPath = DocPath.create(pkgElement.getQualifiedName().toString().replace('.', '/'));
        ModuleElement mdle = (ModuleElement) pkgElement.getEnclosingElement();
        return forModule(mdle).resolve(pkgPath);
    }

    /**
     * <p>Returns the inverse path for a package.
     * For example, if the package is {@code java.lang},
     * the inverse path is {@code ../..}.
     *
     * @param pkgElement the package element
     * @return the path
     */
    public static DocPath forRoot(PackageElement pkgElement) {
        String name = (pkgElement == null || pkgElement.isUnnamed())
                ? ""
                : pkgElement.getQualifiedName().toString();
        return new DocPath(name.replace('.', '/').replaceAll("[^/]+", ".."));
    }

    /**
     * <p>The path for the file for a module's summary page.
     * @param mdle the module
     * @return the path
     */
    public DocPath moduleSummary(ModuleElement mdle) {
        return createModulePath(mdle, "summary.html");
    }

    /**
     * <p>The path for the file for a module's summary page.
     * @param mdleName the module
     * @return the path
     */
    public DocPath moduleSummary(String mdleName) {
        return createModulePath(mdleName, "summary.html");
    }

    private DocPath createModulePath(ModuleElement mdle, String path) {
        return DocPath.create(mdle.getQualifiedName() + moduleSeparator + path);
    }

    private DocPath createModulePath(String moduleName, String path) {
        return DocPath.create(moduleName + moduleSeparator + path);
    }

    /** <p>The name of the sub-package from which resources are read. */
    public static final DocPath RESOURCES = DocPath.create("resources");

    /** <p>The name of the search javascript file. */
    public static final DocPath SEARCH_JS = DocPath.create("search.js");

    /** <p>The name of the file for the serialized form info. */
    public static final DocPath SERIALIZED_FORM = DocPath.create("serialized-form.html");

    /** <p>The name of the tag search index js file. */
    public static final DocPath TAG_SEARCH_INDEX_JS = DocPath.create("assets/js/tag-search-index.js");

    /** <p>The name of the type search index js file. */
    public static final DocPath TYPE_SEARCH_INDEX_JS = DocPath.create("assets/js/type-search-index.js");

    /** <p>The name of the svg file for undo button on the search box. */
    public static final DocPath X_SVG = DocPath.create("x.svg");

}
