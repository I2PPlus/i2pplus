/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.doclets.formats.html.markup.Links;
import jdk.javadoc.internal.doclets.toolkit.util.DocLink;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;
import jdk.javadoc.internal.doclets.toolkit.util.DocPaths;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.ContentBuilder;
import jdk.javadoc.internal.html.Entity;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Text;

/**
 * <p>Factory for navigation bar.
 *
 * <p>
 * <b>This is NOT part of any supported API. If you write code that depends on this, you do so at
 * your own risk. This code and its internal interfaces are subject to change or deletion without
 * notice.</b>
 */
public class Navigation {

    private final HtmlConfiguration configuration;
    private final HtmlOptions options;
    private final Element element;
    private final Contents contents;
    private final DocPath path;
    private final DocPath pathToRoot;
    private final Links links;
    private final PageMode documentedPage;
    private Content userHeader;
    private Content pageTitle;
    private final String rowListTitle;

    /*
     * Single source of truth for the top-navigation element names. These are
     * literals, not resource keys: the host JDK ships a compiled doclets bundle
     * that wins over any forked .properties, so getText() on a stock key here
     * would silently ignore an edit. Rename a tab by changing its value here and
     * rebuilding. The theme toggle label lives in addThemeSwitcher for the same
     * reason.
     */
    static final String NAV_OVERVIEW = "Overview";
    static final String NAV_ALL_PACKAGES = "Packages";
    static final String NAV_ALL_CLASSES = "Classes & Interfaces";
    static final String NAV_CONSTANT_VALUES = "Constant Field Values";
    static final String NAV_SERIALIZED_FORM = "Serialized Form";
    static final String NAV_SEARCH = "Search";

    public enum PageMode {
        ALL_CLASSES,
        ALL_PACKAGES,
        CLASS,
        CONSTANT_VALUES,
        DOC_FILE,
        MODULE,
        OVERVIEW,
        PACKAGE,
        SEARCH,
        SERIALIZED_FORM,
        TREE,
        USE
    }

    /**
     * <p>Creates a {@code Navigation} object for a specific file, to be written in a specific HTML
     * version.
     *
     * @param element element being documented. null if its not an element documentation page
     * @param configuration the configuration object
     * @param page the kind of page being documented
     * @param path the DocPath object
     */
    public Navigation(Element element, HtmlConfiguration configuration, PageMode page, DocPath path) {
        this.configuration = configuration;
        this.options = configuration.getOptions();
        this.element = element;
        this.contents = configuration.getContents();
        this.documentedPage = page;
        this.path = path;
        this.pathToRoot = path.parent().invert();
        this.links = new Links(path);
        this.rowListTitle = configuration.getDocResources().getText("doclet.Navigation");
    }

    public Navigation setUserHeader(Content userHeader) {
        this.userHeader = userHeader;
        return this;
    }

    /**
     * <p>Sets the title of the page, which is displayed at the right-hand end of the
     * top navigation bar rather than at the head of the text column.
     *
     * <p>The built-in I2P javadoc placed the page title on the navigation bar,
     * where the reader sees it without scrolling past the type hierarchy. The
     * stock doclet puts it in the first {@code div} of the text column instead.
     * The title is built by the page writer rather than derived here, so that the
     * wording and localisation stay in one place.
     *
     * @param pageTitle the page title, or {@code null} for no title in the bar
     * @return this object
     */
    public Navigation setPageTitle(Content pageTitle) {
        this.pageTitle = pageTitle;
        return this;
    }

