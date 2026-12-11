/*
 * Copyright (c) 2010, 2026, Oracle and/or its affiliates. All rights reserved.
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

import jdk.javadoc.internal.html.HtmlStyle;

/**
 * Enum representing HTML styles, with associated entries in the stylesheet files.
 *
 * @apiNote
 * Despite the name, the members of this enum provide values for the HTML {@code class} attribute,
 * and <strong>not</strong> the HTML {@code style} attribute.
 * This is to avoid confusion with the widespread use of the word "class" in the Java ecosystem,
 * and the potential for clashes with methods called {@code setClass} instead of {@code setStyle}.
 *
 * @apiNote
 * The description of some members refer to "elements".
 * This typically refers to "HTML elements", but may in some cases refer to
 * or {@link javax.lang.model.element.Element "language model elements"}.
 * The usage is made explicit when it is not clear from the surrounding context.
 *
 * @apiNote
 * The stylized use of {@code editor-fold} comments and line comments (beginning {@code //})
 * is to support extracting details of declarations with external tools.  Edit with care!
 *
 * @see <a href="https://html.spec.whatwg.org/#classes">WhatWG: {@code class} attribute</a>
 */
public enum HtmlStyles implements HtmlStyle {

    //<editor-fold desc="navigation bar">
    //
    // The following constants are used for the main navigation bar that appears in the
    // {@code header} element on each page, as well as the side navigation bar that displays
    // the table of contents on some pages.

    /**
     * The class for the link representing the current element in breadcrumb navigation and table of contents.
     */
    currentSel,

    /**
     * The class for the overall {@code div} element containing the {@code header} element for the page.
     */
    topNav,

    /**
     * The class for the {@code div} element holding the page title within the top
     * navigation bar, as the built-in I2P javadoc presented it.
     */
    pageTitle,

    /** The class for the draggable divider between the sidebar and the text. */
    navResize,

    /** The class for the container the type tree is rendered into. */
    typeTree,

    /** The class for the list of type tree nodes. */
    treeList,

    /**
     * The class for the element containing the information (such as the product name and version)
     * provided by the {@code -header} or {@code -footer} command line option.
     */
    aboutLanguage,

    /**
     * The class for the {@code div} element containing the sidebar and main content.
     */
    mainGrid,

    /**
     * The class for the highlighted item in the list of navigation links, indicating
     * the current page.
     */
    // The etymology of the name is a mystery.
    selected,

    /**
     * The class for the navigation bar toggle button for smaller displays.
     */
    nbIcon,

    /**
     * The class for the {@code div} element containing navigation elements.
     */
    navContent,

    /**
     * The class for the {@code div} element containing the button to show or hide the menu.
     */
    navMenuButton,

    /**
     * The class for the primary list of navigation links.
     */
    navList,

    /**
     * The class for the {@code div} element containing the "Search" control.
     */
    navListSearch,

    /**
     * The class for the list item holding the theme toggle button, so it can be
     * styled apart from the navigation links it sits beside.
     */
    themeSwitch,

    /**
     * The class for a {@code div} element containing a list of subsidiary navigation links.
     */
    subNav,

    /**
     * The class for the list of subsidiary navigation links.
     */
    subNavList,

    /**
     * The class for a {@code nav} element containing a table of contents.
     */
    toc,

    //</editor-fold>

    //<editor-fold desc="header (title block)">
    //
    // The following constants are used for the main "header" ("heading") that
    // provides the title for the page. This should not be confused with the
    // {@code header} element that contains the top navigation bar.

    /**
     * The class for the element containing the label and name for
     * the main title on a page for the declaration of a package or type.
     */
    title,

    //</editor-fold>

    //<editor-fold desc="summaries">
    //
    // The following constants are used for the HTML elements that provide
    // summary information, either of the program elements enclosed
    // by some program element, or in pages providing aggregate information
    // about similar program elements.
    // As a general rule, summaries are typically displayed as tables,
    // with rows containing the name or signature of an element, and the
    // first sentence of the description of that element. The name or signature
    // is typically linked to a corresponding "Details" section.
    //
    // Note: the "Summary" information on a module declaration page for
    // "Services" would be better characterized as "Details" information,
    // since it contains the full text of the descriptions in the
    // @provides and @uses tags, and not just the first sentence.

    /**
     * The class for the overall {@code section} element containing all the
     * different kinds of summary for the parts of the program element
     * declared on this page.
     */
    summary,

    /**
     * The class for the {@code list} element of all the different kinds of
     * summary for the parts of the program element declared on this page.
     */
    summaryList,

