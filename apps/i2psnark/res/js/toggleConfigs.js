/**
 * @module toggleConfigs
 * @file toggleConfigs.js - Expand I2PSnark's tracker and filter panels and keep the whole panel on screen.
 * @description Collapses and expands the file filter and tracker configuration tables behind
 * their panel titles, and places the expanded panel in the viewport the same way the torrent
 * pages' collapsible sections are placed: the panel's title goes to the top of the window that
 * actually scrolls, and a panel already wholly visible is not moved at all. Both are the shared
 * sectionScrollTarget() decision over the shared sectionViewport.js accessors, so the tracker
 * panel cannot drift away from Add Torrent and Create Torrent again.
 *
 * <p>What it replaces is a scroll of its own: the title was centred in the viewport, which moves
 * the page down when the title sits low and leaves the panel's last rows below the fold - the
 * tracker table is 22 rows, so the bottom of it was never reachable without scrolling back. The
 * panel is also hosted by the console in an iframe sized to its content, so the frame has to be
 * re-measured before there is any room to place the panel in, and the placement waits for that.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import {sectionScrollTarget} from "./sectionScroll.js";
import {createSectionViewport} from "./sectionViewport.js";

(function toggleConfigPanels() {

  "use strict";

  /**
   * @type {number}
   * @description How far below the top of the viewport an expanded panel's title is placed, so
   * the title is not flush against the edge of the window.
   */
  const TOP_MARGIN = 8;

  /**
   * @type {number}
   * @description How many times to wait for the host page to grow its iframe before giving up
   * and scrolling to wherever the page has reached. The frame is resized by a mutation observer
   * in the host page, so the room to place a low panel does not exist the moment it opens.
   */
  const RESIZE_WAIT_ATTEMPTS = 8;

  /**
   * @type {number}
   * @description Delay in ms between those waits, roughly one frame at 60fps.
   */
  const RESIZE_WAIT_MS = 60;

  /**
   * @type {string}
   * @description The console's frame id, named in the re-measure request this page sends when a
   * panel changes height.
   */
  const HOST_FRAME_ID = "i2psnarkframe";

  /**
   * @type {boolean}
   * @description Whether the page is running inside an iframe.
   */
  const isIframed = document.documentElement.classList.contains("iframed") || window.self !== window.top;

  /**
   * The viewport of the window that actually scrolls this page - the console page when this one
   * is embedded, this one standalone.
   */
  const viewport = createSectionViewport(isIframed);

  /**
   * Asks the host page to re-measure the frame this page lives in, so it grows to the expanded
   * panel or shrinks to the collapsed one. No-op standalone, where there is no frame to size.
   *
   * @returns {void}
   */
  function askHostToResize() {
    if (!isIframed) {return;}
    parent.postMessage({origin: "parent", command: "resize", iframeId: HOST_FRAME_ID}, location.origin);
  }

  /**
   * Places the expanded panel in the viewport: wholly into it when it fits, title at the top when
   * it does not, and no move at all when the reader can already see all of it.
   *
   * @param {HTMLElement} title - the panel title that was clicked, the top of the panel
   * @returns {void}
   */
  function placePanel(title) {
    const panel = title.closest(".configPanel");
    const height = panel === null ? title.getBoundingClientRect().height
                                  : panel.getBoundingClientRect().height;
    const target = sectionScrollTarget(viewport.anchorTop(title), height, viewport.viewportHeight(),
                                       viewport.scroller().scrollY, TOP_MARGIN);
    if (target !== null) {viewport.scrollToTarget(target, RESIZE_WAIT_ATTEMPTS, RESIZE_WAIT_MS);}
  }

  /**
   * Shows or hides a configuration table and moves the page only when the panel was shown.
   *
   * @param {HTMLTableElement} table - the configuration table to show or hide
   * @param {HTMLElement} title - the title element that acts as the toggle header
   * @returns {void}
   */
  function toggleConfig(table, title) {
    if (table.style.display === "none" || table.style.display === "") {
      table.style.display = "table";
      title.classList.add("expanded");
      // Asked before the placement: the frame cannot grow any sooner, and the placement waits
      // for the growth rather than scrolling to a clamped offset and stopping there.
      askHostToResize();
      viewport.afterLayout(() => {placePanel(title);});
    } else {
      table.style.display = "none";
      title.classList.remove("expanded");
      askHostToResize();
    }
  }

  /**
   * Wires one panel's title to its table. The listener sits on the panel so a title replaced by
   * a page update is still handled.
   *
   * @param {string} panelId - the id of the panel element holding the title and the table
   * @param {?HTMLTableElement} configTable - the table that expands, or null when the panel has
   *                                         none
   * @returns {void}
   */
  function setupClickListener(panelId, configTable) {
    const panel = document.getElementById(panelId);
    if (!panel || !configTable) {return;}
    panel.addEventListener("click", (event) => {
      const clickedTitle = event.target.closest(".configTitle");
      if (clickedTitle) {toggleConfig(configTable, clickedTitle);}
    });
  }

  /**
   * Starts the two panels: the titles are marked collapsed to match the hidden tables, since the
   * markup carries class="configTitle expanded" for the no-scripting case where both are open.
   *
   * @returns {void}
   */
  function initConfigPanels() {
    document.querySelectorAll(".configTitle").forEach((title) => title.classList.remove("expanded"));
    setupClickListener("fileFilter", document.querySelector("#fileFilter table"));
    setupClickListener("trackers", document.querySelector("#trackers table"));
  }

  // A module script is deferred: the document is parsed before this runs, so the
  // panels are here and no DOMContentLoaded wait is needed.
  initConfigPanels();
}());