    /**
     * <p>Adds the links for the main navigation.
     *
     * @param target the content to which the main navigation will added
     */
    private void addMainNavLinks(Content target) {
        switch (documentedPage) {
            case OVERVIEW:
                addActivePageLink(target, contents.overviewLabel, options.createOverview());
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case PACKAGE:
                addOverviewLink(target);
                addActivePageLink(target, contents.packageLabel, true);
                if (options.classUse()) {
                    addItemToList(target, links.createLink(DocPaths.PACKAGE_USE,
                            contents.useLabel, ""));
                }
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case CLASS:
                addOverviewLink(target);
                addActivePageLink(target, contents.classLabel, true);
                if (options.classUse()) {
                    addItemToList(target, links.createLink(DocPaths.CLASS_USE.resolve(path.basename()),
                            contents.useLabel));
                }
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case USE:
                addOverviewLink(target);
                // Class-use page is still generated for deprecated classes with
                // -nodeprecated option, make sure not to link to non-existent page.
                if (!options.noDeprecated() || !configuration.utils.isDeprecated(element)) {
                    addPageElementLink(target);
                }
                addActivePageLink(target, contents.useLabel, options.classUse());
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case TREE:
                addOverviewLink(target);
                if (element != null && !configuration.utils.isModule(element)) {
                    addPageElementLink(target);
                    if (options.classUse()) {
                        if (configuration.utils.isPackage(element) || configuration.utils.isTypeElement(element)) {
                            addItemToList(target, links.createLink(DocPaths.PACKAGE_USE, contents.useLabel));
                        }
                    }
                }
                addActivePageLink(target, contents.treeLabel, options.createTree());
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case SEARCH:
                addOverviewLink(target);
                addIndexLinks(target);
                addActivePageLink(target, contents.searchLabel, options.createIndex());
                addThemeSwitcher(target);
                break;
            case ALL_CLASSES:
            case ALL_PACKAGES:
            case CONSTANT_VALUES:
            case SERIALIZED_FORM:
                addOverviewLink(target);
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            case DOC_FILE:
                addOverviewLink(target);
                if (element != null) {
                    addPageElementLink(target);
                    if (options.classUse()) {
                        if (configuration.utils.isPackage(element)) {
                            addItemToList(target, links.createLink(pathToRoot.resolve(
                                    configuration.docPaths.forPackage((PackageElement) element)
                                            .resolve(DocPaths.PACKAGE_USE)), contents.useLabel));
                        }
                    }
                }
                addIndexLinks(target);
                addSearchLink(target);
                addThemeSwitcher(target);
                break;
            default:
                break;
        }
    }

    private void addItemToList(Content list, Content item) {
        list.add(HtmlTree.LI(item));
    }

    private void addActivePageLink(Content target, Content label, boolean display) {
        if (display) {
            target.add(HtmlTree.LI(HtmlStyles.selected, label));
        }
    }

    /**
     * <p>Adds a link to the overview page if indicated by the configuration.
     * Otherwise a link to the first module or package is added.
     *
     * @param target content to add the link to
     */
    private void addOverviewLink(Content target) {
        if (options.createOverview()) {
            target.add(HtmlTree.LI(links.createLink(pathToRoot.resolve(DocPaths.INDEX),
                    Text.of(NAV_OVERVIEW), "")));
        } else if (configuration.packages.size() > 0 && !(element instanceof PackageElement)) {
            PackageElement packageElement = configuration.packages.first();
            boolean included = packageElement != null && configuration.utils.isIncluded(packageElement);
            if (!included) {
                for (PackageElement p : configuration.packages) {
                    if (p.equals(packageElement)) {
                        included = true;
                        break;
                    }
                }
            }
            if (included || packageElement == null) {
                target.add(HtmlTree.LI(links.createLink(
                        pathToRoot.resolve(configuration.docPaths.forPackage(packageElement).resolve(DocPaths.PACKAGE_SUMMARY)),
                        contents.packageLabel)));
            } else {
                DocLink crossPkgLink = configuration.extern.getExternalLink(
                        packageElement, pathToRoot, DocPaths.PACKAGE_SUMMARY.getPath());
                if (crossPkgLink != null) {
                    target.add(HtmlTree.LI(links.createLink(crossPkgLink, contents.packageLabel)));
                }
            }
        }
    }

