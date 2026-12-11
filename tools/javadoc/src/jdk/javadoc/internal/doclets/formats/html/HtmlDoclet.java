/*
 * Copyright (c) 1997, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.io.FileNotFoundException;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.function.Function;

import javax.lang.model.SourceVersion;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;

import jdk.javadoc.doclet.Doclet;
import jdk.javadoc.doclet.DocletEnvironment;
import jdk.javadoc.doclet.Reporter;
import jdk.javadoc.internal.doclets.toolkit.AbstractDoclet;
import jdk.javadoc.internal.doclets.toolkit.DocletException;
import jdk.javadoc.internal.doclets.toolkit.Messages;
import jdk.javadoc.internal.doclets.toolkit.util.ClassTree;
import jdk.javadoc.internal.doclets.toolkit.util.DocFile;
import jdk.javadoc.internal.doclets.toolkit.util.DocFileIOException;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;
import jdk.javadoc.internal.doclets.toolkit.util.ResourceIOException;

/**
 * <p>The class with "start" method, calls individual Writers.
 */
public class HtmlDoclet extends AbstractDoclet {

    /**
     * <p>Creates a doclet to generate HTML documentation,
     * specifying the "initiating doclet" to be used when
     * initializing any taglets for this doclet.
     * An initiating doclet is one that delegates to
     * this doclet.
     *
     * @param initiatingDoclet the initiating doclet
     */
    public HtmlDoclet(Doclet initiatingDoclet) {
        this.initiatingDoclet = initiatingDoclet;
    }

    @Override // defined by Doclet
    public String getName() {
        return "Html";
    }

    /**
     * <p>The initiating doclet, to be specified when creating
     * the configuration.
     */
    private final Doclet initiatingDoclet;

    /**
     * <p>The global configuration information for this run.
     * Initialized in {@link #init(Locale, Reporter)}.
     */
    private HtmlConfiguration configuration;

    /**
     * <p>Object for generating messages and diagnostics.
     */
    private Messages messages;

    /**
     * <p>Factory for page- and member-writers.
     */
    private WriterFactory writerFactory;

    @Override // defined by Doclet
    public void init(Locale locale, Reporter reporter) {
        configuration = new HtmlConfiguration(initiatingDoclet, locale, reporter);
        messages = configuration.getMessages();
        writerFactory = configuration.getWriterFactory();
    }

    /**
     * <p>Create the configuration instance.
     * Override this method to use a different
     * configuration.
     *
     * @return the configuration
     */
    @Override // defined by AbstractDoclet
    public HtmlConfiguration getConfiguration() {
        return configuration;
    }

