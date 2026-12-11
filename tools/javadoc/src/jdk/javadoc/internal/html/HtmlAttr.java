/*
 * Copyright (c) 2010, 2025, Oracle and/or its affiliates. All rights reserved.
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

package jdk.javadoc.internal.html;

import java.util.HashMap;
import java.util.Map;
import java.util.Locale;


/**
 * <p>An abstraction for the type-safe representation and use of HTML attributes.
 *
 * @apiNote
 * Attributes are used when performing simple validity checks on HTML in
 * documentation comments, and when generating HTML for output.
 *
 * @see HtmlTree#put(HtmlAttr, String)
 */
public enum HtmlAttr {
    ABBR,
    ACCESSKEY(true),
    ALIGN,
    ALINK,
    ALT,
    ARIA_ACTIVEDESCENDANT(true),
    ARIA_CONTROLS(true),
    ARIA_DESCRIBEDBY(true),
    ARIA_EXPANDED(true),
    ARIA_LABEL(true),
    ARIA_LABELLEDBY(true),
    ARIA_LEVEL(true),
    ARIA_MULTISELECTABLE(true),
    ARIA_ORIENTATION(true),
    ARIA_OWNS(true),
      ARIA_PRESSED(true),
    ARIA_POSINSET(true),
    ARIA_READONLY(true),
    ARIA_REQUIRED(true),
    ARIA_SELECTED(true),
    ARIA_SETSIZE(true),
    ARIA_SORT(true),
    AS,
    AUTOCAPITALIZE(true),
    AUTOCOMPLETE,
    AUTOFOCUS(true),
    AXIS,
    BACKGROUND,
    BGCOLOR,
    BORDER,
    CELLPADDING,
    CELLSPACING,
    CHAR,
    CHAROFF,
    CHARSET,
    CHECKED,
    CITE,
    CLASS(true),
    CLEAR,
    COLOR,
    COLS,
    COLSPAN,
    COMPACT,
    CONTENT,
    CONTENTEDITABLE(true),
    COORDS,
    CROSSORIGIN,
    DATA_COLS, // custom HTML5 data attribute: how many columns a table row is built from
    DATA_COPIED, // custom HTML5 data attribute
    DATA_COPY, // custom HTML5 data attribute: marks a button that copies its snippet
    DATA_CURRENT, // custom HTML5 data attribute: the tree node this page documents
    DATA_DETAILS, // custom HTML5 data attribute: the details section a table tab also filters
    DATA_ROOT, // custom HTML5 data attribute: the path from this page back to the documentation root
    DATA_SELECTS, // custom HTML5 data attribute: the row group a control selects
    DATA_SOURCE_END, // custom HTML5 data attribute: the last line of a member's source
    DATA_SOURCE_START, // custom HTML5 data attribute: the first line of a member's source
    DATA_TAB, // custom HTML5 data attribute: which tabs a table cell belongs to
    DATA_TABLE, // custom HTML5 data attribute: the table a control acts on
    DATA_TAB_SEL, // custom HTML5 data attribute: which tab a control selects
    DATA_TREE, // custom HTML5 data attribute: where the tree index lives
    DATA_VIEW, // custom HTML5 data attribute: which sidebar panel a button shows
    DATETIME,
    DEFER, // boolean attribute: run a classic script after parsing, before DOMContentLoaded
    DIR(true),
    DISABLED,
    DRAGGABLE(true),
    ENTERKEYHINT(true),
    FACE,
    FOR,
    FORM,
    FRAME,
    FRAMEBORDER,
    HEADERS,
    HEIGHT,
    HIDDEN(true),
    HREF,
    HSPACE,
    HTTP_EQUIV,
    ID(true),
    INERT(true),
    INPUTMODE(true),
    IS(true),
    ITEMID(true),
    ITEMPROP(true),
    ITEMREF(true),
    ITEMSCOPE(true),
    ITEMTYPE(true),
    LABEL,
    LANG(true),
    LINK,
    LONGDESC,
    MARGINHEIGHT,
    MARGINWIDTH,
    MEDIA,
    NAME,
    NONCE(true),
    NOSHADE,
    NOWRAP,
    ONLOAD,
    PLACEHOLDER,
    POPOVER(true),
    PROFILE,
    REL,
    REV,
    REVERSED,
    ROLE(true),
    ROWS,
    ROWSPAN,
    RULES,
    SCHEME,
    SCOPE,
    SCROLLING,
    SELECTED,
    SHAPE,
    SIZE,
    SPACE,
    SPELLCHECK(true),
    SRC,
    START,
    STYLE(true),
    SUMMARY,
    TABINDEX(true),
    TARGET,
    TEXT,
    TITLE(true),
    TRANSLATE(true),
    TYPE,
    VALIGN,
    VALUE,
    VERSION,
    VLINK,
    VSPACE,
    WIDTH,
    WRITINGSUGGESTIONS(true);

    /**
     * <p>The "external" name of this attribute.
     */
    private final String name;

    /**
     * <p>Whether this is a global attribute, that can be used with all HTML tags.
     */
    private final boolean isGlobal;

    /**
     * <p>An abstraction for the type-safe representation and use of ARIA roles.
     *
     * @see HtmlTree#setRole(Role)
     */
    public enum Role {

        BANNER,
        CONTENTINFO,
        MAIN,
        NAVIGATION,
        REGION;

        private final String role;

        Role() {
            role = name().toLowerCase(Locale.ROOT);
        }

        public String toString() {
            return role;
        }
    }

    /**
     * <p>An abstraction for the type-safe representation and use of "input" types.
     *
     * @see HtmlTree#INPUT(InputType, HtmlId)
     * @see HtmlTree#INPUT(InputType, HtmlStyle)
     */
    public enum InputType {

        CHECKBOX,
        RADIO,
        RESET,
        TEXT;

        private final String type;

        InputType() {
            type = name().toLowerCase(Locale.ROOT);
        }

        public String toString() {
            return type;
        }
    }

    /**
     * <p>An abstraction for the kind of an attribute in the context of an HTML tag.
     *
     * @see HtmlTag#attrs(AttrKind,HtmlAttr...)
     */
    public enum AttrKind {
        OK,
        INVALID,
        OBSOLETE,
        HTML4
    }

    HtmlAttr() {
        this(false);
    }

    HtmlAttr(boolean flag) {
        name = name().toLowerCase(Locale.ROOT).replace("_", "-");
        isGlobal = flag;
    }

    /**
     * <p>{@return the "external" name of this attribute}
     * The external name is the name of the enum member in lower case with {@code _} replaced by {@code -}.
     */
    public String getName() {
        return name;
    }

    /**
     * <p>{@return whether this attribute is a global attribute, that may appear on all tags}
     */
    public boolean isGlobal() {
        return isGlobal;
    }

    public String toString() {
        return name;
    }

    private static final Map<String, HtmlAttr> index = new HashMap<>();
    static {
        for (HtmlAttr t : values()) {
            index.put(t.getName(), t);
        }
    }

    /**
     * <p>
     * {@return the attribute with the given name, or {@code null} if there is no known attribute}
     *
     * @param name the name
     */
    public static HtmlAttr of(CharSequence name) {
        return index.get(name.toString().toLowerCase(Locale.ROOT));
    }
}
