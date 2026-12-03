/**
 * @module refreshTorrents
 * @file refreshTorrents.js - Selectively refreshes torrents and volatile elements in the I2PSnark UI.
 * @description Core refresh module for I2PSnark. Manages periodic AJAX-based updates of the
 * torrent list, screen log, header/footer stats, and file listings. Uses a web worker for
 * fetch operations, caches responses, handles visibility changes, and orchestrates
 * initialization of sub-modules (sorting, pagination, filter bar, lightbox, debug toggle).
 * Refreshes immediately on form submission and on cross-tab refresh pings from the
 * magnet handler page.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import {pageNav} from "./pageNav.js";
import {showBadge} from "./filterBar.js";
import {snarkSort} from "./snarkSort.js";
import {toggleDebug} from "./toggleDebug.js";
import {MESSAGE_TYPES} from "./messageTypes.js";
import {extractRefreshPayload} from "./refreshPayload.js";
import {applyIfChanged, loadingSpanDecision, viewTarget} from "./uiLogic.js";
import {update as updateGraph, repaint as repaintGraph, version as graphVersion} from "./snarkGraph.js";
import morphdom from "./morphdom.js";

/**
 * @type {Map<string, Object>}
 * @description In-memory cache for fetched HTML documents, keyed by URL.
 */
const cache = new Map();

/**
 * @type {number}
 * @description Duration in milliseconds before cached documents are considered stale.
 */
const cacheDuration = 5000;

/**
 * @type {?HTMLElement}
 * @description The #debugMode element, used to check if debug mode is active.
 */
const debugMode = document.getElementById("debugMode");

/**
 * @type {?string}
 * @description Last screen log stamp seen from a refresh payload ("lastId:count").
 * A different stamp means the server log changed and must be fetched immediately;
 * an equal one means the log request can be skipped entirely.
 */
let lastScreenLogStamp = null;

/**
 * @type {?string}
 * @description Last tbody HTML applied by morphTorrentsBody. Identical response rows
 * short-circuit before the main-thread parse and morphdom walk; reset whenever the
 * whole form is re-rendered so a fresh table is never mistaken for applied state.
 */
let lastAppliedTbodyHTML = null;

/**
 * @type {boolean}
 * @description Whether an interval-driven refresh is currently in flight. Guards the
 * periodic tick against overlapping itself; explicit caller-triggered refreshes are
 * deliberately not gated by it.
 */
let tickInProgress = false;

/**
 * @type {?HTMLElement}
 * @description The #filterBar element for torrent status filtering.
 */
const filterbar = document.getElementById("filterBar");

/**
 * @type {?HTMLElement}
 * @description The main navigation link element (.nav_main) in the navbar.
 */
const home = document.querySelector("#navbar #nav_main");

/**
 * @type {boolean}
 * @description Whether the page is running inside an iframe.
 */
const isIframed = document.documentElement.classList.contains("iframed") || window.top !== window.self;

/**
 * @type {boolean}
 * @description Whether the page is running as a standalone I2PSnark instance.
 */
const isStandalone = document.documentElement.classList.contains("standalone");

/**
 * @type {?HTMLElement}
 * @description The #mainsection container element.
 */
const mainsection = document.getElementById("mainsection");

/**
 * @type {?HTMLElement}
 * @description The #noTorrents element shown when no torrents are present.
 */
const noTorrents = document.getElementById("noTorrents");

/**
 * @type {Document}
 * @description Reference to the parent document (for iframe mode).
 */
const parentDoc = window.parent.document;

/**
 * @type {?HTMLElement}
 * @description The #screenlog element for displaying operation messages.
 */
const screenlog = document.getElementById("screenlog");

/**
 * @type {?HTMLElement}
 * @description The #snarkHead element for the torrent table header.
 */
const snarkHead = document.getElementById("snarkHead");

/** Endpoint serving the screen log fragment for the refresh pipeline. */
const SCREENLOG_URL = "/i2psnark/.ajax/xhrscreenlog.html";

/**
 * Offline-overlay chimp image source. The browser HTTP cache routinely evicts this
 * asset, so when the server later goes down the overlay's background fetch fails and
 * the chimp never renders. Instead the image is fetched once per session and kept as
 * a data URL in sessionStorage (the webp is ~9 KB), making the overlay fully
 * self-contained; every accessor falls back to the plain URL if storage is empty or
 * unavailable.
 */
const CHIMP_SRC = isStandalone
  ? "/i2psnark/.res/themes/snark/midnight/images/chimp.webp"
  : "/themes/snark/midnight/images/chimp.webp";

const CHIMP_STORAGE_KEY = "snarkChimpData";

/**
 * @type {?HTMLElement}
 * @description The #torrents container element.
 */
const torrents = document.getElementById("torrents");

/**
 * @type {?HTMLElement}
 * @description The #snarkTbody element containing torrent table rows.
 */
const torrentsBody = document.getElementById("snarkTbody");

/**
 * @type {?HTMLElement}
 * @description The #torrentlist form element.
 */
const torrentForm = document.getElementById("torrentlist");

/**
 * @type {string}
 * @description The active realtime search term appended to AJAX refresh URLs,
 * empty when no search filter is applied.
 */
let activeSearch = "";

/**
 * @type {boolean}
 * @description Whether the server was previously unreachable; triggers a forced
 * refresh on the first successful connectivity check so nonces re-sync promptly.
 */
let wasDown = false;

/**
 * @type {?number}
 * @description Interval ID for the main torrent refresh timer.
 */
let snarkRefreshIntervalId;

/**
 * @type {?number}
 * @description Interval ID for the server connectivity check timer.
 */
let serverOKIntervalId;

/**
 * @type {boolean}
 * @description Whether debug logging is enabled.
 */
let debugging = false;

/**
 * @type {boolean}
 * @description Whether initial setup has been completed.
 */
let initialized = false;

/**
 * @type {boolean}
 * @description Whether the document is currently visible (not hidden by tab switch).
 */
let isDocumentVisible = true;

