/**
 * @module table-tabs
 * @description Switching between the categories of a summary table.
 *
 * A summary table (the members of a class, the entries of an index) is split into
 * categories - all, instance, static, and so on - presented as a strip of tabs
 * above it and, on the index pages, as a set of check boxes. The cells of the
 * table say which categories they belong to in a single data attribute rather than
 * a class per category, so a cell is found from the panel that holds it and shown
 * or hidden as a whole. Row banding is re-applied as rows are revealed so the
 * stripes stay continuous instead of leaving a gap where a hidden row was.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/** Class for a row in the lighter half of the banding. */
const ODD_ROW = "rowOdd";
/** Class for a row in the darker half of the banding. */
const EVEN_ROW = "rowEven";
/** Class for a tab that is not selected. */
const TABLE_TAB = "tableTab";
/** Class for the tab that is selected. */
const ACTIVE_TABLE_TAB = "activeTableTab";

/**
 * Switches an element between two style classes depending on a condition.
 * @param {DOMTokenList} classList the classes to change.
 * @param {boolean} condition when true apply trueStyle and drop falseStyle, else
 *   the reverse.
 * @param {string} trueStyle the class for the true case.
 * @param {string} falseStyle the class for the false case.
 * @returns {void}
 */
export function toggleStyle(classList, condition, trueStyle, falseStyle) {
  classList.toggle(falseStyle, !condition);
  classList.toggle(trueStyle, condition);
}

/**
 * Bands one visible cell with the row stripe for its position. Cells are in
 * row-major order, `columns` to a row, so counting cells counts rows a whole row
 * at a time and the stripes stay continuous across any hidden rows.
 * @param {HTMLElement} cell the cell to stripe.
 * @param {number} visible the number of cells already shown in this panel.
 * @param {number} columns the number of table columns.
 * @returns {void}
 */
function bandRow(cell, visible, columns) {
  toggleStyle(cell.classList, visible % (columns * 2) < columns, EVEN_ROW, ODD_ROW);
}

/**
 * Shows or hides one category across every table on the page, driven from a check
 * box in the filter strip.
 *
 * This is driven from the tables rather than from their tab strips: the index page
 * moves its strip into the sidebar, so a strip is not necessarily beside the table
 * it controls, and asking each strip for its parent relied on where the strip
 * happened to be.
 * @param {HTMLInputElement} checkbox the check box that changed.
 * @param {string} selected the category the check box controls, or "all" to toggle
 *   every check box, or "other" for the catch-all category.
 * @param {number} columns the number of table columns, used to band rows a whole
 *   row at a time.
 * @returns {void}
 */
export function toggleGlobal(checkbox, selected, columns) {
  const display = checkbox.checked ? "" : "none";
  const selectOther = selected === "other";
  const selectAll = selected === "all";
  if (selectAll) {
    document.querySelectorAll('.checkboxes input[type="checkbox"]').forEach((c) => {
      c.checked = checkbox.checked;
    });
  }
  document.querySelectorAll('[id$=".tabpanel"]').forEach((panel) => {
    let visible = 0;
    panel.querySelectorAll("[data-tab]").forEach((elem) => {
      const inTab = elem.dataset.tab.split(",").includes(selected);
      const wanted = selectAll || (selectOther ? !inTab : inTab);
      if (wanted) {
        elem.style.display = display;
      }
      if (elem.style.display === "") {
        bandRow(elem, visible, columns);
        visible++;
      }
    });
    // Hide the table with its strip, which is what the strip's parent is: the
    // strip and the panel are siblings inside it.
    const displaySection = visible === 0 ? "none" : "";
    panel.parentElement.style.display = displaySection;
    // Not every page with grouped tables also has a contents list to hide along
    // with them, so this is looked up rather than assumed.
    const tableId = panel.id.slice(0, -".tabpanel".length);
    const contentsLink = document.querySelector(`li#contents-${tableId}`);
    if (contentsLink) {
      contentsLink.style.display = displaySection;
    }
  });
}

/**
 * Shows the rows of one table that belong to a specific tab.
 *
 * The panel is looked up by id rather than the cells being found by a class that
 * repeated the table id on every cell of the table.
 * @param {string} tableId the id of the table's group.
 * @param {string} selected the id of the tab now selected.
 * @param {number} tabIndex the index of the tab within the table; 0 shows every
 *   row (the default tab).
 * @param {number} columns the number of table columns, used to band rows a whole
 *   row at a time.
 * @param {string} [detailsId] the id of a details section to filter along with
 *   the table, so a tab that hides a member's row also hides its full
 *   documentation; entries carry the same tab list as their summary rows.
 * @returns {void}
 */
