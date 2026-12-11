/*
 * Copyright (c) 2003, 2025, Oracle and/or its affiliates. All rights reserved.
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
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.ContentBuilder;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlId;
import jdk.javadoc.internal.html.HtmlStyle;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Text;

/**
 * <p>An HTML container used to display summary tables for various kinds of elements
 * and other tabular data.
 * This class historically used to generate an HTML {@code <table>} element but has been
 * updated to render its content as a stream of {@code <div>} elements that rely on
 * <a href="https://www.w3.org/TR/css-grid-1/">CSS Grid Layout</a> for styling.
 * This provides for more flexible layout options, such as splitting up table rows on
 * small displays.
 *
 * <p>The table should be used in three phases:
 * <ol>
 * <li>Configuration: the overall characteristics of the table should be specified
 * <li>Population: the content for the cells in each row should be added
 * <li>Generation: the HTML content and any associated JavaScript can be accessed
 * </ol>
 *
 * Many methods return the current object, to facilitate fluent builder-style usage.
 *
 * A table may support filtered views, which can be selected by clicking on
 * one of a list of tabs above the table. If the table does not support filtered
 * views, the caption element is typically displayed as a single (inactive)
 * tab.   The filtered views use a {@link Predicate} to identify the
 * rows to be shown for each {@link #addTab(Content, Predicate) tab}. The
 * type parameter for the predicate is the type parameter {@code T} for the table.
 * The type parameter should be {@link Void} when the table is not configured
 * to use tabs.
 *
 * @param <T> the class or interface used to distinguish the rows to be displayed
 *            for each tab, or {@code Void} when a table does not contain tabs
 */
public class Table<T> extends Content {
    private final HtmlStyle tableStyle;
    private Content caption;
    private List<Tab<T>> tabs;
    private Set<Tab<T>> occurringTabs;
    private Map<Tab<T>, Integer> tabRowCounts;
    private Content defaultTab;
    private boolean renderTabs = true;
    private boolean tabsDetached;
    private Content detachedTabList;
    private TableHeader header;
    private List<HtmlStyle> columnStyles;
    private HtmlStyle gridStyle;
private final List<Content> bodyRows;
      /**
       * <p>Which tabs each row belongs to, as tab indexes comma separated, held
       * alongside {@link #bodyRows} rather than written onto the cells as they are
       * built. A row may belong to no visible tab at all - when every tab matches
       * every row they are all pruned, and the table renders statically - and an
       * attribute that nothing reads is not worth emitting on every cell.
       *
       * <p>{@code null} for a table that has no tabs.
       */
      private final List<String> rowTabs;
      private HtmlId id;
      /**
       * <p>The id of a details section whose entries are filtered along with this
       * table's rows, or {@code null} when the tabs control only the table.
       */
      private HtmlId detailsTarget;
      /** <p>Whether {@link #prepare()} has already run; it must not run twice. */
      private boolean prepared;

    /**
     * <p>A record containing the data for a table tab.
     */
    record Tab<T>(Content label, Predicate<T> predicate, int index) {}

    /**
     * <p>Creates a builder for an HTML element representing a table.
     *
     * @param tableStyle the style class for the top-level {@code <div>} element
     */
    public Table(HtmlStyle tableStyle) {
        this.tableStyle = tableStyle;
        bodyRows = new ArrayList<>();
        rowTabs = new ArrayList<>();
    }

    /**
     * <p>Sets the caption for the table.
     * This is ignored if the table is configured to provide tabs to select
     * different subsets of rows within the table.
     *
     * @param captionContent the caption
     * @return this object
     */
    public Table<T> setCaption(Content captionContent) {
        caption = getCaption(captionContent);
        return this;
    }

    /**
     * <p>Adds a tab to the table.
     * Tabs provide a way to display subsets of rows, as determined by a
     * predicate for the tab, and an item associated with each row.
     * Tabs will appear left-to-right in the order they are added.
     *
     * @param label     the tab label
     * @param predicate the predicate
     * @return this object
     */
    public Table<T> addTab(Content label, Predicate<T> predicate) {
        if (tabs == null) {
            tabs = new ArrayList<>();         // preserves order that tabs are added
            occurringTabs = new HashSet<>();  // order not significant
            tabRowCounts = new HashMap<>();   // rows matched, to spot non-partitioning tabs
        }
        // Use current size of tabs list as id so we have tab ids that are consistent
        // across tables with the same tabs but different content.
        tabs.add(new Tab<>(label, predicate, tabs.size() + 1));
        return this;
    }

