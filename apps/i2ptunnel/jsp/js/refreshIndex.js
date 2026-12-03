/**
 * @module refreshIndex
 * @file refreshIndex.js - Periodic refresh and status updates for I2PTunnel Manager
 * @description Handles auto-refreshing the tunnel index page, updating service status counts,
 * managing router down state overlay, and providing tunnel control functionality
 * @author dr|z3d
 * @license AGPL3 or later
 */

import { initToggleInfo } from "/i2ptunnel/js/toggleTunnelInfo.js";
import {
  DOWN_CLASS,
  DOWN_ID,
  FRAME_ID,
  NOT_READY_ID,
  OVERLAY_STYLE_ID,
  REPORT_HEIGHT,
  overlayHeight,
  overlayText,
  resizeAction,
  shouldArmOverlay,
  shouldHardReload,
} from "/i2ptunnel/js/tunnelManagerState.js";

/**
 * How long a content update waits before asking the frame to measure again, so
 * the patched DOM has been laid out. A state change that has to be visible at
 * once asks immediately instead.
 */
const RESIZE_SETTLE_MS = 100;

/** @type {string} */
const url = window.location.pathname;
/** @type {string} */
const safeTheme = typeof theme !== 'undefined' ? theme : 'dark';
/**
 * The origin of the page embedding this one. Read before anything posts to it,
 * and read in a try: a cross-origin parent throws on the property access rather
 * than handing back undefined, and this runs while the module is still
 * evaluating - an uncaught throw there leaves the page with no refresh loop and
 * no tunnel controls at all.
 * @type {string}
 */
let parentOrigin = location.origin;
try {
  parentOrigin = window.parent.location.origin || location.origin;
} catch (e) {
  console.warn('[refreshIndex] Cannot read the parent origin:', e);
}

// Notify parent to reload after action completes
window.addEventListener('message', (e) => {
  if (e.origin !== parentOrigin) return;
  if (e.data === 'actionComplete') {
    window.parent.location.reload();
  }
});

// If this page was loaded in iframe after an action, notify parent to reload
if (window.self !== window.top) {
  const params = new URLSearchParams(window.location.search);
  if (params.has('action') && params.get('action') !== 'list') {
    window.parent.postMessage('actionComplete', parentOrigin);
  }
}

/** @type {HTMLElement|null} */
const container = document.querySelector('#page');
/** @type {HTMLElement|null} */
const control = document.getElementById("globalTunnelControl");
/** @type {HTMLElement|null} */
const countClient = document.getElementById("countClient");
/** @type {HTMLElement|null} */
const countServer = document.getElementById("countServer");
/** @type {HTMLElement|null} */
const messages = document.getElementById("tunnelMessages");
/** @type {HTMLElement|null} */
const toggle = document.getElementById("toggleInfo");
/** @type {HTMLElement|null} */
const tunnelIndex = document.getElementById("page");
/** @type {WeakSet} */
const boundToggles = new WeakSet();

/** @type {boolean} */
let isDownClassAdded = false;
/** @type {number|undefined} */
let isDownTimeoutId;
/** @type {boolean} */
let tunnelControlListenerAttached = false;

/**
 * Updates element content if it differs from the response element.
 * @function updateElementContent
 * @param {HTMLElement} element - The DOM element to update
 * @param {HTMLElement} responseElement - The element containing new content
 * @returns {void}
 */
function updateElementContent(element, responseElement) {
  if (element && responseElement && element.innerHTML !== responseElement.innerHTML) {
    element.innerHTML = responseElement.innerHTML;
  }
}

/**
 * Replaces the messages cell with a single error line.
 * The line is built as DOM, not as markup text: the status text and the exception
 * message come from outside this file, and textContent keeps them out of the markup.
 * @function showError
 * @param {string} text - Message to show, shown literally
 * @returns {void}
 */
function showError(text) {
  if (!messages) {return;}
  const li = document.createElement("li");
  li.className = "error";
  li.textContent = text;
  messages.textContent = "";
  messages.append(li);
}

/**
 * Is the page still showing the box the server renders while the tunnels are not
 * up yet?
 *
 * Asked of the live document each time, never captured at script load: the box
 * comes and goes as the tunnel manager starts, and a handle taken at load keeps
 * reporting a node that is no longer on the page - which is what left two boxes
 * on screen after a restart.
 *
 * @param {Document} doc - document to ask, the page by default
 * @returns {boolean} true while the box is present
 */