export function show(tableId, selected, tabIndex, columns, detailsId) {
  const panel = document.getElementById(`${tableId}.tabpanel`);
  if (!panel) {
    return;
  }
  // The default tab shows every row: the cells that carry a tab list are the ones
  // a tabbed table has, and all of them are in the default tab.
  const showAll = tabIndex === 0;
  let visible = 0;
  panel.querySelectorAll("[data-tab]").forEach((cell) => {
    const inTab = showAll || cell.dataset.tab.split(",").includes(String(tabIndex));
    cell.style.display = inTab ? "" : "none";
    if (inTab) {
      // Restripe as rows are revealed, so the banding stays continuous instead of
      // leaving a gap where the hidden rows were.
      bandRow(cell, visible, columns);
      visible++;
    }
  });
  if (detailsId) {
    // The details section reads as part of the same view as its summary table,
    // so it follows the tab. An empty tab list - a protected or package-private
    // member under honest "Public" and "Private" labels - matches no tab and
    // shows only in the default one, exactly like its summary row.
    document.getElementById(detailsId)?.querySelectorAll("li[data-tab]").forEach((item) => {
      const inTab = showAll || item.dataset.tab.split(",").includes(String(tabIndex));
      item.style.display = inTab ? "" : "none";
    });
  }
  updateTabs(tableId, selected);
}

/**
 * Makes a deep link's target visible, whatever tab happens to be selected.
 *
 * Pages open on the default tab, which shows everything, so a fresh load of any
 * link needs nothing from here. This covers the case that filtering details by
 * tab can otherwise break: a tab was clicked, and an in-page link or a back or
 * forward step then points at an entry that tab had hidden. The table that owns
 * the entry is snapped back to its default tab, which shows everything, and the
 * page scrolls to the entry again now that it has a position to scroll to.
 * @returns {void}
 */
export function revealHashTarget() {
  if (!location.hash) {
    return;
  }
  const target = document.getElementById(decodeURIComponent(location.hash.slice(1)));
  if (!target || target.getClientRects().length > 0) {
    return;
  }
  const panel = target.closest("[id$='.tabpanel']");
  let tableId = panel ? panel.id.slice(0, -".tabpanel".length) : null;
  if (!tableId) {
    // A details section is named by the tab buttons that filter it, so the
    // owning table is found by asking each button's section whether it holds
    // the target.
    for (const tab of document.querySelectorAll("button[data-details]")) {
      const details = document.getElementById(tab.dataset.details);
      if (details && details.contains(target)) {
        tableId = tab.dataset.table;
        break;
      }
    }
  }
  if (tableId) {
    document.getElementById(`${tableId}-tab0`)?.click();
    target.scrollIntoView();
  }
}

/**
 * Marks one tab of a table as selected and the rest as not, for both sighted and
 * assistive readers.
 * @param {string} tableId the id of the table's group.
 * @param {string} selected the id of the tab now selected.
 * @returns {void}
 */
function updateTabs(tableId, selected) {
  document.getElementById(`${tableId}.tabpanel`).setAttribute("aria-labelledby", selected);
  document.querySelectorAll(`button[id^="${tableId}"]`).forEach((tab, index) => {
    if (selected === tab.id || (tableId === selected && index === 0)) {
      tab.className = ACTIVE_TABLE_TAB;
      tab.setAttribute("aria-selected", "true");
      tab.setAttribute("tabindex", 0);
    } else {
      tab.className = TABLE_TAB;
      tab.setAttribute("aria-selected", "false");
      tab.setAttribute("tabindex", -1);
    }
  });
}

/**
 * Moves focus between the tabs of a tab list with the arrow keys.
 *
 * Scoped to the tab list the key was pressed in. The sidebar markup is emitted
 * twice, once in the navigation bar and once beside the text, so there is more
 * than one tab list on the page and a document-wide query would move the reader
 * across from one to the other.
 * @param {KeyboardEvent} e the key event.
 * @returns {void}
 */
export function switchTab(e) {
  const tablist = e.target.closest('[role="tablist"]');
  if (!tablist) {
    return;
  }
  const selected = tablist.querySelector("[aria-selected=true]");
  if (!selected) {
    return;
  }
  let sibling = null;
  if (e.key === "ArrowLeft" || e.key === "ArrowUp") {
    sibling = selected.previousElementSibling;
  } else if (e.key === "ArrowRight" || e.key === "ArrowDown") {
    sibling = selected.nextElementSibling;
  }
  if (sibling) {
    sibling.click();
    sibling.focus();
    e.preventDefault();
  }
}
