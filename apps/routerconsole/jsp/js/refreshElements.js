/**
 * @module refreshElements
 * @description Refreshes DOM elements via fetch using a SharedWorker for background
 * requests. Uses morphdom for efficient DOM diffing and supports visibility-based
 * refresh scheduling. Each refreshElements() call runs its own refresh loop, fetch
 * port, and patch state, so multiple loops can coexist on one page.
 *
 * Fragment mode: with the fragmentIds parameter the fetch URL gains a
 * contentonly parameter and the server renders only the named elements.
 * Row-diff mode: with the diffRows parameter set to a tbody id, rows of that
 * tbody are diffed in a SharedWorker (diffWorker.js) against the previous
 * snapshot and only changed rows are patched, skipping the main-thread parse
 * and morphdom pass entirely when nothing changed. In row-diff mode the
 * response is never patched via morphdom, so companion elements must use
 * their own refreshElements call.
 *
 * All parsing happens in the SharedWorker: diffWorker.js turns fragment HTML
 * into a serializable VDOM tree (vdomParser.js) and this module realizes only
 * the rows or elements it receives. No DOMParser runs on the main thread.
 *
 * Patch application is deferred while the user is actively scrolling so
 * DOM mutation never lands inside a scroll frame; a deferred result is
 * flushed once scrolling settles, coalescing any refreshes that arrived
 * during the scroll.
 * @author dr|z3d
 * @license AGPLv3 or later
 */

import morphdom from "/js/morphdom.js";

/**
 * Reports the page's visibility to the SharedWorker so the fetch worker can
 * suspend requests for tabs that aren't visible.
 * @function reportVisibility
 * @param {MessagePort} port - The fetch worker port
 * @returns {void}
 */
function reportVisibility(port) {
  port.postMessage({ visibility: !document.hidden });
}

/**
 * Splits a selector string or array into trimmed selector strings.
 * @function normalizeSelectors
 * @param {string|string[]} targetSelectors - CSS selector(s)
 * @returns {string[]}
 */
function normalizeSelectors(targetSelectors) {
  if (typeof targetSelectors === "string") {
    return targetSelectors.split(",").map(s => s.trim());
  }
  if (Array.isArray(targetSelectors)) {
    return targetSelectors.map(s => s.trim());
  }
  return [];
}

/**
 * Joins fragment element ids into a comma-separated contentonly parameter value.
 * @function normalizeFragmentIds
 * @param {string|string[]} fragmentIds - Element ids rendered by the server
 * @returns {string|null} The joined id list, or null when not using fragments
 */
function normalizeFragmentIds(fragmentIds) {
  if (!fragmentIds) { return null; }
  const ids = typeof fragmentIds === "string" ? fragmentIds.split(",") : fragmentIds;
  return ids.map(s => s.trim()).filter(s => s.length > 0).join(",") || null;
}

let isPageScrolling = false;
let scrollCleanupTimer = null;
let scrollGateInstalled = false;
const SCROLL_DEBOUNCE_MS = 150;

/**
 * Shared per-page scroll gate: flips a flag while the user is actively
 * scrolling and clears it after scrolling stops. One capture listener
 * serves every refreshElements instance; the flag is module-global so all
 * instances defer their DOM work together.
 * @function installScrollGate
 * @returns {void}
 */
function installScrollGate() {
  if (scrollGateInstalled) { return; }
  scrollGateInstalled = true;
  window.addEventListener("scroll", () => {
    isPageScrolling = true;
    clearTimeout(scrollCleanupTimer);
    scrollCleanupTimer = setTimeout(() => { isPageScrolling = false; }, SCROLL_DEBOUNCE_MS);
  }, { passive: true, capture: true });
}

/**
 * Runs an apply function immediately, or holds the latest one until the
 * user stops scrolling. Concurrent calls while scrolling coalesce (latest
 * wins), so a burst of refresh results flushed after a scroll settle into
 * one later patch.
 * @function createScrollDeferred
 * @returns {Function} A deferred-apply function for one target slot
 */
