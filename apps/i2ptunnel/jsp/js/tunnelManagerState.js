/**
 * @module tunnelManagerState
 * @file tunnelManagerState.js - the decisions behind the two boxes the tunnel
 * manager can show, kept out of refreshIndex.js so they can be pinned without
 * a browser.
 *
 * The tunnel manager renders one box while its tunnels are not up yet
 * (#notReady, "Initializing Tunnel Manager&hellip;"), and refreshIndex.js adds a
 * second one (#down) when a poll cannot be answered. After a router restart both
 * were on screen at once and neither went away: the elements were looked up once
 * at script load, before either of them existed, so the lookups held null for the
 * rest of the page's life and the second box was never removed. The decisions
 * below are what keeps the two apart, and what decides how the frame holding the
 * page is resized when the box goes up and when it comes down.
 *
 * @license AGPL3 or later
 */

/** id of the box the server renders while the tunnels are not up yet. */
export const NOT_READY_ID = "notReady";

/** id of the box this script adds when a poll cannot be answered. */
export const DOWN_ID = "down";

/** id of the stylesheet that positions that box. */
export const OVERLAY_STYLE_ID = "isDownOverlay";

/** the body class that says the overlay is up. */
export const DOWN_CLASS = "isDown";

/** The box's text when the router itself is not answering. */
export const DOWN_TEXT = "Router is down";

/** id of the frame the console embeds this page in (tunnelmanager.jsp). */
export const FRAME_ID = "i2ptunnelframe";

/** How the frame's height is being changed: report a height, or ask to measure. */
export const REPORT_HEIGHT = "report";

/** How the frame's height is being changed: report a height, or ask to measure. */
export const REQUEST_MEASURE = "request";

/**
 * Which text the box should carry.
 *
 * A poll that goes unanswered while the page still shows "Initializing Tunnel
 * Manager&hellip;" is the tunnel manager coming up, not the router being down,
 * and claiming otherwise sends the operator off to look at the wrong thing. The
 * server's own wording is passed in, so the box stays translated and says the
 * same thing in both states.
 *
 * @param {boolean} initializing - true while the page shows the not-ready box
 * @param {string} notReadyText - the server's own text for that box, empty when
 *                                there is none
 * @returns {string} the text to show
 */
export function overlayText(initializing, notReadyText) {
  return initializing && notReadyText ? notReadyText : DOWN_TEXT;
}

/**
 * Should the page be reloaded outright?
 *
 * True when the page still shows the not-ready box and the response no longer
 * does: the tunnel manager is back up, and the tunnel tables, the per-tunnel
 * forms and the nonces in them were never rendered, so patching the old page
 * cannot build them.
 *
 * @param {boolean} localInitializing - the page shows the not-ready box
 * @param {boolean} responseInitializing - the response shows it too
 * @returns {boolean} true to reload the whole page
 */
export function shouldHardReload(localInitializing, responseInitializing) {
  return localInitializing && !responseInitializing;
}

/**
 * Should the overlay be armed?
 *
 * The body class is the state. A box left over from an earlier outage must not
 * suppress a new one: the class came off when a poll succeeded while the box did
 * not go with it, which is how a stale box ended up sitting on the page with no
 * overlay behind it and no way to clear it.
 *
 * @param {boolean} isDownClass - the body carries the down class
 * @returns {boolean} true to arm the overlay
 */
export function shouldArmOverlay(isDownClass) {
  return !isDownClass;
}

/**
 * How to get the host page to change this frame's height.
 *
 * While the overlay is up this frame has paused auto-resizing, so that the
 * empty page under it cannot shrink the frame to nothing - and the host ignores
 * a re-measure request from a paused frame (initResizer.js passes it to
 * iFrameResizer.resize(), which returns without acting). So while paused the
 * only way to move the frame is to report a height of our own; the request that
 * works the rest of the time does nothing at exactly the moment the frame most
 * needs resizing.
 *
 * @param {boolean} paused - true while auto-resize is paused for the overlay
 * @returns {"report"|"request"} REPORT_HEIGHT to send a height, REQUEST_MEASURE
 *                                to have the host measure the content
 */
export function resizeAction(paused) {
  return paused ? REPORT_HEIGHT : REQUEST_MEASURE;
}

/**
 * The height to report for the frame while the overlay is up.
 *
 * The frame cannot be measured for this: its height is the thing that collapsed,
 * so measuring it reports the collapse back and the box stays cropped. The
 * console's content box is what the overlay is meant to fill, and the viewport
 * is the fallback for a page that is not embedded in that box at all.
 *
 * @param {number} boxHeight - the console's content box, in pixels, 0 when absent
 * @param {number} viewportHeight - this page's viewport, in pixels
 * @returns {number} the height to report, 0 when nothing measurable was found
 */
export function overlayHeight(boxHeight, viewportHeight) {
  const box = Number.isFinite(boxHeight) ? boxHeight : 0;
  const viewport = Number.isFinite(viewportHeight) ? viewportHeight : 0;
  return Math.max(box, viewport);
}