/**
 * @type {number}
 * @description Timestamp of the last server connectivity check.
 */
let lastCheckTime = 0;

/**
 * @function requestAnimationFramePromise
 * @description Wraps requestAnimationFrame in a Promise, executing the callback within
 * the animation frame. Provides a cancel method to abort pending frames.
 * @param {Function} callback - The function to execute within the animation frame.
 * @returns {Promise<void>} A promise that resolves after the callback executes.
 * @example
 * await requestAnimationFramePromise(() => { element.textContent = "updated"; });
 */
const requestAnimationFramePromise = (callback) => {
  let resolvePromise;
  const promise = new Promise((resolve) => { resolvePromise = resolve; });
  const execCallback = () => {
    try {
      callback();
    } catch (error) {
      if (debugging) console.error(error);
    } finally {
      resolvePromise();
    }
  };

  requestAnimationFrame(execCallback);
  return promise;
};

/**
 * @async
 * @function getRefreshInterval
 * @description Reads the refresh interval from the global snarkRefreshDelay variable,
 * localStorage, or defaults to 5 seconds. Returns the value in milliseconds; callers
 * decide when (and whether) to persist it.
 * @returns {Promise<number>} The refresh interval in milliseconds.
 */
async function getRefreshInterval() {
  const refreshInterval = snarkRefreshDelay || parseInt(localStorage.getItem("snarkRefreshDelay"), 10) || 5;
  return refreshInterval * 1000;
}

/**
 * @async
 * @function getURL
 * @description Constructs the AJAX refresh URL by rewriting the final path segment of
 * the current page URL to the xhr1 endpoint, keeping any query string and preserving
 * nested paths (e.g. /i2psnark/configure) instead of mangling them. Appends the active
 * realtime search term and the client's graph sample version ("gv") so the server can
 * omit graph samples the page already has.
 * @returns {Promise<string>} The AJAX-compatible refresh URL.
 */
async function getURL() {
  const url = new URL(window.location.href);
  url.pathname = url.pathname.replace(/\/i2psnark\/[^/]*$/, "/i2psnark/.ajax/xhr1.html");
  if (activeSearch) {url.searchParams.set("search", activeSearch);}
  // Tell the server which graph samples we already have; it omits the CSV when
  // we're current, keeping steady-state ticks tiny.
  const gv = graphVersion();
  if (gv !== null && gv !== undefined) {url.searchParams.set("gv", gv);}
  return url.href;
}

/**
 * @function setActiveSearch
 * @description The active search term appended to AJAX refresh URLs so refreshes
 * keep the realtime search filter applied.
 * @param {string} value - The search term; empty clears the filter.
 * @returns {void}
 */
function setActiveSearch(value) {activeSearch = value;}

/**
 * @async
 * @function setLinks
 * @description Keeps the main navigation link pointing at the list being viewed - its
 * own path, with the current view state (peer display, sort, page, page size, filter
 * and search) carried onto it. The path comes from the link itself rather than a
 * hardcoded prefix, so a standalone build mounted at "/" keeps working, and the link
 * is never rewritten to a bare "/i2psnark/" that drops the page being looked at.
 * @returns {Promise<void>}
 */
async function setLinks() { if (home) {home.href = viewTarget(home.href, window.location.search, window.location.href);} }

/**
 * @async
 * @function initHandlers
 * @description Initializes sub-module handlers including sort listeners, debug toggle,
 * page navigation, and filter badge display. Uses requestAnimationFrame for smooth UI.
 * @returns {Promise<void>}
 */
async function initHandlers() {
  if (torrents) {
    snarkSort();
    if (debugMode) {toggleDebug();}
  }
  setLinks();
  await requestAnimationFramePromise(async () => {
    if (document.getElementById("pagenavtop")) await pageNav();
    if (filterbar) await showBadge();
    if (debugging) console.log("initHandlers()");
  });
}

/**
 * @type {AbortController}
 * @description Controller for aborting in-progress fetch requests.
 */
let abortController = new AbortController();

/**
 * @type {Map<string, Promise>}
 * @description Map of ongoing fetch promises keyed by URL, used to deduplicate concurrent requests.
 */
const ongoingRequests = new Map();

/**
 * @type {?Worker}
 * @description The snarkWork Web Worker, constructed lazily on the first fetch.
 */
let worker = null;

/**
 * @type {boolean}
 * @description Whether the worker has signaled readiness after startup.
 */
let workerReady = false;

/**
 * @type {number}
 * @description Monotonic counter for correlating worker responses with requests.
 */
let workerRequestId = 0;

/**
 * @type {Map<number, {resolve: Function, reject: Function, timer: number}>}
 * @description Pending worker requests keyed by requestId, each carrying its timeout
 * handle so a completed request's timer can be retired immediately.
 */
const workerRequests = new Map();

/**
 * @type {number}
 * @description How long to wait for a worker response before falling back to direct fetching.
 */
const workerTimeout = 30000;

/**
 * @type {number}
 * @description Cool-down after a worker failure before attempting another Worker
 * construction, so a genuinely broken environment does not churn a new Worker on
 * every tick. Successful readiness resets this.
 */
const WORKER_RETRY_MS = 60000;

/**
 * @type {number}
 * @description Grace period for a freshly constructed Worker to signal readiness
 * before it is torn down as silently broken.
 */
const WORKER_READY_TIMEOUT_MS = 10000;

/**
 * @type {number}
 * @description Earliest wall-clock time (Date.now()) at which another Worker
 * construction attempt is allowed.
 */
let workerRetryAt = 0;

/**
 * @type {?number}
 * @description Timeout handle for the pending readiness check of the live Worker.
 */
let workerReadyTimer = null;

/**
 * @function initWorker
 * @description Constructs the snarkWork worker once. Falls back to direct fetching
 * when Web Workers are unavailable or the worker script cannot be loaded.
 * @returns {void}
 */