    /**
     * <p>Adds breadcrumb navigation links for {@code element} and its containing elements
     * to {@code contents}. Only module, package and type elements are supported in
     * breadcrumb navigation.
     *
     * @param elem a module, package or type element
     * @param contents the list to which links are added
     * @param selected {@code true} if elem is the current page element
     */
    protected void addBreadcrumbLinks(Element elem, List<Content> contents, boolean selected) {
        if (elem == null) {
            return;
        } else if (elem.getKind() == ElementKind.PACKAGE) {
            // Anything that encloses this package - the module, usually - comes
            // first, then the package's own ancestry, then the package itself,
            // which the switch at the end appends as the selected crumb.
            addBreadcrumbLinks(elem.getEnclosingElement(), contents, false);
            addPackageAncestors((PackageElement) elem, contents);
        } else if (elem.getKind() != ElementKind.MODULE) {
            addBreadcrumbLinks(elem.getEnclosingElement(), contents, false);
        } else if (!configuration.showModules) {
            return;
        }
        var docPaths = configuration.docPaths;
        // The same test decides the crumb's own link and its source badge: an
        // undocumented enclosing type has neither a page here nor a source block,
        // so it stays a bare name with nothing to click.
        boolean documentedType = elem instanceof TypeElement crumbType
                && configuration.isGeneratedDoc(crumbType)
                && !configuration.utils.isHidden(crumbType);
        HtmlTree link = switch (elem) {
            case ModuleElement mdle -> links.createLink(pathToRoot.resolve(
                    docPaths.moduleSummary(mdle)),
                    Text.of(mdle.getQualifiedName()),
                    getTitle(elem));
            case PackageElement pkg -> packageLink(pkg, Text.of(pkg.getQualifiedName()));
            // Breadcrumb navigation displays nested classes as separate links.
            // Enclosing classes may be undocumented, in which case we just display the class name.
            case TypeElement type -> documentedType
                    ? links.createLink(pathToRoot.resolve(docPaths.forClass(type)),
                                    Text.of(type.getSimpleName().toString()), getTitle(elem))
                    : HtmlTree.SPAN(Text.of(type.getSimpleName().toString()));
            default -> throw new IllegalArgumentException(Objects.toString(elem));
        };
        if (selected) {
            link.setStyle(HtmlStyles.currentSel);
        }
        if (documentedType && options.linkSource()) {
            // The badge shares the crumb's entry instead of getting one of its
            // own: the caller wraps every entry in an <li> and draws the separator
            // per entry, so a second entry would read as another step in the trail
            // rather than as an action on this one.
            HtmlTree crumb = HtmlTree.SPAN(link);
            // addUnchecked: the badge is an anchor with no text of its own, and
            // add() quietly drops content that carries none.
            crumb.addUnchecked(sourceCrumbBadge((TypeElement) elem));
            link = crumb;
        }
        contents.add(link);
    }

    /**
     * <p>The badge on a type's breadcrumb crumb, jumping to the source section of
     * that type's own page - which for an enclosing class means leaving this page
     * for the page that holds its code.
     *
     * <p>Offered only when the build embeds source, so a build without
     * {@code -linksource} emits no element for the stylesheet to style. The anchor
     * carries no text: the mark is the braces artwork the stylesheet paints, and
     * the words go in the title and the ARIA label, where a reader who cannot make
     * the mark out - or whose stylesheet never arrived - still gets the answer.</p>
     *
     * @param type the type whose source is offered
     * @return the badge's anchor
     */
    private HtmlTree sourceCrumbBadge(TypeElement type) {
        DocLink link = pathToRoot
                .resolve(configuration.docPaths.forClass(type))
                .fragment(HtmlIds.CLASS_SOURCE.name());
        // A literal, not a resource key: the host JDK ships a compiled doclets
        // bundle that wins over the fork's, so a new key would never resolve.
        String title = "View source of " + configuration.utils.getSimpleName(type);
        return links.createLink(link, Text.of(""), HtmlStyles.sourceLink, title)
                .put(HtmlAttr.ARIA_LABEL, title);
    }