function createScrollDeferred() {
  let pending = null;
  let retry = null;

  function flush() {
    const fn = pending;
    pending = null;
    retry = null;
    if (document.hidden) { return; }
    if (fn) { fn(); }
  }

  return function(applyFn) {
    if (!isPageScrolling) { applyFn(); return; }
    pending = applyFn;
    if (retry) { return; }
    retry = setTimeout(function tick() {
      if (isPageScrolling) {
        retry = setTimeout(tick, 100);
        return;
      }
      flush();
    }, 100);
  };
}

/**
 * Appends the contentonly parameter to a fetch URL.
 * @function appendContentOnly
 * @param {string} url - The fetch URL
 * @param {string} ids - The comma-joined element ids
 * @returns {string} The URL with the contentonly parameter appended
 */
function appendContentOnly(url, ids) {
  return url + (url.includes("?") ? "&" : "?") + "contentonly=" + ids;
}

/**
 * The SVG namespace.
 *
 * An element created by document.createElement with an SVG tag name is an HTML
 * element that merely shares the name: it draws nothing, its text renders in the
 * inherited colour instead of the one the theme sets with fill, and setAttribute
 * lowercases camelCase names on the way in, so viewBox becomes viewbox and the
 * graphic loses its coordinate system. Realizing a ring's <svg> that way leaves
 * the page with a black label where a ring was, which is what a live refresh of a
 * ring box did when morphdom replaced a subtree rather than patching it.
 * @constant
 * @type {string}
 */
const SVG_NS = "http://www.w3.org/2000/svg";

/**
 * Realizes a serializable VDOM node (from diffWorker.js) as a live DOM node.
 * Script elements are dropped: refresh fragments are server-rendered rows and
 * never carry executable scripts, and the DOMParser-based flow they replace
 * kept parsed scripts inert anyway. Dropping keeps the same visible DOM at
 * lower cost.
 *
 * Everything inside an <svg> is created in the SVG namespace, so a refreshed
 * graphic is still a graphic; see SVG_NS.
 * @function realizeVdom
 * @param {Object} vnode - The VDOM node ({tagName, attributes, children} or
 * {nodeName:"#text"|"#comment", nodeValue})
 * @param {boolean} [inSvg] - Whether this node is inside an <svg> element; set
 * by the recursion, absent for a caller realizing a fragment root
 * @returns {Node|null} The realized node, or null for skipped script elements
 */
function realizeVdom(vnode, inSvg) {
  if (!vnode) { return null; }
  if (vnode.nodeName === "#text") { return document.createTextNode(vnode.nodeValue); }
  if (vnode.nodeName === "#comment") { return document.createComment(vnode.nodeValue); }
  if (vnode.tagName === "script") { return null; }
  const isSvg = inSvg === true || vnode.tagName === "svg";
  const el = isSvg ? document.createElementNS(SVG_NS, vnode.tagName)
                   : document.createElement(vnode.tagName);
  const attrs = vnode.attributes;
  if (attrs) {
    for (const name of Object.keys(attrs)) { el.setAttribute(name, attrs[name]); }
  }
  const kids = vnode.children;
  if (Array.isArray(kids)) {
    for (let i = 0; i < kids.length; i++) {
      const child = realizeVdom(kids[i], isSvg);
      if (child) { el.appendChild(child); }
    }
  }
  return el;
}

/**
 * A stable position key for an element: the chain of child indices below its
 * nearest identified ancestor, or below the document root when it has none.
 *
 * <p>Used to pair a live element with the response element that stands in the
 * same place. Pairing by index within the selector's match list was wrong on a
 * page whose rows come and go: one tunnel appearing or closing shifted every
 * match after it, so each cell was morphed against its neighbour's data and
 * cells that had no measurement were written over cells that did. Keys only
 * match when the structure genuinely lines up, so a drifted section is left
 * alone for the page to repair wholesale instead of being silently corrupted.
 *
 * @param {Element} el - the element to key
 * @returns {string} the position key
 */