    /**
     * <p>Sets the label for the default tab, which displays all the rows in the table.
     * This tab will appear first in the left-to-right list of displayed tabs.
     *
     * @param label the default tab label
     * @return this object
     */
    public Table<T> setDefaultTab(Content label) {
        defaultTab = label;
        return this;
    }

    /**
     * <p>Names a details section whose entries the table's tabs also filter.
     *
     * <p>A class page documents its members twice: briefly in a summary table
     * and in full in a details section below. When the summary offers tabs, a
     * tab that hides a member's row should hide its full documentation too, or
     * the page reads as two contradictory views of the same class. The section
     * is tagged so the script can find it from the tab buttons, and its entries
     * carry the same tab membership as their summary rows.
     *
     * @param detailsId the id of the details section, or {@code null} (the
     *                  default) when the tabs control only the table
     * @return this object
     */
    public Table<T> setDetailsTarget(HtmlId detailsId) {
        detailsTarget = detailsId;
        return this;
    }

    /**
     * <p>Returns which of this table's tabs an item belongs to, in the same form
     * the table writes onto its own rows, so a details entry can be tagged with
     * the membership of its summary row and filtered identically.
     *
     * <p>The answer is an empty string for an item that belongs to no tab: such
     * an entry is shown only in the default tab, which is what "Public" and
     * "Private" mean when a member is protected or package-private.
     *
     * @param item the item to classify
     * @return the tab indexes comma separated, or {@code null} when the table
     *         renders no tabs and nothing would read the answer
     */
    public String tabIndexesFor(T item) {
        if (tabs == null) {
            return null;
        }
        // The tabs may not have been pruned yet: a details writer asks while
        // the page is still being built, before the table is turned into markup.
        prepare();
        if (!rendersTabs()) {
            return null;
        }
        var indexes = new StringBuilder();
        for (var tab : tabs) {
            if (tab.predicate().test(item)) {
                indexes.append(indexes.isEmpty() ? "" : ",").append(tab.index());
            }
        }
        return indexes.toString();
    }

    /**
     * <p>Allows to set whether tabs should be rendered for this table. Some pages use their
     * own controls to select table categories, in which case the tabs are omitted.
     *
     * @param renderTabs true if table tabs should be rendered
     * @return this object
     */
    public Table<T> setRenderTabs(boolean renderTabs) {
        this.renderTabs = renderTabs;
        return this;
    }

    /**
     * <p>Removes the tab strip from the table and keeps it for {@link #tabList()}.
     *
     * <p>A tab strip is a row of buttons above the table, which suits a table that
     * is the whole point of the page but crowds a page whose table is one section
     * among several. A writer that has a sidebar can call this and place the strip
     * there instead, where it reads as a list of the table's categories.
     *
     * <p>The buttons keep their ids and their {@code show()} handlers, so they
     * still drive the table from wherever they are rendered. Only the buttons are
     * moved: the tab panel, and therefore the table and its rows, stays in the
     * main content.
     *
     * <p>Has no effect on a table that renders no tabs. Retrieve the strip with
     * {@link #tabList()}.
     *
     * @return this object
     */
    public Table<T> detachTabs() {
        this.tabsDetached = true;
        return this;
    }

    /**
     * <p>Returns the tab strip for a table whose tabs were {@link #detachTabs()
     * detached}, so a writer can render it somewhere other than above the table.
     *
     * <p>May be called before or after the table is written: the strip is built
     * on first use and reused, so the same {@code Content} object is returned each
     * time and its buttons keep the ids the table's script looks for.
     *
     * @return the detached tab strip, or {@code null} if the table renders no tabs
     * @throws IllegalStateException if {@link #detachTabs()} was not called
     */
    public Content tabList() {
        if (!tabsDetached) {
            throw new IllegalStateException("detachTabs() was not called");
        }
        return detachedTabList();
    }

    /**
     * <p>Sets the header for the table.
     *
     * <p>Notes:
     * <ul>
     * <li>The column styles are not currently applied to the header, but probably should, eventually
     * </ul>
     *
     * @param header the header
     * @return this object
     */
    public Table<T> setHeader(TableHeader header) {
        this.header = header;
        return this;
    }