    /**
     * <p>Adds a link for every documented package above {@code pkg} in the package
     * name, shortest first, so the trail reads as the hierarchy it is:
     * {@code net | i2p | router | tunnel | pool}.
     *
     * <p>Package nesting is by name, not by containment: the enclosing element of
     * {@code com.google.zxing.common} is its module, not {@code com.google.zxing},
     * so walking enclosing elements alone never finds the packages a reader can
     * climb to and the trail showed only the package itself. That told them
     * nothing about where they were or how to get out.</p>
     *
     * <p>An ancestor is offered only when this run documented it, because the
     * link has to point at a package summary that actually exists: naming a
     * package that has no classes of its own produces a 404.</p>
     *
     * @param pkg the package whose ancestors are added
     * @param contents the list to which the links are added
     */
    private void addPackageAncestors(PackageElement pkg, List<Content> contents) {
        String fqn = pkg.getQualifiedName().toString();
        if (pkg.isUnnamed()) {
            return;
        }
        for (int i = fqn.indexOf('.'); i > 0; i = fqn.indexOf('.', i + 1)) {
            String name = fqn.substring(0, i);
            PackageElement ancestor = configuration.utils.elementUtils.getPackageElement(name);
            if (ancestor == null || !configuration.packages.contains(ancestor)) {
                continue;
            }
            // The segment, not the qualified name: a crumb carries the one word
            // that distinguishes this level, and the title carries the whole
            // path for anyone who wants it.
            String segment = name.substring(name.lastIndexOf('.') + 1);
            contents.add(packageLink(ancestor, Text.of(segment)));
        }
    }

    /**
     * <p>Builds a link to a package summary, titled with its full qualified name.
     */
    private HtmlTree packageLink(PackageElement pkg, Content label) {
        return links.createLink(
                pathToRoot.resolve(configuration.docPaths.forPackage(pkg).resolve(DocPaths.PACKAGE_SUMMARY)),
                label,
                getTitle(pkg));
    }

    private String getTitle(Element elem) {
        return switch (elem) {
            case ModuleElement moduleElement -> contents.moduleLabel + " " + moduleElement.getQualifiedName();
            case PackageElement packageElement ->  packageElement.isUnnamed()
                    ? contents.defaultPackageLabel.toString()
                    : contents.packageLabel + " " + configuration.utils.getPackageName(packageElement);
            case TypeElement typeElement -> {
                String key = switch (typeElement.getKind()) {
                    case INTERFACE       -> "doclet.Interface";
                    case ENUM            -> "doclet.Enum";
                    case RECORD          -> "doclet.RecordClass";
                    case ANNOTATION_TYPE -> "doclet.AnnotationType";
                    case CLASS           -> "doclet.Class";
                    default -> throw new IllegalStateException(typeElement.getKind() + " " + typeElement);
                };
                yield configuration.getDocResources().getText(key) + " "
                    + configuration.utils.getSimpleName(typeElement);
            }
            default -> throw new IllegalArgumentException(Objects.toString(elem));
        };
    }

    private void addPageElementLink(Content list) {
        Content link = switch (element) {
            case ModuleElement mdle -> links.createLink(pathToRoot.resolve(
                    configuration.docPaths.moduleSummary(mdle)), contents.moduleLabel);
            case PackageElement pkg -> links.createLink(pathToRoot.resolve(
                    configuration.docPaths.forPackage(pkg).resolve(DocPaths.PACKAGE_SUMMARY)), contents.packageLabel);
            case TypeElement type -> links.createLink(pathToRoot.resolve(
                    configuration.docPaths.forClass(type)), contents.classLabel);
            default -> throw new RuntimeException();
        };
        list.add(HtmlTree.LI(link));
    }

    // The tree pages are reachable from the sidebar, which shows the tree on
    // every page, so the top bar does not also carry a link to them: two routes
    // to the same thing, and the top bar is the one a reader is likelier to scan
    // past.