function isInitializing(doc = document) {
  return !!doc.getElementById(NOT_READY_ID);
}

/**
 * The server's own wording for the not-ready box, so the overlay stays
 * translated and says what the page already says.
 *
 * The first text node only: the box also carries a noscript clause that would
 * read as a run-on in a centered box.
 *
 * @returns {string} the wording, empty when the box is not on the page
 */
function notReadyText() {
  const box = document.getElementById(NOT_READY_ID);
  if (!box) {return "";}
  const first = box.firstChild;
  return first && first.nodeType === 3 ? first.textContent.trim() : box.textContent.trim();
}

/**
 * Take the down overlay off the page - the box and the stylesheet that positions
 * it, both looked up now rather than from a handle taken at script load.
 *
 * @returns {void}
 */
function clearDownOverlay() {
  const box = document.getElementById(DOWN_ID);
  if (box) {box.remove();}
  const style = document.head.querySelector("#" + OVERLAY_STYLE_ID);
  if (style) {style.remove();}
}

/**
 * Is this page embedded in another one?
 *
 * @returns {boolean} true when there is a host page to size us
 */
function isEmbedded() {
  return document.documentElement.classList.contains("iframed") || window.self !== window.top;
}

/**
 * The console's content box this frame sits in, looked up on every use.
 *
 * A handle taken at script load is null when the module runs before the host
 * page has the box on it, and it outlives a host page that replaces the box and
 * keeps its id - either way the styles below are then written to a document that
 * is no longer the one on screen.
 *
 * @returns {HTMLElement|null} the box, null when this page is not embedded in it
 */
function parentBox() {
  try {
    return window.parent.document.querySelector(".main#tunnelmgr");
  } catch (e) {
    // A cross-origin host throws on the document access, same as reading its
    // origin does; there is nothing to size in that case.
    return null;
  }
}

/**
 * Changes the height of the frame holding this page, now rather than the next
 * time the frame notices a change on its own.
 *
 * Which way round it has to be done depends on whether this page has paused its
 * auto-resizing for the down overlay: a paused frame's re-measure request is
 * dropped by the host, so the overlay reports the height it needs instead, and
 * the page that has come back up asks the host to measure the content.
 *
 * @param {boolean} paused - true while auto-resize is paused for the overlay
 * @returns {void}
 */
function requestFrameResize(paused) {
  if (!isEmbedded()) {return;}
  const action = resizeAction(paused);
  if (action === REPORT_HEIGHT) {
    const box = parentBox();
    const height = overlayHeight(box?.clientHeight, window.innerHeight);
    // Nothing measurable: report nothing rather than latching a zero-height
    // frame, which is the collapse this is meant to undo.
    if (height > 0) {window.parentIFrame?.size(height);}
    return;
  }
  parent.postMessage({action: "resize", iframeId: FRAME_ID}, parentOrigin);
}

/**
 * Asks for the frame to be re-measured after a content update.
 *
 * @param {Object} [options]
 * @param {boolean} [options.immediate] - ask now; otherwise wait for the patched
 *                                        DOM to be laid out
 * @returns {void}
 */
function resizeIframe({immediate = false} = {}) {
  if (!isEmbedded()) {return;}
  if (immediate) {
    requestFrameResize(document.body.classList.contains(DOWN_CLASS));
    return;
  }
  setTimeout(() => {requestFrameResize(document.body.classList.contains(DOWN_CLASS));},
           RESIZE_SETTLE_MS);
}

/**
 * Fetches the current page and updates tunnel status information.
 * On success, clears down state, parses response HTML, and updates volatile content.
 * On failure, schedules down state handler after 5 second delay.
 * @async
 * @function refreshTunnelStatus
 * @returns {Promise<void>}
 */