    /**
     * <p>Sets the styles for be used for the cells in each row.
     *
     * <p>Note:
     * <ul>
     * <li>The column styles are not currently applied to the header, but probably should, eventually
     * </ul>
     *
     * @param styles the styles
     * @return this object
     */
    public Table<T> setColumnStyles(HtmlStyle... styles) {
        return setColumnStyles(Arrays.asList(styles));
    }

    /**
     * <p>Sets the styles for be used for the cells in each row.
     *
     * <p>Note:
     * <ul>
     * <li>The column styles are not currently applied to the header, but probably should, eventually
     * </ul>
     *
     * @param styles the styles
     * @return this object
     */
    public Table<T> setColumnStyles(List<HtmlStyle> styles) {
        columnStyles = styles;
        return this;
    }

    /**
     * <p>Returns the number of columns the table was given by
     * {@link #setColumnStyles(HtmlStyle...)}. Every row must supply exactly this
     * many cells, whether or not a cell has anything to show in it.
     *
     * @return the column count, 0 when no column styles were set
     */
    public int getColumnCount() {
        return columnStyles == null ? 0 : columnStyles.size();
    }

    /**
     * <p>
     * Sets the style for the table's grid which controls allocation of space among table columns.
     * The style should contain a {@code display: grid;} property and its number of columns must
     * match the number of column styles and content passed to other methods in this class.
     *
     * @param gridStyle the grid style
     * @return this object
     */
    public Table<T> setGridStyle(HtmlStyle gridStyle) {
        this.gridStyle = gridStyle;
        return this;
    }

    /**
     * <p>Sets the id attribute of the table.
     * This is required if the table has tabs, in which case a subsidiary id
     * will be generated for the tabpanel. This subsidiary id is required for
     * the ARIA support.
     *
     * @param id the id
     * @return this object
     */
    public Table<T> setId(HtmlId id) {
        this.id = id;
        return this;
    }

    /**
     * <p>Adds a row of data to the table.
     * Each item of content should be suitable for use as the content of a
     * {@code <th>} or {@code <td>} cell.
     * This method should not be used when the table has tabs: use a method
     * that takes an {@code Element} parameter instead.
     *
     * @param contents the contents for the row
     */
    public void addRow(Content... contents) {
        addRow(null, Arrays.asList(contents));
    }

    /**
     * <p>Adds a row of data to the table.
     * Each item of content should be suitable for use as the content of a
     * {@code <th>} or {@code <td> cell}.
     * This method should not be used when the table has tabs: use a method
     * that takes an {@code item} parameter instead.
     *
     * @param contents the contents for the row
     */
    public void addRow(List<Content> contents) {
        addRow(null, contents);
    }

    /**
     * <p>Adds a row of data to the table.
     * Each item of content should be suitable for use as the content of a
     * {@code <th>} or {@code <td>} cell.
     *
     * If tabs have been added to the table, the specified item will be used
     * to determine whether the row should be displayed when any particular tab
     * is selected, using the predicate specified when the tab was
     * {@link #addTab(Content, Predicate) added}.
     *
     * @param item the item
     * @param contents the contents for the row
     * @throws NullPointerException if tabs have previously been added to the table
     *      and {@code item} is null
     */
    public void addRow(T item, Content... contents) {
        addRow(item, Arrays.asList(contents));
    }

    /**
     * <p>Adds a row of data to the table.
     * Each item of content should be suitable for use as the content of a
     * {@code <div>} cell.
     *
     * If tabs have been added to the table, the specified item will be used
     * to determine whether the row should be displayed when any particular tab
     * is selected, using the predicate specified when the tab was
     * {@link #addTab(Content, Predicate) added}.
     *
     * @param item the item
     * @param contents the contents for the row
     * @throws NullPointerException if tabs have previously been added to the table
     *      and {@code item} is null
     */
    public void addRow(T item, List<Content> contents) {
        if (tabs != null && item == null) {
            throw new NullPointerException();
        }
        if (contents.size() != columnStyles.size()) {
            throw new IllegalArgumentException("row content size does not match number of columns");
        }

        Content row = new ContentBuilder();

        int rowIndex = bodyRows.size();
        HtmlStyle rowStyle = rowIndex % 2 == 0 ? HtmlStyles.rowEven : HtmlStyles.rowOdd;

        // Which tabs a row belongs to, as their indexes comma separated. A comma
        // rather than a space, because a space in an attribute value has to keep
        // the value quoted and that is most of the attribute's cost. This used
        // to be a class per tab on every cell of the row - "method-summary-table-tab2"
        // repeated on each of them - which the script matched with a document-wide
        // class selector. The names had to be unique per table, so they carried the
        // table id too, and on a page with many tables that was most of the class
        // attribute in the document. One short attribute says the same thing.
        String tabIndexes = null;
        if (tabs != null) {
            var indexes = new StringBuilder();
            for (var tab : tabs) {
                if (tab.predicate().test(item)) {
                    occurringTabs.add(tab);
                    tabRowCounts.merge(tab, 1, Integer::sum);
                    indexes.append(indexes.length() == 0 ? "" : ",").append(tab.index());
                }
            }
            tabIndexes = indexes.toString();
        }
        int colIndex = 0;
        for (Content c : contents) {
            HtmlStyle cellStyle = columnStyles.get(colIndex);
            // Always add content to make sure the cell isn't dropped
            var cell = HtmlTree.DIV(cellStyle).addUnchecked(c.isEmpty() ? Text.EMPTY : c);
            cell.addStyle(rowStyle);
            row.add(cell);
            colIndex++;
        }
        bodyRows.add(row);
        rowTabs.add(tabIndexes);
    }