function initWorker() {
    if (worker || typeof Worker === "undefined") {return;}
    if (Date.now() < workerRetryAt) {return;}
    try {
        worker = new Worker("/i2psnark/.res/js/snarkWork.js", {type: "module"});
        worker.addEventListener("message", (event) => {
            const {type, requestId, payload, message} = event.data || {};
            if (type === MESSAGE_TYPES.READY) {
                clearTimeout(workerReadyTimer);
                workerReady = true;
                workerRetryAt = 0;
                return;
            }
            const pending = workerRequests.get(requestId);
            if (!pending) {return;}
            workerRequests.delete(requestId);
            clearTimeout(pending.timer);
            if (type === MESSAGE_TYPES.FETCH_HTML_DOCUMENT_RESPONSE) {pending.resolve(payload);}
            else if (type === MESSAGE_TYPES.FETCH_HTML_DOCUMENT_ERROR) {pending.reject(new Error(message || "Worker fetch failed"));}
        });
        worker.addEventListener("error", () => {workerFailed();});
        // A constructed-but-silent Worker would otherwise hold the slot forever while
        // every fetch quietly falls back to the main thread; tear it down and back off.
        workerReadyTimer = setTimeout(() => {
            if (!workerReady) {workerFailed();}
        }, WORKER_READY_TIMEOUT_MS);
    } catch {workerFailed();}
}

/**
 * @function workerFailed
 * @description Marks the worker as unusable and rejects all pending requests so
 * callers fall back to direct fetching. Starts the retry cool-down; a later
 * initWorker call reconstructs the Worker once it elapses.
 * @returns {void}
 */
function workerFailed() {
    worker = null;
    workerReady = false;
    if (workerReadyTimer) {
        clearTimeout(workerReadyTimer);
        workerReadyTimer = null;
    }
    workerRetryAt = Date.now() + WORKER_RETRY_MS;
    workerRequests.forEach((pending) => {pending.reject(new Error("Worker unavailable"));});
    workerRequests.clear();
}

/**
 * @function fetchViaWorker
 * @description Fetches the URL through the worker, correlating the response by
 * requestId. Rejects immediately when the worker is unavailable; HTTP-level failures
 * arrive as <type>_ERROR messages. Times out after the given duration so a wedged
 * worker cannot stall refreshes indefinitely.
 * @param {string} url - The URL to fetch.
 * @param {AbortSignal} signal - Cancels the in-flight worker request when aborted.
 * @param {string} [type=MESSAGE_TYPES.FETCH_HTML_DOCUMENT] - The worker message type to post.
 * @param {number} [timeout=workerTimeout] - How long to wait for a worker response before timing out.
 * @returns {Promise<Object>} The payload returned by the worker for the request type.
 */
function fetchViaWorker(url, signal, type = MESSAGE_TYPES.FETCH_HTML_DOCUMENT, timeout = workerTimeout) {
    if (!worker || !workerReady) {return Promise.reject(new Error("Worker unavailable"));}
    const requestId = ++workerRequestId;
    return new Promise((resolve, reject) => {
        const onAbort = () => {
            clearTimeout(timer);
            workerRequests.delete(requestId);
            worker.postMessage({type: MESSAGE_TYPES.ABORT, requestId});
            reject(new DOMException("Aborted", "AbortError"));
        };
        const timer = setTimeout(() => {
            workerRequests.delete(requestId);
            worker.postMessage({type: MESSAGE_TYPES.ABORT, requestId});
            reject(new Error("Worker timeout"));
        }, timeout);
        workerRequests.set(requestId, {resolve, reject, timer});
        signal.addEventListener("abort", onAbort, {once: true});
        worker.postMessage({type, requestId, url});
    });
}

/**
 * @async
 * @function fetchRefreshPayload
 * @description Fetches the refresh payload for the given URL, preferring the worker so
 * the network request and HTML parsing happen off the main thread. Uses a cache layer to
 * avoid redundant fetches within the cacheDuration window. Deduplicates concurrent
 * requests to the same URL. Supports forced fetches that bypass the cache.
 * @param {string} url - The URL to fetch the refresh payload for.
 * @param {boolean} [forceFetch=false] - If true, bypasses the cache and fetches fresh data.
 * @param {?AbortSignal} [signal=null] - Aborts the in-flight fetch; defaults to the shared refresh signal.
 * @returns {Promise<Object>} The refresh payload.
 * @throws {Error} If the network request fails or returns a non-OK status.
 */
async function fetchRefreshPayload(url, forceFetch = false, signal = null) {
    cleanupCache();
    if (!forceFetch && ongoingRequests.has(url)) {return ongoingRequests.get(url);}
    try {
        if (!forceFetch) {
            const cachedPayload = cache.get(url), now = Date.now();
            if (cachedPayload && (now - cachedPayload.timestamp < cacheDuration)) {return cachedPayload.payload;}
        }
        const activeSignal = signal || abortController.signal, promise = (async () => {
            let payload;
            initWorker();
            if (worker) {
                try {payload = await fetchViaWorker(url, activeSignal);}
                catch (error) {
                    if (error.name === "AbortError") {throw error;}
                    if (debugging) {console.error(error);}
                    payload = extractRefreshPayload(new DOMParser().parseFromString(await fetchDirect(url, activeSignal), "text/html"));
                }
            } else {payload = extractRefreshPayload(new DOMParser().parseFromString(await fetchDirect(url, activeSignal), "text/html"));}
            cache.set(url, { payload, timestamp: Date.now() });
            return payload;
        })();
        ongoingRequests.set(url, promise);
        try {
            const result = await promise;
            return result;
        } finally {
            ongoingRequests.delete(url);
        }
    } catch (error) {
        if (error.name === "AbortError" && activeSignal === abortController.signal) {
            // Retire an aborted shared controller so later fetches don't inherit a
            // dead signal. Explicit caller signals (e.g. search typing) are unaffected.
            abortController = new AbortController();
        }
        if (debugging && error.name !== "AbortError") {console.error(error);}
        throw error;
    }
}

