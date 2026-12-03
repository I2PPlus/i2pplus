/**
 * @module setFilterQuery
 * @file setFilterQuery.js - Carries the torrent list's view state onto the snark navbar and cancel-search links.
 * @description Reads the current filter value from the URL query string or localStorage, then
 * rewrites the href attributes of the I2PSnark navbar link and cancel-search link so they
 * point at the same list: the current filter, peer display, sort, page, page size and
 * search all carry across, and the link keeps its own path.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import {viewTarget} from "./uiLogic.js";

(function setFilterQuerySetup() {

  /**
   * @type {?HTMLElement}
   * @description The #navbar element containing the main navigation.
   */
  const navbar = document.getElementById("navbar");

  /**
   * @type {?HTMLElement}
   * @description The #nav_main link within the navbar.
   */
  const navMain = navbar ? navbar.querySelector("#nav_main") : null;

  /**
   * @type {?HTMLElement}
   * @description The cancel-search anchor inside the #searchwrap element.
   */
  const cancelSearch = navbar ? navbar.querySelector("#searchwrap a") : null;

  /**
   * @function setFilterQuery
   * @description Registers click listeners on the navbar and cancel-search elements.
   * When clicked, updates their href attributes to include the active filter parameter
   * from the URL or localStorage, preserving the filter across page navigation.
   * @returns {void}
   */
  function setFilterQuery() {
    if (!navbar || !navMain || !cancelSearch) { return; }

    /**
     * @function updateHref
     * @description Reads the current filter from the URL or localStorage and rewrites the
     * element's href to the same list it names: that filter, plus the peer display, sort,
     * page, page size and search of the page being viewed. The link keeps its own path, so
     * a standalone build mounted anywhere other than "/i2psnark/" still resolves.
     * @param {HTMLElement} element - The DOM element whose href will be updated.
     * @param {Object.<string, string>} [extra] - view-state overrides applied after the
     *   filter, e.g. {search: ""} for a link whose whole point is to drop the search.
     * @returns {void}
     */
    function updateHref(element, extra = {}) {
      const filter = new URLSearchParams(window.location.search).get("filter") || localStorage.getItem("snarkFilter");
      if (filter && filter !== "all" && filter !== "search" && filter !== "") {
        element.href = viewTarget(element.href, window.location.search, window.location.href,
                                  {filter, ...extra});
      }
    }

    navbar.addEventListener("click", (event) => {
      if (event.target.id === "nav_main" || event.target.classList.contains("nav_main")) {updateHref(navMain);}
    });
    cancelSearch.addEventListener("click", (event) => {
      if (event.target.href.includes("i2psnark")) {updateHref(cancelSearch, {search: ""});}
    });
  }

  document.addEventListener("DOMContentLoaded", setFilterQuery);

  // these stay on the window: other scripts and the page's inline
  // handlers reach them there
  window.navbar = navbar;
  window.navMain = navMain;
  window.setFilterQuery = setFilterQuery;
}());