    @Override
    protected Function<String, String> getResourceKeyMapper(DocletEnvironment docEnv) {
        SourceVersion sv = docEnv.getSourceVersion();
        Map<String, String> map = new HashMap<>();
        String[][] pairs = {
                // in standard.properties
                { "doclet.Enum_Hierarchy", "doclet.Enum_Class_Hierarchy" },
                { "doclet.Annotation_Type_Hierarchy", "doclet.Annotation_Interface_Hierarchy" },
                { "doclet.Href_Annotation_Title", "doclet.Href_Annotation_Interface_Title" },
                { "doclet.Href_Enum_Title", "doclet.Href_Enum_Class_Title" },
                { "doclet.Annotation_Types", "doclet.Annotation_Interfaces" },
                { "doclet.Annotation_Type_Members", "doclet.Annotation_Interface_Members" },
                { "doclet.annotation_types", "doclet.annotation_interfaces" },
                { "doclet.annotation_type_members", "doclet.annotation_interface_members" },
                { "doclet.help.enum.intro", "doclet.help.enum.class.intro" },
                { "doclet.help.annotation_type.intro", "doclet.help.annotation_interface.intro" },
                { "doclet.help.annotation_type.declaration", "doclet.help.annotation_interface.declaration" },
                { "doclet.help.annotation_type.description", "doclet.help.annotation_interface.description" },

                // in doclets.properties
                { "doclet.Enums", "doclet.EnumClasses" },
                { "doclet.AnnotationType", "doclet.AnnotationInterface" },
                { "doclet.AnnotationTypes", "doclet.AnnotationInterfaces" },
                { "doclet.annotationtype", "doclet.annotationinterface" },
                { "doclet.annotationtypes", "doclet.annotationinterfaces" },
                { "doclet.Enum", "doclet.EnumClass" },
                { "doclet.enum", "doclet.enumclass" },
                { "doclet.enums", "doclet.enumclasses" },
                { "doclet.Annotation_Type_Member", "doclet.Annotation_Interface_Member" },
                { "doclet.enum_values_doc.fullbody", "doclet.enum_class_values_doc.fullbody" },
                { "doclet.enum_values_doc.return", "doclet.enum_class_values_doc.return" },
                { "doclet.enum_valueof_doc.fullbody", "doclet.enum_class_valueof_doc.fullbody" },
                { "doclet.enum_valueof_doc.throws_ila", "doclet.enum_class_valueof_doc.throws_ila" },
                { "doclet.search.types", "doclet.search.classes_and_interfaces"}
        };
        for (String[] pair : pairs) {
            if (sv.compareTo(SourceVersion.RELEASE_16) >= 0) {
                map.put(pair[0], pair[1]);
            } else {
                map.put(pair[1], pair[0]);
            }
        }
        return (k) -> map.getOrDefault(k, k);
    }