async function refreshTunnelStatus() {
  try {
    const response = await fetch(url, { method: "GET", headers: { "Cache-Control": "no-cache" }, credentials: 'same-origin' });
    if (response.ok) {
      clearTimeout(isDownTimeoutId);
      clearDownOverlay();

      const doc = new DOMParser().parseFromString(await response.text(), "text/html");

      // Take the overlay's hold on the page, and on the frame, off before
      // anything else happens - including a reload. Reloading this frame
      // re-initializes the resizer but leaves the styles written on the host
      // page behind, and leaves the frame pinned to the height the overlay
      // asked for.
      document.body.classList.remove(DOWN_CLASS);
      if (container) { container.style = ""; }
      const box = parentBox();
      if (box) {
        box.style.padding = "";
        box.style.height = "";
        box.style.minHeight = "";
      }
      // Resume reporting our height now the overlay is gone, then ask for the
      // frame to be measured at once: it is still the height the overlay
      // needed, and nothing else re-measures it until the content changes again.
      if (isDownClassAdded) {
        window.parentIFrame?.autoResize(true);
        resizeIframe({immediate: true});
      }

      if (isDownClassAdded && doc.getElementById("globalTunnelControl")) { reloadPage(); }

      const localInitializing = isInitializing();
      const responseInitializing = isInitializing(doc);
      if (shouldHardReload(localInitializing, responseInitializing)) {
        // The tunnel manager is back up. Its tables, per-tunnel forms and the
        // nonces in them were never rendered on this page, so patching the old
        // one cannot build them - reload and let the server render the real
        // thing, which also clears the not-ready box.
        reloadPage();
      } else if (responseInitializing) {
        refreshAll(doc);
      } else {
        updateNonceLinks(doc);
        updateVolatile(doc);
      }

      countServices();
      resizeIframe();
      isDownClassAdded = false;
    } else {
      isDownTimeoutId = setTimeout(handleDownState, 5000);
    }
  } catch (error) {
    isDownTimeoutId = setTimeout(handleDownState, 5000);
  }
}

/**
 * Shows the overlay for a poll that could not be answered, and schedules the
 * next look.
 *
 * The box says "Router is down" only when the page itself is not already
 * reporting that the tunnel manager is starting; while it is, the box repeats
 * the page's own wording, because an unanswered poll during a restart is the
 * tunnel manager coming up, not the router being unreachable.
 *
 * @function handleDownState
 * @returns {void}
 */
function handleDownState() {
  const viewportHeight = window.innerHeight;
  if (shouldArmOverlay(document.body.classList.contains(DOWN_CLASS))) {
    // Drop any box left over from an earlier outage before arming this one, so
    // a stale element can never sit on the page beside the page's own content.
    clearDownOverlay();
    document.body.classList.add(DOWN_CLASS);
    if (container) {
      container.style.height = "100%";
      container.style.minHeight = `${viewportHeight}px`;
      container.style.overflow = 'hidden';
    }
    const downElement = document.createElement("div");
    downElement.id = DOWN_ID;
    downElement.className = "notReady";
    // Built as DOM, not markup text: the wording comes from the page when the
    // tunnel manager is the thing that is not up, and textContent keeps it out
    // of the markup.
    const label = document.createElement("span");
    label.textContent = overlayText(isInitializing(), notReadyText());
    const bold = document.createElement("b");
    bold.appendChild(label);
    downElement.appendChild(bold);
    downElement.style.zIndex = "9999";
    document.body.appendChild(downElement);
    if (!document.head.querySelector("#" + OVERLAY_STYLE_ID)) {
      const styleSheet = document.createElement("style");
      styleSheet.id = OVERLAY_STYLE_ID;
      const bg = (safeTheme === "light" || safeTheme === "classic" ? "#f2f2ff" : "#000");
      const styles =
        "body." + DOWN_CLASS + "{display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}" +
        "body." + DOWN_CLASS + "::after{position:fixed;top:0;right:0;bottom:0;left:0;z-index:998;background:" + bg + ";content:''}" +
        "body." + DOWN_CLASS + " #page{display:none}" +
        // Always center the overlay in the iframe and never crop it, regardless
        // of theme box styling (which uses static margins). Pinned to the
        // viewport so it stays centered even when the iframe is shorter than
        // its content. overflow is visible so long messages are never clipped.
        // Scoped to the class: a bare #down rule kept a leftover box centered
        // and on top after the overlay itself had been taken down.
        "body." + DOWN_CLASS + " #" + DOWN_ID + "{position:fixed;top:50%;left:50%;transform:translate(-50%,-50%);" +
        "z-index:9999;max-width:90vw;width:auto;margin:0;padding:30px 40px;box-sizing:border-box;" +
        "text-align:center;overflow:visible;min-height:0;max-height:none}";
      styleSheet.appendChild(document.createTextNode(styles));
      document.head.appendChild(styleSheet);
    }
    const box = parentBox();
    if (box) {
      box.style.padding = "0";
      // Force the frame's container to fill the view so the overlay covers the
      // whole embedded view instead of collapsing with the (now empty)
      // content. iframe-resizer sizes to content (taggedElement), so with the
      // router down the page collapses and the frame shrinks; pin the container
      // to the viewport and stop the frame re-shrinking until the tunnels are
      // back.
      box.style.height = "100vh";
      box.style.minHeight = "100vh";
      // Stop reporting our height while the overlay is up: the page under it is
      // empty, so continuing to report would shrink the frame back to nothing
      // and overwrite the pin above. The resize guard that used to fight that
      // only ran on a window resize, so the frame shrank anyway. Resumed when
      // the tunnels come back, in refreshTunnelStatus().
      window.parentIFrame?.autoResize(false);
      // Then take the frame to the pinned height ourselves, in the same pass:
      // the frame element is still the height of the collapsed content, and the
      // host drops a re-measure request from a frame it has paused, so the
      // overlay would otherwise sit in a strip of the height it had last had.
      resizeIframe({immediate: true});
    }
  }
  refreshTunnelStatus();
  isDownClassAdded = true;
}