    /**
     * The class for the {@code section} element containing a summary of
     * the constructors for a type.
     */
    constructorSummary,

    /**
     * The class for a {@code section} element containing a summary of
     * the fields of a type.
     */
    fieldSummary,

    /**
     * The class for a {@code section} element containing the members
     * of a given kind for a type.
     */
    memberSummary,

    /**
     * The class for the {@code section} element containing a summary of
     * the methods of a type.
     */
    methodSummary,

    /**
     * The class for the {@code section} element containing a summary of
     * the nested classes of a type.
     */
    nestedClassSummary,

    /**
     * The class for the {@code section} element containing a summary of
     * the properties for a type.
     */
    propertySummary,

    /**
     * The class for a {@code section} element on the "Constants Field Values" page,
     * <i>and</i>
     * the class for the {@code section} element for the enum constants of an enum class.
     */
    constantsSummary,

    /**
     * The class for a {@code ul} element in various summary pages containing links to the
     * contents of the page.
     */
    contentsList,

    //</editor-fold>

    //<editor-fold desc="details">
    //
    // The following constants are used for the details of the enclosed
    // (program) elements of an enclosing element, such as a module,
    // package or type declaration.

    /**
     * The class for the overall {@code section} element for all the details
     * about enclosed program elements.
     */
    details,

    /**
     * The class for the list of sublists containing the details for
     * the different kinds of program elements.
     */
    detailsList,

    /**
     * The class for the {@code section} element containing the details
     * for a single enclosed element.
     */
    detail,

    /**
     * The class for the list containing the details for the members
     * of a given element kind.
     */
    memberList,

    /**
     * The class for the {@code section} containing the list of details for
     * all the constructors declared in a type element.
     */
    constructorDetails,

    /**
     * The class for the {@code section} containing the list of details for
     * all the enum constants declared in a enum element.
     */
    constantDetails,

    /**
     * The class for the {@code section} containing the list of details for
     * all the fields declared in a type element.
     */
    fieldDetails,

    /**
     * The class for the {@code section} containing the list of details for
     * all the members declared in a annotation type element.
     */
    memberDetails,

    /**
     * The class for the {@code section} containing the list of details for
     * all the methods declared in a type element.
     */
    methodDetails,

    /**
     * The class for the {@code section} containing the list of details for
     * all the properties declared in a JavaFX type element.
     */
    propertyDetails,

    /**
     * The class for a {@code section} element containing details of the
     * serialized form of an element, on the "Serialized Form" page.
     */
    serializedClassDetails,

    //</editor-fold>

    //<editor-fold desc="additional details">
    //
    // The following constants are used for the additional information that may be provided
    // for a declaration, such as whether it is deprecated or is a "preview" feature.

    /**
     * The class for the "Deprecated" label in a block describing the "deprecated" status
     * of a declaration.
     */
    deprecatedLabel,

    /**
     * The class for a block describing the "deprecated" status of a declaration.
     */
    deprecationBlock,

    /**
     * The class for the details in a block describing the "deprecated" status of a declaration.
     */
    deprecationComment,

    /**
     * The class for a label indicating the element from which a description has been copied.
     */
    fromType,

    /**
     * The class for a note providing information about the permitted subtypes of a
     * sealed class.
     */
    permitsNote,

    /**
     * The class for a block describing the "preview" status of a declaration.
     */
    previewBlock,

    /**
     * The class for the details in a block describing the "preview" status of a declaration.
     */
    previewComment,

    /**
     * The class for the "Preview" label in a block describing the "preview" status
     * of a declaration.
     */
    previewLabel,

    /**
     * The class for a block describing the "restricted" status of a declaration.
     */
    restrictedBlock,

    /**
     * The class for the details in a block describing the "restricted" status of a declaration.
     */
    restrictedComment,

    /**
     * The class for the "Restricted" label in a block describing the "restricted" status
     * of a declaration.
     */
    restrictedLabel,

    /**
     * The class for a list containing the tags of an element.
     */
    tagList,

    /**
     * The class for a list containing the tags of an element
     * when some tags have longer labels or contain commas.
     */
    tagListLong,

    //</editor-fold>

    //<editor-fold desc="tables">
    //
    // The following constants are used for "summary" and "details" tables.
    // Most tables are summary tables, meaning that, in part, they provide links to details elsewhere.
    // A module page has details tables containing the details of the directives.

    /**
     * The class of a {@code div} element whose content should be rendered as a table
     * with two columns.
     */
    sum2,