    /**
     * <p>Generates the pages that are neither a class page nor a package page: the
     * constant and serialized-form summaries, the class-use pages, the type trees,
     * the all-classes and all-packages indexes with their search files, and the
     * stylesheets, scripts and images the site is built from.
     *
     * <p>Two parts of the order are load-bearing. The class-use pages are written
     * early because they are the largest and holding them to the end keeps their
     * data in memory across the rest of the run. The index, on the other hand, is
     * filled as the declaration pages are written, so the index and search files can
     * only be built once every page has added its entries.
     *
     * @throws DocletException if there is a problem while writing the other files
     */
    @Override // defined by AbstractDoclet
    protected void generateOtherFiles(ClassTree classTree)
            throws DocletException {
        super.generateOtherFiles(classTree);

        writerFactory.newConstantsSummaryWriter().buildPage();
        writerFactory.newSerializedFormWriter().buildPage();

        var options = configuration.getOptions();
        // Modules with no documented classes may be specified on the
        // command line to specify a service provider, allow these.
        if (configuration.getSpecifiedModuleElements().isEmpty() &&
                configuration.topFile.isEmpty()) {
            messages.error("doclet.No_Non_Deprecated_Classes_To_Document");
            return;
        }
        copyFile(options.stylesheetFile(), DocPaths.ASSETS_CSS);
        for (String stylesheet : options.additionalStylesheets()) {
            copyFile(stylesheet, DocPaths.ASSETS_CSS);
        }
        for (String script : options.additionalScripts()) {
            copyFile(script, DocPaths.ASSETS_JS);
        }
        // do early to reduce memory footprint
        if (options.classUse()) {
            ClassUseWriter.generate(configuration, classTree);
        }

        if (options.createTree()) {
            writerFactory.newTreeWriter(classTree).buildPage();
        }

        if (options.createOverview()) {
            writerFactory.newPackageIndexWriter().buildPage();
        }

        if (options.createIndex()) {

            configuration.indexBuilder.addElements();

            writerFactory.newAllClassesIndexWriter().buildPage();
            if (!configuration.packages.isEmpty()) {
                writerFactory.newAllPackagesIndexWriter().buildPage();
            }

            configuration.indexBuilder.createSearchIndexFiles();
            writerFactory.newSearchWriter().buildPage();
            writerFactory.newTreeIndexWriter().buildPage();
        }

        if (options.createOverview()) {
            IndexRedirectWriter.generate(configuration, DocPaths.OVERVIEW_SUMMARY, DocPaths.INDEX);
        } else {
            IndexRedirectWriter.generate(configuration);
        }

        // The fork has no default stylesheet to fall back on, so an empty
        // stylesheetFile is a configuration error rather than a cue to copy one
        // out of the resources. Failing here beats emitting a site whose pages
        // link a stylesheet that was never written.
        if (options.stylesheetFile().isEmpty()) {
            throw new IllegalStateException(
                    "no stylesheet file given; the fork ships no default, pass --main-stylesheet");
        }
        copyFile(options.stylesheetFile(), DocPaths.ASSETS_CSS);
        // The stylesheet's icon import: shipped beside it, always, whatever the
        // main stylesheet's own name is.
        copyResource(DocPaths.IMAGES_CSS, DocPaths.ASSETS_CSS.resolve(DocPaths.IMAGES_CSS), true);

        // The source views' own stylesheet: shipped only when the build embeds
        // source, because a build without -linksource has no page that asks for it.
        if (options.linkSource()) {
            copyResource(DocPaths.SOURCE_CSS, DocPaths.ASSETS_CSS.resolve(DocPaths.SOURCE_CSS), true);
        }

        // The highlighter ships on every build: it colours the source panes when
        // there are any, and the example blocks in the comments whether or not there
        // are, and those are on pages of every kind.
        copyResource(DocPaths.SYNTAX_JS, DocPaths.ASSETS_JS.resolve(DocPaths.SYNTAX_JS), true);

        copyResource(DocPaths.MAIN_JS, DocPaths.ASSETS_JS.resolve(DocPaths.MAIN_JS), true);
        copyResource(DocPaths.PROGRESSX_JS, DocPaths.ASSETS_JS.resolve(DocPaths.PROGRESSX_JS), true);
        copyResource(DocPaths.STORAGE_JS, DocPaths.ASSETS_JS.resolve(DocPaths.STORAGE_JS), true);
        copyResource(DocPaths.THEME_JS, DocPaths.ASSETS_JS.resolve(DocPaths.THEME_JS), true);
        copyResource(DocPaths.TABLE_TABS_JS, DocPaths.ASSETS_JS.resolve(DocPaths.TABLE_TABS_JS), true);
        copyResource(DocPaths.SIDEBAR_JS, DocPaths.ASSETS_JS.resolve(DocPaths.SIDEBAR_JS), true);
        copyResource(DocPaths.TYPE_TREE_JS, DocPaths.ASSETS_JS.resolve(DocPaths.TYPE_TREE_JS), true);
        copyResource(DocPaths.SEARCH_INDEX_JS, DocPaths.ASSETS_JS.resolve(DocPaths.SEARCH_INDEX_JS), true);
        copyResource(DocPaths.DOWN_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.DOWN_SVG), true);
        copyResource(DocPaths.RIGHT_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.RIGHT_SVG), true);
        copyResource(DocPaths.LINK_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.LINK_SVG), true);
        copyResource(DocPaths.MOON_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.MOON_SVG), true);
        copyResource(DocPaths.SUN_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.SUN_SVG), true);
        copyResource(DocPaths.GLASS_DARK_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.GLASS_DARK_SVG), true);
        copyResource(DocPaths.X_DARK_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.X_DARK_SVG), true);
        copyResource(DocPaths.EXTERNAL_LINK_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.EXTERNAL_LINK_SVG), true);
        copyResource(DocPaths.PACKAGE_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.PACKAGE_SVG), true);

        // The kind artwork, painted isometric in the package box's projection and
        // used at both sizes - the title bar and the sidebar tree - so the two
        // agree. Nothing masks these, so they are plain file references in
        // images.css and no data URI is needed. The tree's group toggles are masks,
        // and their URIs are inlined there from the sources in assets/img.
        for (String name : new String[] {"art-class.svg", "art-interface.svg", "art-enum.svg",
                "art-annotation.svg", "art-record.svg", "art-object.svg"}) {
            copyResource(DocPath.create(name), DocPaths.ASSETS_IMG.resolve(name), true);
        }

        if (options.createIndex()) {
            copyResource(DocPaths.SEARCH_JS, DocPaths.ASSETS_JS.resolve(DocPaths.SEARCH_JS), true);
            copyResource(DocPaths.GLASS_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.GLASS_SVG), false);
            copyResource(DocPaths.X_SVG, DocPaths.ASSETS_IMG.resolve(DocPaths.X_SVG), false);
        }

        // Print a notice if the documentation contains diagnostic markers
        if (messages.containsDiagnosticMarkers()) {
            messages.notice("doclet.contains.diagnostic.markers");
        }
    }

    @Override
    protected void generateFiles() throws DocletException {
        super.generateFiles();

        // Every page the writers handed over is written by the renderer's threads;
        // nothing past here may look at the output until they have all landed, and a
        // write that failed has to be reported before the run calls itself done.
        configuration.pageRenderer.drain();

        if (configuration.tagletManager != null) { // may be null, if no files generated, perhaps because of errors
            configuration.tagletManager.printReport();
        }
    }

    @Override // defined by AbstractDoclet
    protected void generateClassFiles(SortedSet<TypeElement> typeElems, ClassTree classTree)
            throws DocletException {
        for (TypeElement te : typeElems) {
            if (utils.isHidden(te) ||
                    !(configuration.isGeneratedDoc(te) && utils.isIncluded(te))) {
                continue;
            }
            writerFactory.newClassWriter(te, classTree).buildPage();
        }
    }

    @Override // defined by AbstractDoclet
    protected void generatePackageFiles(ClassTree classTree) throws DocletException {
        HtmlOptions options = configuration.getOptions();
        Set<PackageElement> packages = configuration.packages;
        List<PackageElement> pList = new ArrayList<>(packages);
        for (PackageElement pkg : pList) {
            // if -nodeprecated option is set and the package is marked as
            // deprecated, do not generate the package-summary.html, package-frame.html
            // and package-tree.html pages for that package.
            if (!(options.noDeprecated() && utils.isDeprecated(pkg))) {
                writerFactory.newPackageWriter(pkg).buildPage();
                if (options.createTree()) {
                    PackageTreeWriter.generate(configuration, pkg, options.noDeprecated());
                }
            }
        }
    }

    @Override // defined by Doclet
    public Set<? extends Option> getSupportedOptions() {
        return configuration.getOptions().getSupportedOptions();
    }

    private void copyResource(DocPath sourcePath, DocPath targetPath, boolean replaceNewLine)
            throws DocletException {
        ReadableResource resource = resolveResource(sourcePath);
        DocFile f = DocFile.createFileForOutput(configuration, targetPath);
        f.copyResource(resource.path(), resource.url(), replaceNewLine);
    }

    private void copyFile(String filename, DocPath targetPath) throws DocFileIOException {
        if (filename.isEmpty()) {
            return;
        }

        DocFile fromfile = DocFile.createFileForInput(configuration, filename);
        DocPath path = targetPath.resolve(fromfile.getName());
        DocFile toFile = DocFile.createFileForOutput(configuration, path);
        if (toFile.isSameFile(fromfile)) {
            return;
        }

        messages.notice("doclet.Copying_File_0_To_File_1",
                fromfile.getPath(), path.getPath());
        toFile.copyFile(fromfile);
    }

    private ReadableResource resolveResource(DocPath sourcePath) throws ResourceIOException {
        DocPath resolvedPath = DocPaths.RESOURCES.resolve(sourcePath);
        // Resolve resources against doclets.formats.html package
        URL resourceURL = HtmlConfiguration.class.getResource(resolvedPath.getPath());
        if (resourceURL == null) {
            throw new ResourceIOException(sourcePath, new FileNotFoundException(resolvedPath.getPath()));
        }
        return new ReadableResource(resolvedPath, resourceURL);
    }

    private record ReadableResource(DocPath path, URL url) {
    }
}