    /**
     * <p>Adds the whole-project reference listings to the top navigation bar.
     *
     * <p>The A-Z member index was dropped in favour of the sidebar type tree and
     * the search box, so the bar instead carries the four listings a reader still
     * wants by hand: every type, every package, the constant field values, and the
     * serialized form. The one for the page being read is marked selected, so the
     * bar still shows where the reader is.
     *
     * @param target the content to which the links are added
     */
    private void addIndexLinks(Content target) {
        if (options.createIndex()) {
            addIndexLink(target, NAV_ALL_PACKAGES,
                    DocPaths.ALLPACKAGES_INDEX, documentedPage == PageMode.ALL_PACKAGES);
            addIndexLink(target, NAV_ALL_CLASSES,
                    DocPaths.ALLCLASSES_INDEX, documentedPage == PageMode.ALL_CLASSES);
        }
        addIndexLink(target, NAV_CONSTANT_VALUES,
                DocPaths.CONSTANT_VALUES, documentedPage == PageMode.CONSTANT_VALUES);
        addIndexLink(target, NAV_SERIALIZED_FORM,
                DocPaths.SERIALIZED_FORM, documentedPage == PageMode.SERIALIZED_FORM);
    }

    /**
     * <p>Adds one reference-listing link, or its selected label when it names the
     * page being read.
     *
     * @param target the content to which the link is added
     * @param label the link text
     * @param path the page the link points at, from the documentation root
     * @param selected {@code true} if this link names the current page
     */
    private void addIndexLink(Content target, String label, DocPath path, boolean selected) {
        if (selected) {
            target.add(HtmlTree.LI(HtmlStyles.selected, Text.of(label)));
        } else {
            target.add(HtmlTree.LI(links.createLink(pathToRoot.resolve(path), Text.of(label), "")));
        }
    }

    private void addSearchLink(Content target) {
        if (options.createIndex()) {
            // Search runs on script, so the link to it is dropped when there is
            // none - a link to a page that can only say "needs JavaScript".
            target.add(HtmlTree.LI(links.createLink(
                    pathToRoot.resolve(DocPaths.SEARCH_PAGE), Text.of(NAV_SEARCH), ""))
                    .addStyle(HtmlStyles.script));
        }
    }

    /**
     * <p>Adds the theme toggle.
     *
     * <p>One button that switches between light and dark, rather than a menu of
     * choices: there are only two themes, and a menu to pick one of two things
     * makes the reader open it to find out what is already set. The icon is
     * drawn from CSS, so it follows the theme it is drawing.
     *
     * @param target the list the button is added to
     */
    private void addThemeSwitcher(Content target) {
        // A literal, not a resource key: the host JDK ships a compiled doclets
        // bundle that takes precedence over the .properties beside this code, so
        // a new key added there would never resolve. The script replaces this
        // label with the theme the click will switch to.
        var label = "Switch theme";
        target.add(HtmlTree.LI(HtmlStyles.themeSwitch, HtmlTree.BUTTON(HtmlIds.THEME_BUTTON)
                .put(HtmlAttr.TYPE, "button")
                .put(HtmlAttr.ARIA_LABEL, label)
                .put(HtmlAttr.TITLE, label)));
    }


    private void addSearch(Content target) {
        var resources = configuration.getDocResources();
        var placeholder = resources.getText("doclet.search_placeholder");
        var inputText = HtmlTree.INPUT(HtmlAttr.InputType.TEXT, HtmlIds.SEARCH_INPUT)
                .put(HtmlAttr.TITLE, placeholder)
                .put(HtmlAttr.PLACEHOLDER, placeholder)
                .put(HtmlAttr.ARIA_LABEL, resources.getText("doclet.search_in_documentation"))
                .put(HtmlAttr.AUTOCOMPLETE, "off")
                .put(HtmlAttr.SPELLCHECK, "false");
        var inputReset = HtmlTree.INPUT(HtmlAttr.InputType.RESET, HtmlIds.RESET_SEARCH)
                .put(HtmlAttr.VALUE, resources.getText("doclet.search_reset"));
        var searchDiv = HtmlTree.DIV(HtmlStyles.navListSearch)
                .addStyle(HtmlStyles.script)
                .put(HtmlAttr.HIDDEN, "")
                .add(inputText)
                .add(inputReset);
        target.add(searchDiv);
        var searchForm = HtmlTree.DIV(HtmlStyles.searchForm)
                .add(HtmlTree.DIV(HtmlTree.LABEL(HtmlIds.SEARCH_INPUT.name(),
                        contents.getContent("doclet.search.for"))))
                .add(HtmlTree.DIV(HtmlIds.SEARCH_INPUT_CONTAINER).addUnchecked(Text.EMPTY));
        var searchLinks = HtmlTree.DIV(HtmlStyles.searchLinks)
                .add(links.createLink(pathToRoot.resolve(DocPaths.SEARCH_PAGE),
                        contents.getContent("doclet.search.linkSearchPageLabel"))
                        .setId(HtmlIds.SEARCH_PAGE_LINK));
        target.add(HtmlTree.DIV(HtmlIds.SEARCH_RESULT_SECTION)
                .addStyle(HtmlStyles.script)
                .add(searchForm)
                .add(HtmlTree.DIV(HtmlIds.SEARCH_RESULT_CONTAINER).addUnchecked(Text.EMPTY))
                .add(searchLinks));
    }