    /**
     * <p>Returns whether the table is empty.
     * The table is empty if it has no (body) rows.
     *
     * @return true if the table has no rows
     */
    @Override
    public boolean isEmpty() {
        return bodyRows.isEmpty();
    }

    @Override
    public boolean write(Writer out, String newline, boolean atNewline) throws IOException {
        return toContent().write(out, newline, atNewline);
    }

    /**
     * <p>Returns the HTML for the table.
     *
     * @return the HTML
     */
    private Content toContent() {
        Content main;
        if (id != null) {
            main = HtmlTree.DIV(id);
        } else {
            main = new ContentBuilder();
        }
        prepare();

        var table = HtmlTree.DIV(tableStyle).addStyle(gridStyle);
        if (!rendersTabs()) {
            // Render table with static content. Note that a single-tab table is only static
            // if it is controlled by local tabs. In a multi-table summary page, it still
            // must be able to show/hide its content depending on page-level controls.
            if (caption != null) {
                main.add(caption);
            } else if (tabs != null) {
                main.add(getCaption(occurringTabs.isEmpty()
                    ? defaultTab
                    : occurringTabs.iterator().next().label()));
            }
            table.add(getTableBody());
            main.add(table);
        } else {
            if (id == null) {
                throw new IllegalStateException("no id set for table");
            }
            HtmlId defaultTabId = HtmlIds.forTab(id, 0);
            Content tablist = tabsDetached ? detachedTabList() : buildTabList();
            var tabpanel = HtmlTree.DIV(HtmlIds.forTabPanel(id))
                    .put(HtmlAttr.ROLE, "tabpanel")
                    .put(HtmlAttr.ARIA_LABELLEDBY, defaultTabId.name());
            table.add(getTableBody());
            tabpanel.add(table);
            if (!tabsDetached) {
                main.add(tablist);
            }
            main.add(tabpanel);
        }
        return main;
    }

    /**
     * <p>Runs the checks that decide what the table renders, before any of it is
     * turned into markup. Separate from {@link #toContent()} so that a caller
     * which needs the tab strip first, to put it in a sidebar, can ask for it
     * before the table itself is written.
     */
    private void prepare() {
        if (prepared) {
            return;
        }
        prepared = true;
        pruneIndistinguishableTabs();
        // If no grid style is set use on of the default styles
        if (gridStyle == null) {
            gridStyle = switch (columnStyles.size()) {
                case 2 -> HtmlStyles.sum2;
                case 3 -> HtmlStyles.sum3;
                case 4 -> HtmlStyles.sum4;
                default -> throw new IllegalStateException();
            };
        }
    }

    /**
     * <p>Builds the row of buttons that selects which rows the table shows.
     *
     * @return the tab strip, or {@code null} if this table renders no tabs
     */
    private Content buildTabList() {
        if (rendersTabs()) {
            if (id == null) {
                throw new IllegalStateException("no id set for table");
            }
            var tablist = HtmlTree.DIV(HtmlStyles.tableTabs);
            HtmlId defaultTabId = HtmlIds.forTab(id, 0);
            if (renderTabs) {
                tablist.put(HtmlAttr.ROLE, "tablist")
                       .put(HtmlAttr.ARIA_ORIENTATION, "horizontal");
                tablist.add(createTab(defaultTabId, HtmlStyles.activeTableTab, true, defaultTab, 0));
                for (var tab : tabs) {
                    if (occurringTabs.contains(tab)) {
                        tablist.add(createTab(HtmlIds.forTab(id, tab.index()), HtmlStyles.tableTab, false,
                                tab.label(), tab.index()));
                    }
                }
            } else {
                tablist.add(getCaption(defaultTab));
            }
            return tablist;
        }
        return null;
    }