/**
 * Counts tunnel services by status and updates the UI count displays.
 * Iterates through status categories (running, standby, starting, stopped)
 * and updates both client and server count elements.
 * @function countServices
 * @returns {void}
 */
function countServices() {
  const statuses = [
    { clientSelector: ".cli.statusRunning", serverSelector: ".svr.statusRunning", status: "running" },
    { clientSelector: ".cli.statusStandby", serverSelector: ".svr.statusStandby", status: "standby" },
    { clientSelector: ".cli.statusStarting", serverSelector: ".svr.statusStarting", status: "starting" },
    { clientSelector: ".cli.statusNotRunning", serverSelector: ".svr.statusNotRunning", status: "stopped" }
  ];

  /**
   * Sets the status class on a table row element, removing other status classes.
   * @function setStatusClass
   * @param {HTMLElement} parentTr - The table row element
   * @param {string} status - The status class to apply (running, standby, starting, stopped)
   * @returns {void}
   */
  const setStatusClass = (parentTr, status) => {
    const statusClasses = statuses.map(s => s.status);
    statusClasses.forEach(s => parentTr.classList.remove(s));
    parentTr.classList.add(status);
  };

  /**
   * Updates the count display for a given selector and status.
   * @function updateCount
   * @param {HTMLElement} element - The element displaying the count
   * @param {string} selector - CSS selector for tunnel elements
   * @param {string} status - The status category
   * @returns {void}
   */
  const updateCount = (element, selector, status) => {
    if (!element) return;
    const elements = document.querySelectorAll(selector);
    element.textContent = elements.length > 0 ? ` x ${elements.length}` : "";

    elements.forEach(el => {
      const parentTr = el.closest("tr");
      if (parentTr) { setStatusClass(parentTr, status); }
    });
  };

  if (control) {
    statuses.forEach(({ clientSelector, serverSelector, status }) => {
      if (countClient) {
        updateCount(countClient.querySelector(`.${status}`), clientSelector, status);
      }
      if (countServer) {
        updateCount(countServer.querySelector(`.${status}`), serverSelector, status);
      }
    });
  }
}

/**
 * Updates volatile tunnel property elements from the response document.
 * If element count differs, refreshes full panels; otherwise updates changed elements.
 * @function updateVolatile
 * @param {Document} responseDoc - The parsed HTML document from fetch response
 * @returns {void}
 */
function updateVolatile(responseDoc) {
  if (!responseDoc) {return;}
  const updating = document.querySelectorAll(".tunnelProperties .volatile");
  const updatingResponse = responseDoc.querySelectorAll(".tunnelProperties .volatile");
  updateLog(responseDoc);
  if (updating.length !== updatingResponse.length) {
    refreshPanels(responseDoc);
  } else {
    updating.forEach((el, i) => {
      const responseEl = updatingResponse[i];
      if (el.textContent.trim() !== responseEl.textContent.trim()) {
        updateElementContent(el, responseEl);
      }
    });
  }
}

/**
 * Updates the tunnel messages log from the response document.
 * If messages element exists in response but not locally, triggers full page refresh.
 * @function updateLog
 * @param {Document} responseDoc - The parsed HTML document from fetch response
 * @returns {void}
 */