    /**
     * <p>Returns the navigation content.
     *
     * @return the navigation content
     */
    public Content getContent() {
        if (options.noNavbar()) {
            return new ContentBuilder();
        }
        var navigationBar = HtmlTree.NAV();

        var navContent = HtmlTree.DIV(HtmlStyles.navContent);
        String toggleNavLinks = configuration.getDocResources().getText("doclet.Toggle_navigation_links");
        navigationBar.add(MarkerComments.START_OF_TOP_NAVBAR);
        // The mobile menu button uses three empty spans to produce its animated icon
        HtmlTree iconSpan = HtmlTree.SPAN(HtmlStyles.nbIcon).add(Entity.NO_BREAK_SPACE);
        navContent.add(HtmlTree.DIV(HtmlStyles.navMenuButton,
                        HtmlTree.BUTTON(HtmlIds.NAVBAR_TOGGLE_BUTTON)
                                .put(HtmlAttr.ARIA_CONTROLS, HtmlIds.NAVBAR_TOP.name())
                                .put(HtmlAttr.ARIA_EXPANDED, String.valueOf(false))
                                .put(HtmlAttr.ARIA_LABEL, toggleNavLinks)
                                .add(iconSpan)
                                .add(iconSpan)
                                .add(iconSpan)));
        Content aboutContent = userHeader;

        var navList = HtmlTree.UL(HtmlIds.NAVBAR_TOP_FIRSTROW, HtmlStyles.navList)
                .put(HtmlAttr.TITLE, rowListTitle);
        addMainNavLinks(navList);
        navContent.add(navList);
        if (pageTitle != null) {
            navContent.add(HtmlTree.DIV(HtmlStyles.pageTitle, pageTitle));
        }
        var aboutDiv = HtmlTree.DIV(HtmlStyles.aboutLanguage, aboutContent);
        navContent.add(aboutDiv);
        navigationBar.add(HtmlTree.DIV(HtmlStyles.topNav, navContent).setId(HtmlIds.NAVBAR_TOP));


        var subNavContent = HtmlTree.DIV(HtmlStyles.navContent);
        List<Content> subNavLinks = new ArrayList<>();
        switch (documentedPage) {
            case MODULE, PACKAGE, CLASS, USE, DOC_FILE, TREE -> {
                addBreadcrumbLinks(element, subNavLinks, true);
            }
        }
        // Add the breadcrumb navigation links if present.
        var breadcrumbNav = HtmlTree.OL(HtmlStyles.subNavList);
        breadcrumbNav.addAll(subNavLinks, HtmlTree::LI);
        subNavContent.addUnchecked(breadcrumbNav);

        if (options.createIndex() && documentedPage != PageMode.SEARCH) {
            addSearch(subNavContent);
        }
        navigationBar.add(HtmlTree.DIV(HtmlStyles.subNav, subNavContent));

        navigationBar.add(MarkerComments.END_OF_TOP_NAVBAR);

        return navigationBar;
    }
}