    /**
     * <p>{@return the tab strip of a detached table, for a writer to render elsewhere}
     */
    private Content detachedTabList() {
        if (detachedTabList == null) {
            prepare();
            detachedTabList = buildTabList();
        }
        return detachedTabList;
    }

    /**
     * <p>Removes any tab whose predicate selects every row of the table.
     * Such a tab displays exactly the rows that the default tab displays, so
     * selecting it has no effect and its button is misleading. A class whose
     * methods are all static, for example, offers "Static Methods" and "Concrete
     * Methods" tabs that both repeat "All Methods". A tab that splits the rows
     * is unaffected and is still rendered.
     */
    private void pruneIndistinguishableTabs() {
        if (tabs == null || bodyRows.isEmpty()) {
            return;
        }
        int rows = bodyRows.size();
        occurringTabs.removeIf(tab -> tabRowCounts.getOrDefault(tab, 0) == rows);
    }

private HtmlTree createTab(HtmlId tabId, HtmlStyle style, boolean defaultTab, Content tabLabel, int tabIndex) {
          // The arguments the handler used to carry inline are data attributes
          // instead: "onclick=show('t','t',2)" in the markup made every tab on the
          // page a script expression that could not be reasoned about, read, or
          // overridden without executing it. The script finds these by data
          // attribute and reads what it needs from the element.
          var tab = HtmlTree.BUTTON(tabId)
                  .put(HtmlAttr.ROLE, "tab")
                  .put(HtmlAttr.ARIA_SELECTED, defaultTab ? "true" : "false")
                  .put(HtmlAttr.ARIA_CONTROLS, HtmlIds.forTabPanel(id).name())
                  .put(HtmlAttr.TABINDEX, defaultTab ? "0" : "-1")
                  .put(HtmlAttr.DATA_TABLE, id.name())
                  .put(HtmlAttr.DATA_SELECTS, (defaultTab ? id : tabId).name())
                  .put(HtmlAttr.DATA_TAB_SEL, String.valueOf(tabIndex))
                  .put(HtmlAttr.DATA_COLS, String.valueOf(columnStyles.size()))
                  .setStyle(style);
          // Name the details section these tabs also filter, so the script can
          // hide a member's full documentation along with its summary row, and
          // so a deep link can find the table that owns a hidden entry.
          if (detailsTarget != null) {
              tab.put(HtmlAttr.DATA_DETAILS, detailsTarget.name());
          }
          tab.add(tabLabel);
          return tab;
      }

private Content getTableBody() {
          // The tab membership goes on the cells here rather than as they were
          // built, because whether it is needed is not known until the tabs have
          // been pruned and the table has chosen a layout.
          if (rendersTabs()) {
              for (int i = 0; i < bodyRows.size(); i++) {
                  String tabIndexes = rowTabs.get(i);
                  // A row matching no tab still gets the (empty) attribute:
                  // "Public" and "Private" are honest labels, so a protected or
                  // package-private row belongs to neither and shows only in
                  // the default tab. Only a table with no tabs at all (null)
                  // has nothing to say.
                  if (tabIndexes == null) {
                      continue;
                  }
                  var row = (ContentBuilder) bodyRows.get(i);
                  for (Content child : row.getContents()) {
                      if (child instanceof HtmlTree cell) {
                          cell.put(HtmlAttr.DATA_TAB, tabIndexes);
                      }
                  }
              }
          }
          ContentBuilder tableContent = new ContentBuilder();
          if (header != null) {
              tableContent.add(header);
          }
          bodyRows.forEach(tableContent::add);
          return tableContent;
      }

      /**
       * <p>{@return whether this table renders a tab strip and filters its rows by tab}
       */
      private boolean rendersTabs() {
          return !(tabs == null || (occurringTabs.size() <= 1 && renderTabs));
      }

    private HtmlTree getCaption(Content title) {
        return HtmlTree.DIV(HtmlStyles.caption,
                HtmlTree.SPAN(title).addStyle(HtmlStyles.captionTab));
    }
}