/**
 * @async
 * @function fetchDirect
 * @description Fetches the URL on the main thread and returns the response text.
 * Used as the fallback when the worker is unavailable or fails.
 * @param {string} url - The URL to fetch.
 * @param {AbortSignal} signal - Cancels the fetch when aborted.
 * @returns {Promise<string>} The fetched HTML text.
 * @throws {Error} If the network request fails or returns a non-OK status.
 */
async function fetchDirect(url, signal) {
    const response = await fetch(url, { signal });
    if (!response.ok) {throw new Error(`Network error: ${response.status} ${response.statusText}`);}
    return response.text();
}

/**
 * @function cleanupCache
 * @description Removes expired cache entries older than cacheDuration. The cache holds
 * only a handful of URLs, so delete-during-iteration is simpler and cheaper than the
 * deferred stale-key set it replaces.
 * @returns {void}
 */
function cleanupCache() {
  const now = Date.now();
  for (const [key, value] of cache.entries()) {
    if (now - value.timestamp >= cacheDuration) {cache.delete(key);}
  }
}

/**
 * @async
 * @function doRefresh
 * @description Main refresh entry point. Fetches the AJAX HTML document for the given URL,
 * refreshes the torrent display, reinitializes handlers, and updates the filter badge.
 * All callers pass an options object.
 * @param {Object} [options={}] - Refresh options.
 * @param {string} [options.url] - The URL to fetch; defaults to the current AJAX URL.
 * @param {boolean} [options.forceFetch=false] - Whether to bypass the cache.
 * @param {?AbortSignal} [options.signal=null] - Aborts the in-flight fetch.
 * @returns {Promise<void>}
 */
async function doRefresh(options = {}) {
  const url = options.url;
  const forceFetch = Boolean(options.forceFetch);
  const signal = options.signal || null;
  const defaultUrl = await getURL();
  const payload = await fetchRefreshPayload(url || defaultUrl, forceFetch, signal);
  // Handler re-init and badge sync only run when the refresh actually touched the
  // DOM; on a no-op tick (identical tbody, badge, pagination) they are pure overhead.
  const changed = await requestAnimationFramePromise(async () => await refreshTorrents(payload));
  if (changed !== false) {
    await initHandlers();
    await showBadge();
    // Ask the host to re-measure now, at the point this page knows its table
    // changed - a row dropped by an active filter, or a torrent whose status moved
    // it out of the filter. The frame's own mutation-driven measure can land while
    // the morph is still in flight, and nothing else re-measures until the next
    // tick, so the container keeps the old height for a whole refresh cycle.
    // No-op in a top-level page, where parentIFrame is never set.
    window.parentIFrame?.size();
  }
  // The payload carries the server's screen log stamp; fetch the log only when it
  // moved, so an unchanged log costs no request and a changed one updates instantly.
  await maybeRefreshScreenLog(payload);
  updateGraph(payload);
}

/**
 * @async
 * @function maybeRefreshScreenLog
 * @description Compares the screen log stamp carried by the refresh payload against the
 * last one seen. Fetches the log immediately when the stamp is new — new messages,
 * clears, and trims all move the stamp — and does nothing otherwise, so steady-state
 * ticks issue no screen log request at all.
 *
 * @param {?Object} payload - Refresh payload; ignored when it carries no stamp.
 * @returns {Promise<void>}
 */
async function maybeRefreshScreenLog(payload) {
  const stamp = payload ? payload.screenLogStamp : null;
  if (stamp === null || stamp === undefined) {return;}
  if (stamp === lastScreenLogStamp) {return;}
  lastScreenLogStamp = stamp;
  await refreshScreenLog(undefined, true);
}

/**
 * @async
 * @function refreshTorrents
 * @description Core refresh function that updates the I2PSnark UI. Detects the current view
 * (torrent list, file directory, or offline state) and delegates to the appropriate update
 * function. Handles iframe detection, initialization delays, and volatile row updates.
 * @param {Object} [payload] - Refresh payload; when absent or incomplete it is fetched.
 * @returns {Promise<boolean>} Whether any DOM mutation was applied this pass.
 */