function updateLog(responseDoc) {
  const messagesResponse = responseDoc?.getElementById("tunnelMessages");
  updateElementContent(messages, messagesResponse);
  if (messagesResponse && !messages) {refreshAll(responseDoc);}
}

/**
 * Refreshes server and client tunnel panels from the response document.
 * @function refreshPanels
 * @param {Document} responseDoc - The parsed HTML document from fetch response
 * @returns {void}
 */
function refreshPanels(responseDoc) {
  if (!responseDoc) {return;}
  updateLog(responseDoc);
  updateNonceLinks(responseDoc);
  ["serverTunnels", "clientTunnels"].forEach(id => {
    const element = document.getElementById(id);
    const responseElement = responseDoc.getElementById(id);
    updateElementContent(element, responseElement);
  });
}

/**
 * Performs a full page content refresh from the response document.
 * Updates the page element, reinitializes tunnel control, binds toggle,
 * recounts services, and resizes iframe.
 * @function refreshAll
 * @param {Document} responseDoc - The parsed HTML document from fetch response
 * @returns {void}
 */
function refreshAll(responseDoc) {
  const tunnelIndexResponse = responseDoc?.getElementById("page");
  updateElementContent(tunnelIndex, tunnelIndexResponse);
  updateNonceLinks(responseDoc);
  initTunnelControl();
  bindToggle();
  countServices();
  resizeIframe();
}

/**
 * Forces a hard reload of the current page, bypassing cache.
 * @function reloadPage
 * @returns {void}
 */
function reloadPage() {location.reload(true);}

/**
 * Updates nonce values in all action forms from the response document.
 * Parses new nonce from first form input and updates all form nonce inputs in DOM.
 * @function updateNonceLinks
 * @param {Document} responseDoc - The parsed HTML document from fetch response
 * @returns {void}
 */
function updateNonceLinks(responseDoc) {
  if (!responseDoc) {return;}
  const firstForm = responseDoc.querySelector('form[id] input[name="nonce"]');
  if (!firstForm) { console.warn('[refreshIndex] No nonce form found in response'); return; }
  const newNonce = firstForm.value;
  if (!newNonce) { console.warn('[refreshIndex] Empty nonce value in response'); return; }
  document.querySelectorAll('form[id] input[name="nonce"]').forEach(input => {
    if (input.value !== newNonce) {
      input.value = newNonce;
    }
  });
}

/**
 * Binds the toggle info click handler if not already attached.
 * Prevents duplicate event listeners by checking for 'listener' class.
 * @function bindToggle
 * @returns {void}
 */
function bindToggle() {
  if (toggle && !boundToggles.has(toggle)) {
    toggle.addEventListener("click", initToggleInfo);
    boundToggles.add(toggle);
  }
}

/**
 * Main refresh cycle function called on interval.
 * Refreshes tunnel status and ensures control bindings are active.
 * If control element is missing, retries after 500ms delay.
 * @function refreshIndex
 * @returns {void}
 */
function refreshIndex() {
  refreshTunnelStatus();
  if (!control) { setTimeout(refreshIndex, 500); return; }
  bindToggle();
  if (tunnelIndex && !tunnelIndex.classList.contains("listener")) {initTunnelControl();}
}

/**
 * Initializes tunnel control click handlers for start/stop/restart actions.
 * Attaches delegated click listener on the tunnel index for control buttons.
 * @function initTunnelControl
 * @returns {void}
 */
function initTunnelControl() {
  if (!tunnelIndex || tunnelControlListenerAttached) return;
  tunnelControlListenerAttached = true;

  tunnelIndex.addEventListener("click", async event => {
    // A click can land on a node that has no closest() at all (a text node in a
    // replaced cell), and one throw here kills the listener for every later
    // click as well.
    const target = event.target?.closest?.("button[name='action']");
    if (target && target.classList.contains("control") && !target.classList.contains("create") && !target.classList.contains("preview")) {
      event.preventDefault();
      const formId = target.getAttribute("form");
      const form = document.getElementById(formId);
      if (!form) {
        console.warn(`[refreshIndex] Form not found: ${formId}`);
        showError(`Error: Form "${formId}" not found`);
        return;
      }
      await tunnelControl(form, target.value);
    }
  });
}

