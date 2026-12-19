/**
 * @module bandwidth
 * @description Sorts and auto-refreshes the /bandwidth tables. Each table's body
 * and footer are re-fetched as a contentonly fragment and patched in place; the
 * header row is never replaced, so the column the user sorted by survives the
 * refresh and only needs re-applying to the new rows.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import { refreshElements } from "/js/refreshElements.js";

(() => {
  "use strict";

  // The page's tables, in document order, by the id each one's markup carries.
  // The id is both the sorter's anchor and the fragment name asked of the server.
  const TABLES = ["bandwidthclasses", "bandwidthdestinations", "bandwidthtransit",
                  "bandwidthdrops", "bandwidthpeers"];

  // The ring row above them. It refreshes the same way a table does: the box
  // carries an id, and the elements patched are its direct children, so the
  // pairing is anchored to that id in the page and in the fragment alike.
  const RINGS = "bandwidthrings";

  document.addEventListener("DOMContentLoaded", () => {
    const sorters = [];
    const targets = [];
    const ringBox = document.getElementById(RINGS);
    if (ringBox) { targets.push("#" + RINGS + " > *"); }
    for (const id of TABLES) {
      const table = document.getElementById(id);
      if (!table) { continue; }
      sorters.push(new Tablesort(table));
      // Body and footer only. The header row is what the sorter binds to, so
      // patching it would drop the sort the user applied, and the title cell
      // carries the fine print of the table, which does not change.
      //
      // Direct children only: a descendant "tbody" also matches the implied body
      // of the nested table in a peer cell, and the patch morphs every match.
      // morphdom moves the response's nodes into the page rather than copying
      // them, so the nested pass pulls the content back out of the rows the body
      // pass had just written, and the cells are left empty.
      if (table.querySelector("tbody")) { targets.push("#" + id + " > tbody"); }
      if (table.querySelector("tfoot")) { targets.push("#" + id + " > tfoot"); }
    }

    if (targets.length === 0) { return; }

    // Every figure here is read out of a coalesced stat window, the same source
    // the sidebar's bandwidth graph is drawn from, so the tables follow the
    // refresh interval the operator set for that.
    const delay = Math.max((refresh ?? 3) * 1000, 1000);
    refreshElements(targets, "/bandwidth", delay, false, false, [RINGS, ...TABLES]);

    // Rows arrive in server order; a row that changed keeps its place, so an
    // active sort has to be replayed over the patched body.
    document.addEventListener("refreshComplete", () => {
      for (const sorter of sorters) { sorter.refresh(); }
    });
  });
})();