async function refreshTorrents(payload) {
  let changed = false;
  try {
    if (!payload || typeof payload !== "object" || !("snarkTbody" in payload)) {
      payload = await fetchRefreshPayload(await getURL());
    }
    const dirlist = document.getElementById("dirlist");
    const down = document.getElementById("NotFound") || document.getElementById("down");

    if (!initialized && !down) {
      initialized = true;
      if (window.top !== window.self && !document.documentElement.classList.contains("iframed")) {
        document.documentElement.classList.add("iframed");
      }
    }

    await setLinks();
    if (torrents) { changed = await requestAnimationFramePromise(async () => await updateVolatile()) || changed; }
    else if (dirlist) {changed = await requestAnimationFramePromise(async () => await updateFiles()) || changed;}
    else if (down) { changed = await requestAnimationFramePromise(async () => await refreshAll()) || changed; }

    markStartingRows();

    /**
     * @function morphTorrentsBody
     * @description Morphs the live torrent tbody to match the response rows, diffing by
     * row key so matching torrents update in place and filters show the correct subset.
     * Equal subtrees are skipped via isEqualNode, which both avoids the deep diff and
     * lets the caller detect no-op ticks. A response identical to the last applied one
     * short-circuits before any parsing, so idle ticks cost a single string compare.
     * @param {?string} newTbodyHTML - Inner HTML of the response #snarkTbody.
     * @returns {boolean} Whether any node was added, removed, or updated.
     */
    function morphTorrentsBody(newTbodyHTML) {
      if (!torrentsBody || newTbodyHTML === null) {return false;}
      if (newTbodyHTML === "") {
        if (torrentsBody.children.length > 0) {
          torrentsBody.innerHTML = "";
          lastAppliedTbodyHTML = "";
          return true;
        }
        return false;
      }
      if (newTbodyHTML === lastAppliedTbodyHTML && torrentsBody.children.length > 0) {return false;}
      let mutated = false;
      const newTbody = document.createElement("tbody");
      newTbody.innerHTML = newTbodyHTML;
      // Mirror the transient loading markers into the incoming tree: server HTML
      // never contains them, so without this, morph would strip each span and the
      // sweep re-add it — a guaranteed mutation pair on every tick while any span
      // is outstanding. With both sides carrying spans, equal rows compare equal.
      newTbody.querySelectorAll("tr").forEach((row) => {
        const cell = row.querySelector(".tAction");
        if (cell && !cell.querySelector("input[type=submit]") && !cell.querySelector(".loading")) {
          cell.insertAdjacentHTML("beforeend", "<span class=loading></span>");
        }
      });
      morphdom(torrentsBody, newTbody, {
        getKey: (el) => el.getAttribute("data-name") || el.id || null,
        childrenOnly: true,
        onBeforeElUpdated: (fromEl, toEl) => {
          if (fromEl.isEqualNode(toEl)) {return false;}
          mutated = true;
          return true;
        },
        onNodeAdded: () => {mutated = true;},
        onNodeDiscarded: () => {mutated = true;}
      });
      // Whether or not hooks reported changes, the live tbody now matches the response.
      lastAppliedTbodyHTML = newTbodyHTML;
      return mutated;
    }

    /**
     * @async
     * @function refreshAll
     * @description Performs a full refresh of the torrent table from the payload,
     * morphing the tbody and refreshing the header/footer cells. Screen log updates
     * are owned by the stamp gate in doRefresh, not this path.
     * @returns {Promise<boolean>} Whether any DOM mutation was applied.
     */
    async function refreshAll() {
      let changed = false;
      try {
        if (payload.snarkTbody !== null) {
          await requestAnimationFramePromise(async () => {
            changed = morphTorrentsBody(payload.snarkTbody);
            refreshHeaderAndFooter();
            if (noTorrents) {noTorrents.remove();}
            if (debugging) {console.log("refreshAll()");}
          });
        } else if (payload.mainsection !== null && mainsection) {
          mainsection.innerHTML = payload.mainsection;
          changed = true;
        }
      } catch (error) {
        if (debugging) console.error(error);
      }
      return changed;
    }

    /**
     * @async
     * @function updateVolatile
     * @description Performs an incremental update of the torrent table from the payload.
     * Morphs the tbody so only changed rows and cells are written, refreshes the
     * filter badge, pagination, and DHT debug rows, and syncs the form's hidden nonce
     * from the payload so it never goes stale between page loads.
     * @returns {Promise<boolean>} Whether any DOM mutation was applied.
     */
    async function updateVolatile() {
      let changed = false;
      try {
        if (noTorrents) {noTorrents.remove();}

        const nonce = payload.nonce;
        if (nonce !== null && torrentForm) {
          const hidden = torrentForm.querySelector('input[name=nonce]');
          if (hidden && hidden.value !== nonce) {hidden.value = nonce; changed = true;}
        }

        if (filterbar) {
          if (payload.badgeText !== null) {
            const activeBadge = filterbar.querySelector("#filterBar .filter#all .badge");
            if (activeBadge && activeBadge.textContent !== payload.badgeText) {activeBadge.textContent = payload.badgeText; changed = true;}
          }

          const pagenavtop = document.getElementById("pagenavtop");

          if (!payload.filterBarPresent || (!pagenavtop && payload.pagenavtop !== null)) {
            if (payload.torrentlist !== null && torrentForm) {
              torrentForm.innerHTML = payload.torrentlist;
              // The swap replaced the table wholesale; cached row state no longer applies.
              lastAppliedTbodyHTML = null;
              changed = true;
            }
            await initHandlers();
          } else if (pagenavtop && payload.pagenavtop && pagenavtop.outerHTML !== payload.pagenavtop) {
            pagenavtop.outerHTML = payload.pagenavtop;
            changed = true;
            await initHandlers();
          }
        }
        changed = morphTorrentsBody(payload.snarkTbody) || changed;
        await refreshHeaderAndFooter();

        const dhtRows = document.querySelectorAll("#dhtDebug .dht");
        if (dhtRows.length && payload.dhtDebug.length === dhtRows.length) {
          dhtRows.forEach((row, index) => {
            if (row.outerHTML !== payload.dhtDebug[index]) {row.outerHTML = payload.dhtDebug[index]; changed = true;}
          });
        }
      } catch (error) {
        if (debugging) console.error(error);
      }
      return changed;
    }

    /**
     * @async
     * @function updateFiles
     * @description Updates file listing information by comparing and refreshing
     * incomplete file cells and torrent info stats from the payload.
     * @returns {Promise<boolean>} Whether any DOM mutation was applied.
     */
    async function updateFiles() {
      let changed = false;
      try {
        if (!payload.fileTds || !payload.fileStats) {payload = await fetchRefreshPayload(window.location.href);}
        const selectors = ["#dirInfo tbody tr.incomplete td", "#torrentInfoStats .nowrap"];
        const responseValues = [payload.fileTds, payload.fileStats];
        for (let selectorIndex = 0; selectorIndex < selectors.length; selectorIndex++) {
          const elements = document.querySelectorAll(selectors[selectorIndex]);
          const values = responseValues[selectorIndex];
          if (values.length !== elements.length) {continue;}
          // Values arrive pre-trimmed from the payload; applyIfChanged skips writes
          // without serializing either side on no-op ticks.
          values.forEach((html, index) => {
            if (applyIfChanged(elements[index], html)) {changed = true;}
          });
        }
      } catch (error) { if (debugging) console.error(error); }
      return changed;
    }

    /**
     * @async
     * @function refreshHeaderAndFooter
     * @description Refreshes the header and footer table header cells from the payload.
     * Also adjusts sort icon and option box visibility based on the number of torrent rows.
     * @returns {Promise<void>}
     */
    async function refreshHeaderAndFooter() {
      try {
        const snarkFooter = document.getElementById("snarkFoot");
        const snarkHeader = document.getElementById("snarkHead");

        if (snarkFooter) {
          const thElements = snarkFooter.querySelectorAll("th");
          if (thElements.length === payload.footerTH.length) {
            payload.footerTH.forEach((html, index) => applyIfChanged(thElements[index], html));
          }
        }

        if (snarkHeader) {
          const thElements = snarkHeader.querySelectorAll("th");
          if (thElements.length === payload.headerTH.length) {
            payload.headerTH.forEach((html, index) => applyIfChanged(thElements[index], html));
          }
          const noload = torrents?.querySelector("#noTorrents");
          if ((torrentsBody && torrentsBody.children.length === 0) || noload) {
            snarkHeader.querySelectorAll("th:nth-child(n+2) .sortIcon, th:nth-child(n+2) .optbox")
                       .forEach(el => el.style.opacity = "0");
          } else if (torrentsBody && torrentsBody.children.length < 2) {
            snarkHeader.querySelectorAll("th:nth-child(n+2) .sortIcon")
                       .forEach(el => el.style.opacity = "0");
          } else {
            snarkHeader.querySelectorAll("th:nth-child(n+2):not(.tAction) img, th:nth-child(n+2):not(.tAction) input")
                       .forEach(el => el.style.opacity = "");
          }
        }
      } catch (error) { /* sort state unchanged */ }
    }

    return changed;
  } catch (error) {
    return false;
  }
}