function positionKey(el) {
  const parts = [];
  let node = el;
  while (node && node.nodeType === 1) {
    const parent = node.parentElement;
    if (!parent) { break; }
    parts.unshift(Array.prototype.indexOf.call(parent.children, node));
    // Stop climbing at an identified ancestor: everything above it is the page
    // skeleton, and everything below it is the part that shifts.
    if (parent.id) {
      parts.unshift(parent.id);
      break;
    }
    node = parent;
  }
  return parts.join("/");
}

/**
 * Applies a row-level diff result to the live tbody. The worker posts the
 * changed rows under "rows", inserts as {key, vdom, before} where "before" is
 * the key of the following row in server order, and removals as bare keys.
 * Inserted rows are inserted before that predecessor; an unknown predecessor
 * falls back to appending, which the sorter refresh on refreshComplete corrects
 * when the user has an active sort. Rows arrive as VDOM and are realized per
 * row.
 *
 * The live rows are indexed once per call: a table that prints an expiry per
 * row changes every one of its rows each minute, so the worker posts the whole
 * table, and looking each posted row up with its own selector would be
 * quadratic in the row count.
 *
 * @function patchRows
 * @param {string} tbodyId - The tbody element id
 * @param {Object} result - The diff result (rows, inserts, removed)
 * @returns {boolean} True when a lazy row was inserted (re-scan needed)
 */
function patchRows(tbodyId, result) {
  const tbody = document.getElementById(tbodyId);
  if (!tbody) { return false; }
  const index = new Map();
  for (const tr of tbody.querySelectorAll("tr[data-key]")) {
    index.set(tr.getAttribute("data-key"), tr);
  }
  const morphOptions = {
    onBeforeElUpdated: (fromEl, toEl) => {
      if (fromEl.isEqualNode(toEl)) { return false; }
      return true;
    }
  };
  let lazyAdded = false;
  (result.rows || []).forEach(vdom => {
    const row = realizeVdom(vdom);
    if (!row) { return; }
    const key = row.getAttribute("data-key");
    const existing = key ? index.get(key) : null;
    if (existing) { morphdom(existing, row, morphOptions); }
  });
  (result.inserts || []).slice().reverse().forEach(insert => {
    const row = realizeVdom(insert.vdom);
    if (!row) { return; }
    if (row.classList.contains("lazy")) { lazyAdded = true; }
    const before = insert.before ? index.get(insert.before) : null;
    if (before) { tbody.insertBefore(row, before); }
    else { tbody.appendChild(row); }
    const key = row.getAttribute("data-key");
    if (key) { index.set(key, row); }
  });
  (result.removed || []).forEach(key => {
    const row = index.get(key);
    if (row) { row.remove(); index.delete(key); }
  });
  return lazyAdded;
}

/**
 * Sets up periodic element refresh using a SharedWorker for fetch requests.
 * Automatically pauses when the document is hidden and resumes on visibility.
 * Each call registers an independent loop; multiple calls may run concurrently.
 * @function refreshElements
 * @param {string|string[]} targetSelectors - CSS selector(s) for elements to refresh
 * @param {string} url - The URL to fetch content from
 * @param {number} delay - The refresh interval in milliseconds
 * @param {boolean} [immediate=false] - Fetch right away on setup, or wait for the first interval tick
 * @param {boolean} [silent=false] - Skip the progress bar on each refresh
 * @param {string|string[]} [fragmentIds=null] - Element ids the server should render (contentonly fragment mode)
 * @param {string} [diffRows=null] - Id of a tbody whose rows are diffed in a worker; only changed rows are patched
 * @param {number} [minInterval=0] - Minimum period between refreshes in ms. A refresh
 *                                   request (interval tick or visibility regain) is
 *                                   skipped when the last refresh started less than
 *                                   this long ago; zero disables the check
 * @param {boolean} [includeContainer=false] - Expose the realized fragment container
 *                                             on the elementsRefreshed event detail as
 *                                             "fragment", so a page can run a
 *                                             structural comparison against the same
 *                                             contentonly response instead of a second
 *                                             full-page fetch
 * @returns {Function} The stop function that halts the refresh loop
 * @example refreshElements("#sidebar", "/sidebar", 10000)
 * @example refreshElements(["#peers", "#status"], "/peers", 5000)
 */