/**
 * The value of a form's hidden input, or the empty string when the form does not
 * carry one. A page rendered while the tunnel manager was still starting can
 * hold a form whose inputs were not written, and reading through a missing one
 * throws and loses which field was the problem.
 *
 * @function fieldValue
 * @param {HTMLFormElement} form - form to read
 * @param {string} name - the input's name attribute
 * @returns {string} the value, empty when there is no such input
 */
function fieldValue(form, name) {
  const input = form.querySelector(`input[name="${name}"]`);
  return input ? input.value : "";
}

/**
 * Executes a tunnel control action via POST and updates the UI.
 * @async
 * @function tunnelControl
 * @param {HTMLFormElement} form - The form element containing action parameters
 * @param {string} action - The action value from the clicked button
 * @returns {Promise<void>}
 */
async function tunnelControl(form, action) {
  try {
    const url = new URL(form.getAttribute("action"), window.location.href).href;
    const nonce = fieldValue(form, "nonce");
    const tunnel = fieldValue(form, "tunnel");
    if (!nonce || !tunnel) {
      const missing = nonce ? "tunnel" : "nonce";
      console.warn(`[refreshIndex] Form has no ${missing} input: ${form.id}`);
      showError(`Cannot ${action} this tunnel -> the form has no ${missing} field`);
      return;
    }
    const formParams = new URLSearchParams();
    formParams.set('nonce', nonce);
    formParams.set('tunnel', tunnel);
    formParams.set('action', action);

    const response = await fetch(url, {
      method: "POST",
      headers: { "Cache-Control": "no-cache" },
      credentials: 'same-origin',
      body: formParams
    });

    if (!response.ok) {
      const errorText = await response.text().catch(() => '');
      console.error(`[refreshIndex] Action failed: ${response.status} ${response.statusText}`, errorText);
      showError(`Server error ${response.status}: ${response.statusText}`);
      return;
    }

    const doc = new DOMParser().parseFromString(await response.text(), "text/html");
    const errorEl = doc.querySelector(".error");
    const messagesEl = doc.getElementById("tunnelMessages");

    if (errorEl && messages) {
      messages.innerHTML = errorEl.outerHTML;
    }
    if (messagesEl && messages) {
      messages.innerHTML = messagesEl.innerHTML;
    }

    if (errorEl && errorEl.textContent.includes("Invalid form submission")) {
      await refreshTunnelStatus();
      const freshForm = document.getElementById(form.id);
      if (!freshForm) {
        console.warn(`[refreshIndex] Fresh form not found after refresh: ${form.id}`);
        return;
      }
      const retryParams = new URLSearchParams(new FormData(freshForm));
      const retryResponse = await fetch(url, {
        method: "POST",
        headers: { "Cache-Control": "no-cache" },
        credentials: 'same-origin',
        body: retryParams
      });

      if (!retryResponse.ok) {
        showError(`Retry failed: ${retryResponse.status}`);
        return;
      }

      const retryDoc = new DOMParser().parseFromString(await retryResponse.text(), "text/html");
      updateNonceLinks(retryDoc);
      countServices();
      updateVolatile(retryDoc);
      return;
    }

    updateNonceLinks(doc);
    countServices();
    updateVolatile(doc);

  } catch (e) {
    console.error(e);
    showError(`Action failed: ${e.message || e}`);
  }
}

/**
 * Preloads an image into browser cache for faster subsequent display.
 * @function preloadImage
 * @param {string} url - The URL of the image to preload
 * @returns {void}
 * @example
 * preloadImage("/themes/console/dark/images/tunnelmanager.webp");
 */
function preloadImage(url) {
  const img = new Image();
  img.src = url;
}

// Preload image immediately for isDown display (before router potentially goes down)
if (safeTheme === "dark") {
  preloadImage("/themes/console/dark/images/tunnelmanager.webp");
}

/**
 * DOMContentLoaded handler that initializes service counting and bindings.
 * @listens DOMContentLoaded
 */
document.addEventListener("DOMContentLoaded", () => {
  countServices();
  if (toggle) { bindToggle(); }
  if (control) { initTunnelControl(); }

  setInterval(refreshIndex, 5000);
  refreshIndex();
});

/**
 * Window load handler that resizes iframe if page is embedded.
 * @listens load
 */
window.addEventListener("load", function () {
  if (window.self !== window.top) { resizeIframe(); }
});