/**
 * @async
 * @function refreshScreenLog
 * @description Fetches and updates the screen log (#messages) element. Callers gate on
 * the server's log stamp (see maybeRefreshScreenLog), so this always performs a live
 * fetch — no time-based caching, which would delay new messages by up to three ticks.
 * Converts URL-encoded spaces only when newly rendered messages contain them.
 * Optionally executes a callback after the update; forced fetches are unchanged.
 *
 * @param {Function} [callback] - Optional callback to execute after the screen log is updated.
 * @param {boolean} [forceFetch=false] - Present for call-site compatibility; fetching is unconditional.
 * @returns {Promise<void>}
 */
async function refreshScreenLog(callback, forceFetch = false) {
  try {
    const screenlog = document.getElementById("messages");
    if (!screenlog || (screenlog.hidden && screenlog.textContent.trim() === "")) {
      return;
    }
    screenlog.removeAttribute("hidden");
    const payload = await fetchRefreshPayload(SCREENLOG_URL, forceFetch);
    if (!payload) {return;}
    const messages = payload.messages;
    if (messages === null) {return;}
    if (screenlog.innerHTML !== messages) {
      screenlog.innerHTML = messages;
      convertEncodedSpaces();
    }
    if (callback) {callback();}
  } catch (error) { /* screen log update failed; retry on next tick */ }
}

/**
 * @function convertEncodedSpaces
 * @description Replaces URL-encoded spaces (%20) with regular spaces in screen log message
 * text nodes for cleaner display.
 * @returns {void}
 */
function convertEncodedSpaces() {
  if (!screenlog) {return;}

  /**
   * @function replaceEncodedSpaces
   * @description Recursively traverses DOM nodes, replacing %20 with spaces in text nodes.
   * @param {Node} node - The DOM node to process.
   * @returns {void}
   */
  function replaceEncodedSpaces(node) {
    if (node.nodeType === Node.TEXT_NODE) {
      node.nodeValue = node.nodeValue.replace(/%20/g, " ");
    } else if (node.nodeType === Node.ELEMENT_NODE) {
      Array.from(node.childNodes).forEach(replaceEncodedSpaces);
    }
  }
  const msgElements = screenlog.querySelectorAll("li.msg");
  if (msgElements) { msgElements.forEach(element => replaceEncodedSpaces(element)); }
}

/**
 * @type {?{handler: Function}}
 * @description Pending processForm iframe load waiter for the most recent form submission.
 */
let pendingIframeLoad = null;

/**
 * @function waitForIframeLoad
 * @description Returns a promise that resolves when the processForm iframe next fires
 * load, which is the signal that the submission response has been swallowed by the
 * hidden iframe and the server finished processing. Re-arms on each submission so only
 * the most recent submit triggers a refresh; earlier waiters are discarded. Resolves
 * anyway after a timeout so a wedged iframe cannot stall the post-submit refresh
 * chain indefinitely — the forced refresh is safe to run either way.
 *
 * @param {HTMLIFrameElement} iframe - The processForm iframe element.
 * @param {number} [timeout=15000] - Maximum time to wait for the load event.
 * @returns {Promise<void>} Resolves on iframe load, or when the timeout elapses.
 */
function waitForIframeLoad(iframe, timeout = 15000) {
  if (pendingIframeLoad) {iframe.removeEventListener("load", pendingIframeLoad.handler);}
  return new Promise((resolve) => {
    const handler = () => {
      clearTimeout(timer);
      iframe.removeEventListener("load", handler);
      resolve();
    };
    const timer = setTimeout(() => {
      iframe.removeEventListener("load", handler);
      resolve();
    }, timeout);
    pendingIframeLoad = {handler};
    iframe.addEventListener("load", handler);
  });
}

/**
 * @function invalidateCache
 * @description Clears all cached fetch payloads so the next refresh fetches fresh data.
 * Called on form submission so a concurrent interval refresh cannot re-render the
 * pre-action state.
 * @returns {void}
 */
function invalidateCache() {
  cache.clear();
}

/**
 * Pending injected loading spans. When zero and no scan was requested, idle ticks
 * skip the row sweep entirely: the sweep only exists to add the transient indicator
 * after a start action and to retire it once action buttons reappear.
 */
let pendingLoadingSpans = 0;

/** Armed by the form-submit path so the next refresh performs one sweep regardless of pending spans. */
let startScanRequested = false;

/**
 * @function markStartingRows
 * @description Adds a <span class=loading> indicator to the action cell of rows that
 * currently have no action buttons (the transient state while a torrent is starting),
 * and removes it again once the next refresh restores the buttons.
 *
 * Gated: runs a full-row sweep only while spans are outstanding or immediately after
 * a form submission; otherwise it is an O(1) early-out so idle ticks pay nothing.
 *
 * @returns {void}
 */