    /**
     * The class of a {@code div} element whose content should be rendered as a table
     * with three columns.
     */
    sum3,

    /**
     * The class of a {@code div} element whose content should be rendered as a table
     * with four columns.
     */
    sum4,

    /**
     * The class of a {@code div} element used to present a summary of the enclosed
     * elements of a program element.  A {@code sumTable} typically references
     * items in a corresponding {@link #detailsList}.
     */
    sumTable,

    /**
     * The class of the "tab" that indicates the currently displayed contents of a table.
     * This is used when the table provides filtered views.
     */
    activeTableTab,

    /**
     * The class for the caption of a table. The caption is displayed as a single
     * inactive tab above the table.
     */
    caption,

    /**
     * The class for the tab-shaped {@code span} inside a table caption. It is
     * coloured to match the thick border drawn around the table.
     */
    captionTab,

    /**
     * The class of an element that is part of a table header.
     */
    tableHeader("th"),

    /**
     * The class of a "tab" that indicates an alternate view of the contents of a table.
     * This is used when the table provides filtered views.
     */
    tableTab,

    /**
     * The class of the {@code div} element that contains the tabs used to select
     * the contents of the associated table to be displayed.
     */
    tableTabs,

    /**
     * The class of the cells in a table column used to display the name
     * of a constructor.
     */
    colConstructorName,

    /**
     * The class of the first column of cells in a table.
     * This is typically the "type and modifiers" column, where the type is
     * the type of a field or the return type of a method.
     */
    colFirst,

    /**
     * The class of the last column of cells in a table.
     * This is typically the "description" column, where the description is
     * the first sentence of the elements documentation comment.
     */
    colLast,

    /**
     * The class of the cells in a table column used to display additional
     * information without any particular style.
     */
    colPlain,

    /**
     * The class of the second column of cells in a table.
     * This is typically the column that defines the name of a field or the
     * name and parameters of a method.
     */
    colSecond,

    /**
     * A class used to provide the background for the rows of a table,
     * to provide a "striped" effect. This class and {@link #oddRowColor}
     * are used on alternating rows.
     * The classes are applied dynamically when table "tabs" are used
     * to filter the set of rows to be displayed
     */
    rowEven,

    /**
     * A class used to provide the background for the rows of a table,
     * to provide a "striped" effect. This class and {@link #evenRowColor}
     * are used on alternating rows.
     * The classes are applied dynamically when table "tabs" are used
     * to filter the set of rows to be displayed
     */
    rowOdd,
    //</editor-fold>

    //<editor-fold desc="documentation comments">
    //
    // The following constants are used for the components used to present the content
    // generated from documentation comments.

    /**
     * The class of the element used to present the documentation comment for a type element.
     * The content of the block tags will be in a nested element with class {@link #notes}.
     */
    classDescription,

    /**
     * The class of the element used to present the documentation comment for package element.
     * The content of the block tags will be in a nested element with class {@link #notes}.
     */
    packageDescription,

    /**
     * The class of the {@code dl} element used to present the block tags in the documentation
     * comment for a package, type or member element.
     * Additional (derived) information, such as implementation or inheritance details, may
     * also appear in this element.
     */
    notes,
    //</editor-fold>

    //<editor-fold desc="signatures">
    //
    // The following constants are used for the components of a signature of an element

    /**
     * The class of an element containing a package signature.
     */
    packageSignature,

    /**
     * The class of a {@code span} element containing the type name in a
     * type signature.
     */
    typeNameLabel,

    /**
     * The class of an element containing a type signature.
     */
    typeSignature,

    /**
     * The class of an element containing a member signature.
     * The signature will contain a member name and, depending on the kind of element,
     * any of the following:
     * annotations, type parameters, modifiers, return type, parameters, and exceptions.
     */
    memSig,

    /**
     * The class of a {@code span} element containing any annotations in the signature of an element.
     */
    annotations,

    /**
     * The class of a {@code span} element containing any exceptions in a signature of an executable element.
     */
    exceptions,

    /**
     * The class of a {@code span} element containing the {@code extends} or {@code implements} section
     * in a signature of a type element.
     */
    extendsImplements,

    /**
     * The class of a {@code span} containing the element name in the element's signature.
     */
    elementName,

    /**
     * The class of a {@code span} containing any modifiers in the signature of an element.
     */
    modifiers,

    /**
     * The class of a {@code span} containing any parameters in the signature of an executable element.
     */
    parameters,

    /**
     * The class of a {@code span} containing the {@code permits} section of a sealed class element.
     */
    permits,