export function refreshElements(targetSelectors, url, delay, immediate = false, silent = false, fragmentIds = null, diffRows = null, minInterval = 0, includeContainer = false) {
  const selectors = normalizeSelectors(targetSelectors);
  const contentOnlyIds = normalizeFragmentIds(fragmentIds);
  const fetchUrl = contentOnlyIds ? appendContentOnly(url, contentOnlyIds) : url;
  installScrollGate();
  const deferPatch = createScrollDeferred();

  const fetchWorker = new SharedWorker("/js/fetchWorker.js");
  fetchWorker.port.start();
  const visibilityListener = () => reportVisibility(fetchWorker.port);
  document.addEventListener("visibilitychange", visibilityListener);
  reportVisibility(fetchWorker.port);

  const diffWorker = new SharedWorker("/js/diffWorker.js");
  diffWorker.port.start();

  let instanceIntervalId = null;
  let isRefreshing = false;
  let lastRefreshAt = 0;

  /**
   * Dispatches the refresh events after a patch is applied.
   * @function dispatchDone
   * @param {Element} [containerElement] - The realized fragment container, passed through to the elementsRefreshed detail as "fragment" when the loop asked for it
   * @returns {void}
   */
  function dispatchDone(containerElement) {
    document.dispatchEvent(new Event("refreshComplete"));
    const detail = { selectors };
    if (containerElement) { detail.fragment = containerElement; }
    document.dispatchEvent(new CustomEvent("elementsRefreshed", { detail }));
  }


  /**
   * Full fallback: replace the tbody contents wholesale (first tick, row
   * order changes, or rows without keys).
   * @function patchFull
   * @param {string} tbodyId - The tbody element id
   * @param {Object} vdom - The tbody VDOM from the diff worker
   * @returns {{changed: boolean, lazyAdded: boolean}} Whether the DOM changed and whether new lazy rows were added
   */
  function patchFull(tbodyId, vdom) {
    const tbody = document.getElementById(tbodyId);
    if (!tbody || !vdom) { return { changed: false, lazyAdded: false }; }
    let changed = false;
    let lazyAdded = false;
    const newTbody = realizeVdom(vdom);
    if (!newTbody) { return { changed: false, lazyAdded: false }; }
    morphdom(tbody, newTbody, {
      onBeforeElUpdated: (fromEl, toEl) => {
        if (fromEl.isEqualNode(toEl)) { return false; }
        return true;
      },
      onElUpdated: () => { changed = true; },
      onNodeAdded: (el) => {
        changed = true;
        if (el.classList && el.classList.contains("lazy")) { lazyAdded = true; }
      }
    });
    return { changed, lazyAdded };
  }

  /**
   * Patch the document from a fetched response with morphdom (no row diff).
   * The response arrived as VDOM from the diff worker; the fragment roots are
   * realized into a detached container before the selectors are matched.
   * Elements are paired by position key rather than by match index, so a section
   * that grew or shrank leaves the other sections untouched instead of shifting
   * every pairing after it. Selectors that match the DOM but not the response
   * are reported via an elementsMissing event so the page can fall back to a
   * container refresh.
   * @function patchResponse
   * @param {Object} vdom - The parsed fragment VDOM (nodeName "#document")
   * @returns {void}
   */
  function patchResponse(vdom) {
    let lazyAdded = false;
    const container = document.createElement("div");
    const kids = vdom.children || [];
    for (let i = 0; i < kids.length; i++) {
      const el = realizeVdom(kids[i]);
      if (el) { container.appendChild(el); }
    }
    // Snapshot before morphing: morphdom moves nodes out of the source subtree
    // into the live DOM, so the fragment is drained by the time the loop below
    // finishes. A caller repairing from detail.fragment needs the untouched
    // tree - handed the drained one it would reinstall a skeleton of the page
    // with every text node missing.
    const pristine = includeContainer ? container.cloneNode(true) : null;
    const missing = [];
    selectors.forEach(selector => {
      const targetElements = document.querySelectorAll(selector);
      const targetElementsResponse = container.querySelectorAll(selector);
      if (targetElements.length > 0 && targetElementsResponse.length === 0) {
        // The element vanished from the server-rendered page; keep the stale
        // node in place and report it so the page can fall back to a container
        missing.push(selector);
        return;
      }
      const responseByKey = new Map();
      targetElementsResponse.forEach(el => {
        responseByKey.set(positionKey(el), el);
      });
      targetElements.forEach(targetElement => {
        const targetElementResponse = responseByKey.get(positionKey(targetElement));
        // No counterpart at this position means the section's structure drifted.
        // Leave the stale element rather than pair it with whatever shifted into
        // this slot; the page's own fallback handles the structural change.
        if (!targetElementResponse) { return; }
        morphdom(targetElement, targetElementResponse, {
          onBeforeElUpdated: (fromEl, toEl) => {
            if (fromEl.isEqualNode(toEl)) { return false; }
            return true;
          },
          onNodeAdded: (el) => {
            if (el.classList && el.classList.contains("lazy")) { lazyAdded = true; }
          }
        });
      });
    });
    if (missing.length > 0) {
      document.dispatchEvent(new CustomEvent("elementsMissing", { detail: { selectors: missing } }));
    }
    if (lazyAdded) { document.dispatchEvent(new Event("elementsPatched")); }
    dispatchDone(pristine);
  }

  fetchWorker.port.onmessage = function(e) {
    const { responseText } = e.data;
    if (!responseText) { return; }

    const arrivedHidden = document.hidden;
    requestAnimationFrame(() => {
      // Response fetched while the tab was hidden: drop it. rAF is suspended
      // while hidden, so it would otherwise render stale data on regain before
      // the visibilitychange-triggered refresh replaces it.
      if (arrivedHidden || document.hidden) { return; }
      diffWorker.port.postMessage({
        url: fetchUrl,
        html: responseText,
        ...(diffRows ? { tbodyId: diffRows } : {})
      });
    });
  };

  diffWorker.port.onmessage = function(e) {
    const data = e.data;
    if (!data || data.action === "unchanged") { return; }
    if (data.action === "rows") {
      deferPatch(() => {
        const lazyAdded = patchRows(diffRows, data);
        if (lazyAdded) { document.dispatchEvent(new Event("elementsPatched")); }
        dispatchDone();
      });
    } else if (data.action === "full") {
      deferPatch(() => {
        const result = patchFull(diffRows, data.vdom);
        if (result.lazyAdded) { document.dispatchEvent(new Event("elementsPatched")); }
        if (result.changed) { dispatchDone(); }
      });
    } else if (data.action === "parsed") {
      deferPatch(() => { patchResponse(data.vdom); });
    }
  };

  function refresh() {
    if (document.visibilityState !== "visible" || isRefreshing) { return; }
    const now = Date.now();
    if (minInterval > 0 && now - lastRefreshAt < minInterval) { return; }

    isRefreshing = true;
    lastRefreshAt = now;
    if (!silent) { progressx?.show(theme); }

    fetchWorker.port.postMessage({ url: fetchUrl });

    setTimeout(() => {
      if (!silent) { progressx?.hide(); }
      isRefreshing = false;
    }, 1000);
  }

  if (document.visibilityState === "visible") {
    if (immediate) { refresh(); }
    instanceIntervalId = setInterval(refresh, delay);
  }

  function handleVisibilityChange() {
    if (document.visibilityState === "visible") {
      refresh();
      if (!instanceIntervalId) {
        instanceIntervalId = setInterval(refresh, delay);
      }
    } else {
      clearInterval(instanceIntervalId);
      instanceIntervalId = null;
      isRefreshing = false;
    }
  }
  document.addEventListener("visibilitychange", handleVisibilityChange);

  /**
   * Halts the refresh loop for this instance.
   * @function stop
   * @returns {void}
   */
  function stop() {
    clearInterval(instanceIntervalId);
    instanceIntervalId = null;
    isRefreshing = false;
    document.removeEventListener("visibilitychange", handleVisibilityChange);
    document.removeEventListener("visibilitychange", visibilityListener);
    fetchWorker.port.close();
    if (diffWorker) { diffWorker.port.close(); }
  }

  return stop;
}