function markStartingRows() {
  if (!torrentsBody || !(startScanRequested || pendingLoadingSpans > 0)) {return;}
  startScanRequested = false;
  let spans = 0;
  torrentsBody.querySelectorAll("tr").forEach((row) => {
    const cell = row.querySelector(".tAction");
    if (!cell) {return;}
    switch (loadingSpanDecision(
      cell.querySelector("input[type=submit]") !== null,
      cell.querySelector(".loading") !== null
    )) {
      case "add":
        cell.insertAdjacentHTML("beforeend", "<span class=loading></span>");
        spans++;
        break;
      case "keep":
        spans++;
        break;
      case "remove":
        cell.querySelector(".loading").remove();
        break;
    }
  });
  pendingLoadingSpans = spans;
}

/**
 * @function refreshOnSubmit
 * @description Attaches form submission handlers that refresh the torrent display and
 * screen log once the processForm iframe reports the submission complete, instead of
 * waiting for the next refresh interval. Also handles click delegation for the
 * navigation refresh link.
 * @returns {void}
 */
function refreshOnSubmit() {
  const forms = document.querySelectorAll("form");
  const iframe = document.getElementById("processForm");
  forms.forEach((form) => {
    if (form && iframe && form.id !== "snarkSearch") {
      form.onsubmit = async (event) => {
        const submitter = event.submitter;
        if (!(submitter instanceof HTMLInputElement && submitter.classList) && submitter !== null) {return;}
        invalidateCache();
        startScanRequested = true;
        try {
          await waitForIframeLoad(iframe);
          // The forced refresh's stamp gate fetches the log immediately when the
          // processed action added one; a separate call here would just duplicate it.
          await doRefresh({forceFetch: true});
        } catch (error) {
          if (debugging) {console.error(error);}
        }
      };
    }
  });
}

/**
 * @description Delegated handler for the navigation refresh link, registered exactly
 * once at module scope. The previous per-init registration (plus a cleanup attempt
 * via the never-populated document._events) leaked one listener per tab switch.
 * Statelessness makes single registration safe: every lookup happens per event.
 *
 * @param {MouseEvent} event - The captured document click.
 * @returns {void}
 */
function onNavRefreshClick(event) {
  const clickTarget = event.target;
  const dirlist = document.getElementById("dirlist");
  if (clickTarget.matches("#nav_main:not(.isConfig)") && !dirlist) {
    const navMain = document.querySelector("#nav_main:not(.isConfig)");
    navMain.classList.add("isRefreshing");
    event.preventDefault();
    refreshScreenLog(refreshTorrents, true);
    setTimeout(() => {
      navMain.classList.remove("isRefreshing");
      clickTarget.blur();
    }, 200);
  }
}

document.addEventListener("click", onNavRefreshClick);

/**
 * @async
 * @function initSnarkRefresh
 * @description Initializes the I2PSnark refresh system. Sets up periodic refresh intervals,
 * initializes the lightbox for image viewing, cleans up old event listeners, and preloads
 * the offline indicator image. Called on visibility change to visible state.
 * @returns {Promise<void>}
 */
async function initSnarkRefresh() {
  clearInterval(serverOKIntervalId);
  serverOKIntervalId = setInterval(checkIfUp, 14000);
  clearInterval(snarkRefreshIntervalId);
  document.documentElement.removeAttribute("style");
  // The wipe above also clears the inline --snarkGraph custom property.
  repaintGraph();
  const loaded = torrentsBody?.querySelector(".rowEven");
  const noload = torrents?.querySelector("#noTorrents");
  if (loaded && noload) {noload.remove();}
  try {
    // Persist once per (re)init rather than on every tick; getRefreshInterval is read-only.
    const refreshMs = await getRefreshInterval();
    localStorage.setItem("snarkRefresh", String(refreshMs));
    // Overlap guard: a tick slower than the interval (stalled network, worker
    // timeout) must not stack concurrent default refreshes. Explicit refreshes —
    // search keystrokes, filter/sort navigation, form submissions — bypass this
    // guard and keep their own abort semantics.
    snarkRefreshIntervalId = setInterval(async () => {      if (!isDocumentVisible || tickInProgress) {return;}
      tickInProgress = true;
      try {
        await doRefresh();
      } catch (error) {
        if (debugging) console.error(error);
      } finally {
        tickInProgress = false;
      }
    }, await getRefreshInterval());

    refreshOnSubmit();
  } catch (error) {
    if (debugging) console.error(error);
  }

  cacheChimp();
}

/**
 * @function stopSnarkRefresh
 * @description Clears the main torrent refresh interval. Called when the document becomes hidden.
 * @returns {void}
 */
function stopSnarkRefresh() {clearInterval(snarkRefreshIntervalId);}

/**
 * @async
 * @function checkIfUp
 * @description Periodically checks server connectivity by performing a HEAD request. Removes
 * the offline overlay if the server responds OK, or shows the offline screen if the request fails.
 * Respects a minimum delay between checks to avoid excessive requests.
 * @param {number} [minDelay=14000] - Minimum delay in milliseconds between connectivity checks.
 * @returns {Promise<void>}
 */
async function checkIfUp(minDelay = 14000) {
  const currentTime = Date.now();
  if (currentTime - lastCheckTime < minDelay) {return;}
  lastCheckTime = currentTime;

  if (!isDocumentVisible) {return;}
  try {
    const overlay = document.getElementById("offline");
    const offlineStylesheet = document.getElementById("offlineCss");
    const response = await fetch(window.location.href, { method: "HEAD" });
    if (response.ok) {
      if (isIframed) {parentDoc.documentElement.classList.remove("isDown");}
      if (overlay) {overlay.remove();}
      if (offlineStylesheet) {offlineStylesheet.remove();}
      if (wasDown) {
        wasDown = false;
        try {
          await doRefresh({forceFetch: true});
        } catch (error) {
          if (debugging) {console.error(error);}
        }
      }
    }
  } catch (error) {
    if (debugging) {console.error(error);}
    wasDown = true;
    if (isIframed) {parentDoc.documentElement.classList.add("isDown");}
    setTimeout(isDown, 3000);
  }
}