    /**
     * The class used for a {@code sup} element marking an element as preview feature.
     */
    previewMark,

    /**
     * The class used for a {@code sup} element marking a method as restricted.
     */
    restrictedMark,

    /**
     * The class of a {@code span} containing the return type in the signature of a method element.
     */
    returnType,

    /**
     * The class of a {@code span} containing type parameters in the signature of an element,
     * used when the type parameters should reasonably be displayed inline.
     */
    typeParameters,

    //</editor-fold>

    //<editor-fold desc="search index and results">
    //
    // The following constants are used for items in the static and interactive search indexes.

    /**
     * The class for a {@code div} element in the search widget containing the search form inputs.
     */
    searchForm,

    /**
     * The class for an element that only works with script. A {@code <noscript>}
     * style in the page head hides every element carrying it when script is
     * disabled, so a control that cannot function is removed rather than left
     * greyed and unusable.
     */
    script,

    /**
     * The class for a {@code div} element in the search widget containing search-related links.
     */
    searchLinks,

    /**
     * The class for a custom searchable item,
     * such as defined with an {@code @index} tag.
     */
    searchTagResult,

    //</editor-fold>

    //<editor-fold desc="miscellaneous">
    //
    // The following constants are used in various places across a variety of pages.

    /**
     * The class of a {@code div} element containing part of a documentation comment.
     */
    block,

    /**
     * The class of a {@code ul} element containing parts of documentation comments.
     */
    blockList,

    /**
     * The class of a {@code ul} element in the hierarchical tree view.
     */
    circle,

    /**
     * The class of a {@code ul} element listing classes in the uses page.
     */
    classUses,

    /**
     * The class of an {@code a} element for a link with an external target.
     */
    extLink,

    /**
     * The class of a {@code section} element containing a hierarchical
     * tree view.
     */
    hierarchy,

    /**
     * The class of a {@code ul} element with horizontal (inline) display style.
     */
    horizontal,

    /**
     * The class of a {@code div} element that allows its horizontal overflow to be scrolled.
     */
    scrollX,

    /**
     * The class of a {@code div} element containing the inheritance tree of
     * a class page.
     */
    inheritance,

    /**
     * The class of a {@code div} element containing a summary of inherited
     * members in the class page.
     */
    inheritedList,

    /**
     * The class of an element that acts as a notification for an invalid tag
     * or other invalid items.
     */
    invalidTag,

    /**
     * The class of a {@code p} element containing legal copy in the page footer.
     */
    legalCopy,

    /**
     * The class of an {@code a} element for a link in member summary lists.
     */
    memLink,

    /**
     * The class of a {@code dl} element containing serial UID information in
     * the serialized form page.
     */
    nameValue,

    /**
     * The class of a heading that names a package, so it can be styled apart
     * from other headings, for example with a package icon.
     */
    packageHeading("package"),

    /**
     * The class of a {@code span} element containing the package hierarchy
     * label in the tree page.
     */
    packageHierarchyLabel,

    /**
     * The class of a {@code li} element containing a content section of
     * the package uses page.
     */
    packageUses,

    /**
     * The class of a {@code section} element for a package in the serialized
     * form page.
     */
    serializedPackageContainer,

    /**
     * The class of a {@code div} element containing source code in the
     * source page.
     */
    sourceContainer,

    /**
     * The class of a {@code details} element holding a class page's own source,
     * collapsed until the reader opens it. Emitted only when the build embeds
     * source.
     */
    sourceDetails,

    /**
     * The braces badge on a breadcrumb crumb, linking to the source of that class
     * at the line it is declared on. Emitted only when the build embeds source, so
     * a build without it has no element for the rule to match.
     */
    sourceLink,

    /**
     * The class of a {@code span} element containing a line number in the
     * source page.
     */
    sourceLineNo,

    /**
     * The control on a member's signature that reveals that member's source in
     * place. Emitted only when the build embeds source.
     */
    sourceToggle,

    /**
     * The class of a {@code section} element holding a class page's own source.
     * Emitted only when the build embeds source.
     */
    sourceView,

    /**
     * The class of an {@code a} element for a link to a class or interface.
     */
    typeNameLink;

    //</editor-fold>

    private final String cssName;

HtmlStyles() {
            cssName = toString();
        }

    HtmlStyles(String cssName) {
        this.cssName = cssName;
    }

    /**
     * Returns the CSS class name associated with this style.
     * @return the CSS class name
     */
    public String cssName() {
        return cssName;
    }
}