/**
 * @function cacheChimp
 * @description Warms the session cache for the offline-overlay chimp image. Fetches the
 * webp once and stores it as a data URL in sessionStorage so the isDown overlay renders
 * even when the server that would serve the image is unreachable. Silently no-ops when
 * already cached, on quota/privacy errors, or when the fetch fails — in those cases the
 * overlay falls back to the plain URL, exactly as before.
 * @returns {void}
 */
function cacheChimp() {
  try {
    if (sessionStorage.getItem(CHIMP_STORAGE_KEY)) {return;}
    fetch(CHIMP_SRC).then((response) => {
      if (!response.ok) {throw new Error(`chimp preload failed: ${response.status}`);}
      return response.blob();
    }).then((blob) => new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => {resolve(reader.result);};
      reader.onerror = () => {reject(reader.error || new Error("chimp read failed"));};
      reader.readAsDataURL(blob);
    })).then((dataUrl) => {
      try {sessionStorage.setItem(CHIMP_STORAGE_KEY, String(dataUrl));} catch (error) { /* storage full; overlay will use plain URL */ }
    }).catch((error) => {
      if (debugging) console.error(error);
    });
  } catch (error) {
    // sessionStorage itself is unavailable (private browsing, blocked storage);
    // the overlay falls back to the plain chimp URL, as documented above.
  }
}

/**
 * @function chimpSrc
 * @description Returns the image source for the offline overlay: the cached data URL
 * when available so no network access is needed while down, otherwise the plain URL.
 * @returns {string} Image source usable in a CSS url() reference.
 */
function chimpSrc() {
  try {
    const cached = sessionStorage.getItem(CHIMP_STORAGE_KEY);
    if (cached) {return cached;}
  } catch (error) { /* storage unavailable; use plain URL */ }
  return CHIMP_SRC;
}

/**
 * @function isDown
 * @description Creates and displays an offline overlay with a loading spinner and chimp image.
 * Injects inline CSS styles for the overlay and adds the "isDown" class to the parent
 * document in iframe mode. Only creates the overlay if it doesn't already exist.
 * @returns {void}
 */
function isDown() {
  const offlineStyles =
    `:root{--chimp:url(${chimpSrc()});` +
    `--spinner:url("data:image/svg+xml,` +
    `%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 128 128'%3E%3Cg%3E` +
    `%3C` +
    `path d='` +
    `M78.75 16.18V1.56a64.1 64.1 0 0 1 47.7 47.7H111.8a49.98 49.98 0 0 0-33.07-33.08zM16.43 49.25` +
    `H1.8a64.1 64.1 0 0 1 47.7-47.7V16.2a49.98 49.98 0 0 0-33.07 33.07zm33.07 62.32v14.62A64.1 64` +
    `.1 0 0 1 1.8 78.5h14.63a49.98 49.98 0 0 0 33.07 33.07zm62.32-33.07h14.62a64.1 64.1 0 0 1-47.` +
    `7 47.7v-14.63a49.98 49.98 0 0 0 33.08-33.07z' fill='%23dd5500bb'/%3E` +
    `%3C` +
    `animateTransform attributeName='transform' type='rotate' from='0 64 64' to='-90 64 64' dur='` +
    `1200ms' repeatCount='indefinite'/%3E%3C/g%3E%3C/svg%3E")}*{user-select:none}` +
    `body,html,#circle,#offline{margin:0;padding:0;height:100vh;min-height:100%;` +
    `position:relative;overflow:hidden}#circle,#offline{position:absolute;top:0;left:0;bottom:0;` +
    `right:0}#offline{z-index:99999999;background:#000d;` +
    `backdrop-filter:blur(2px)}#circle::before{content:"";width:230px;height:230px;` +
    `border-radius:50%;border:28px solid #303;box-shadow:0 0 0 8px #000,0 0 0 8px #000 inset;` +
    `display:block;position:absolute;top:calc(50% - 132px);left:calc(50% - 135px);` +
    `background:radial-gradient(circle at center,rgba(0,0,0,0),70%,#313 75%),` +
    `var(--spinner) no-repeat center center/240px,` +
    `var(--chimp) no-repeat calc(50% + 5px) calc(50% + 10px)/250px,#000;transform:scale(.8);` +
    `will-change:transform}`;
  const offlineCss = document.createElement("style");
  offlineCss.id = "offlineCss";
  offlineCss.textContent = offlineStyles;
  const offline = document.createElement("div");
  const spinner = document.createElement("div");
  offline.id = "offline";
  spinner.id = "circle";
  offline.appendChild(spinner);
  if (!document.getElementById("offline")) {
    document.head.appendChild(offlineCss);
    document.body.appendChild(offline);
  }
  if (isIframed) {parentDoc.documentElement.classList.add("isDown");}
}

document.addEventListener("visibilitychange", () => {
  isDocumentVisible = !document.hidden;
  if (isDocumentVisible) {initSnarkRefresh();}
  else {stopSnarkRefresh();}
});

document.addEventListener("DOMContentLoaded", () => {
  convertEncodedSpaces();
  document.body.removeAttribute("style");
});

/**
 * @type {?BroadcastChannel}
 * @description Cross-tab refresh channel: the magnet handler page posts a message
 * here after an add completes, so the torrent display and screen log refresh
 * immediately instead of waiting for the next interval tick. Mirrors the
 * form-submit refresh path in refreshOnSubmit. Null when BroadcastChannel is
 * unsupported, in which case the next interval tick covers the update.
 */
const refreshChannel = typeof BroadcastChannel !== "undefined" ? new BroadcastChannel("i2psnark:refresh") : null;

if (refreshChannel) {
  refreshChannel.addEventListener("message", () => {
    if (!isDocumentVisible) {return;}
    invalidateCache();
    // The stamp gate inside doRefresh pulls the log in the same pass when the
    // completed add changed it.
    doRefresh({forceFetch: true})
      .catch((error) => { if (debugging) {console.error(error);} });
  });
}

export { doRefresh, initSnarkRefresh, refreshScreenLog, setActiveSearch };
