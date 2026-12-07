/**
 * Tier-2 contract tests for the tracker and filter configuration panels of
 * apps/i2psnark/res/js/toggleConfigs.js, run against linkedom plus the harness
 * browser shim (no browser needed).
 *
 * These pin the placement the two panels share with the torrent pages' collapsible
 * sections: an expanded panel is brought wholly into the window that actually
 * scrolls, its title at the top of it, and a panel the reader can already see is
 * not moved at all. The behaviour under test used to be a scroll of this file's
 * own - centring the title, which moves the page down when the title sits low and
 * leaves the panel's last rows below the fold, measured on a live page as a 22-row
 * tracker table whose bottom half was never reachable.
 *
 * The shim's window is shared across the whole in-process suite, and other suites
 * replace globalThis.document with their own, so this file works against
 * window.document throughout - the document the module reaches through the window
 * it scrolls - and pins that window's self-references rather than trusting them.
 *
 * @license AGPL3 or later
 */

import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { parseHTML } from "linkedom";
import { installBrowserShim } from "../helpers/browserShim.js";

// installed at load so capture() can read the window the tests replace
installBrowserShim();

const MODULE = "../../../../apps/i2psnark/res/js/toggleConfigs.js";

/** The two panels as I2PSnarkConfigure renders them, tables hidden by attribute. */
const PANELS = `
  <div class="configPanel" id="fileFilter"><div class="snarkConfig">
    <span id="filtersTitle" class="configTitle expanded">Torrent Create File Filtering</span>
    <table id="filterconfig" hidden><tr><td>filter</td></tr></table>
  </div></div>
  <div class="configPanel" id="trackers"><div class="snarkConfig">
    <span id="trackersTitle" class="configTitle expanded">Trackers</span>
    <table id="trackerconfig" hidden><tr><td>tracker</td></tr></table>
  </div></div>`;

/** Viewport height used by every case - the window the console renders this page at. */
const VIEW = 720;

/**
 * Replaces a window or document metric. linkedom defines some of these as getters,
 * so a plain assignment is ignored and the module would then measure a viewport of
 * no height and place nothing.
 *
 * @param {Object} target - the object to redefine
 * @param {string} name - the metric to replace
 * @param {number} value - the value it should report
 * @returns {void}
 */
function define(target, name, value) {
  Object.defineProperty(target, name, {value, configurable: true});
}

/**
 * The properties this file replaces, on the objects the shim shares with every other
 * suite in the same process. Each is captured before a test and put back after it:
 * a synchronous setTimeout left in place reorders another suite's awaits, and a
 * document left pointing at this page's makes its lookups miss.
 *
 * @type {Array<Array>}
 */
let snapshot = [];

/**
 * Captures the current descriptors of everything load() writes.
 *
 * @returns {void}
 */
function capture() {
  const targets = [[globalThis, "document"], [globalThis, "requestAnimationFrame"],
                   [globalThis, "setTimeout"], [window, "innerHeight"], [window, "scrollY"],
                   [window, "pageYOffset"], [window, "self"], [window, "top"], [window, "parent"],
                   [window, "window"], [window, "document"], [window, "visualViewport"],
                   [window, "scrollTo"], [window, "postMessage"],
                   [window.document.documentElement, "scrollHeight"],
                   [window.document.body, "innerHTML"],
                   [window.document.documentElement, "className"]];
  snapshot = targets.map(([target, name]) => [target, name, Object.getOwnPropertyDescriptor(target, name)]);
}

/**
 * Puts every captured property back, including deleting the ones this file added.
 *
 * @returns {void}
 */
function release() {
  for (const [target, name, desc] of snapshot) {
    if (desc === undefined) {delete target[name];}
    else {Object.defineProperty(target, name, desc);}
  }
  snapshot = [];
}

beforeEach(capture);
afterEach(release);

/**
 * Loads one fresh copy of the module against a configure page, with the geometry
 * and the scroll and postMessage calls under our control.
 *
 * linkedom gives no layout, so every measurement the module takes is stubbed here,
 * and the shim's never-firing timers are replaced with synchronous ones so the
 * placement that waits for layout runs during the test.
 *
 * @param {{iframed?: boolean, frameTop?: number, titleTop?: number, panelHeight?: number,
 *         scrollY?: number, docHeight?: number}} geom - the page's shape
 * @returns {Promise<{scrolls: Object[], messages: Object[], title: Element,
 *                    table: Element}>} the recorders and the tracker panel's nodes
 */
async function load(geom) {
  installBrowserShim();
  const doc = window.document;
  // other suites leave globalThis.document pointing at their own; the module reads
  // the document through the window it scrolls, so make them one document
  define(globalThis, "document", doc);

  const {document: fresh} = parseHTML(`<!DOCTYPE HTML><html><body>${PANELS}</body></html>`);
  doc.body.innerHTML = fresh.body.innerHTML;
  doc.documentElement.classList.toggle("iframed", geom.iframed === true);

  if (geom.iframed === true) {
    doc.body.insertAdjacentHTML("afterbegin", '<iframe id="i2psnarkframe"></iframe>');
  }

  const title = doc.getElementById("trackersTitle");
  const table = doc.getElementById("trackerconfig");
  const panel = doc.getElementById("trackers");
  title.getBoundingClientRect = () => ({top: geom.titleTop, bottom: geom.titleTop + 24, height: 24});
  panel.getBoundingClientRect = () => ({top: geom.titleTop, bottom: geom.titleTop + geom.panelHeight,
                                        height: geom.panelHeight});
  if (geom.iframed === true) {
    const frame = doc.getElementById("i2psnarkframe");
    frame.getBoundingClientRect = () => ({top: geom.frameTop, bottom: geom.frameTop + 600, height: 600});
  }

  define(window, "innerHeight", VIEW);
  define(window, "scrollY", geom.scrollY);
  define(window, "pageYOffset", geom.scrollY);
  define(doc.documentElement, "scrollHeight", geom.docHeight);
  // linkedom's window.self and window.top are distinct objects, which would make
  // every case look embedded, and another suite may have left a visualViewport
  // stub with no height on this window
  define(window, "self", window);
  define(window, "top", geom.iframed === true ? {} : window);
  define(window, "parent", window);
  define(window, "window", window);
  define(window, "document", doc);
  define(window, "visualViewport", undefined);

  const scrolls = [];
  const messages = [];
  window.scrollTo = (options) => {scrolls.push(options);};
  window.postMessage = (message) => {messages.push(message);};
  // the shim records timers and never runs them; the placement waits on two frames
  globalThis.requestAnimationFrame = (cb) => {cb(); return 0;};
  globalThis.setTimeout = (cb) => {cb(); return 0;};

  await import(`${MODULE}?case=${Math.random()}`);
  return {scrolls, messages, title, table};
}

/**
 * Clicks the tracker panel's title the way a reader does - a bubbling click on the
 * span, handled by the listener the module put on the panel.
 *
 * @param {Element} title - the panel title
 * @returns {void}
 */
function click(title) {
  title.dispatchEvent(new window.Event("click", {bubbles: true, cancelable: true}));
}

test("expanding the tracker panel scrolls up to its title, not down to its middle", async () => {
  // the live shape: title at 1189 of a 1234px page, the 22-row table 740px tall
  const {scrolls, title, table} = await load({titleTop: 1189.6, panelHeight: 740,
                                              scrollY: 0, docHeight: 1930});
  click(title);
  assert.equal(table.style.display, "table", "the table is shown");
  assert.equal(title.classList.contains("expanded"), true, "and the title says so");
  assert.equal(scrolls.length, 1, "one scroll, not a scroll plus a follow-up");
  assert.equal(scrolls[0].top, 1181.6, "the title sits TOP_MARGIN below the viewport top, " +
               "where the old centring put it at 1181.6 - 360 further down the page than it was");
  assert.equal(scrolls[0].behavior, "smooth");
});

test("a panel already wholly inside the viewport is not moved at all", async () => {
  const {scrolls, title, table} = await load({titleTop: 100, panelHeight: 400,
                                              scrollY: 0, docHeight: 1200});
  click(title);
  assert.equal(table.style.display, "table", "the panel still opens");
  assert.equal(scrolls.length, 0, "and the page stays where the reader put it");
});

test("a panel taller than the viewport gets its title as far up as the page allows", async () => {
  // 1,400px of tracker table in a 720px window: no placement shows all of it
  const {scrolls, title} = await load({titleTop: 900, panelHeight: 1400,
                                       scrollY: 0, docHeight: 2300});
  click(title);
  assert.equal(scrolls.length, 1);
  assert.equal(scrolls[0].top, 892);
});

test("hosted, the panel is placed in the host page's document and the frame is re-measured", async () => {
  // the console's shape: this page sits 400px into the host document, and the host
  // is the window with the scroll range
  const {scrolls, messages, title} = await load({iframed: true, frameTop: 400, titleTop: 789.6,
                                                 panelHeight: 740, scrollY: 0, docHeight: 2300});
  click(title);
  assert.equal(messages.length, 1, "the frame is asked to grow to the expanded panel");
  assert.equal(messages[0].command, "resize");
  assert.equal(messages[0].iframeId, "i2psnarkframe");
  assert.equal(scrolls.length, 1, "and the host, not this page, is scrolled");
  // 400 frame offset + 789.6 title offset - the 8px margin
  assert.equal(scrolls[0].top, 1181.6);
});

test("collapsing hides the table and asks for the frame to shrink, moving nothing", async () => {
  const {scrolls, messages, title, table} = await load({iframed: true, frameTop: 400, titleTop: 789.6,
                                                        panelHeight: 740, scrollY: 0, docHeight: 2300});
  click(title);
  const afterExpand = scrolls.length;
  click(title);
  assert.equal(table.style.display, "none", "the table is hidden again");
  assert.equal(title.classList.contains("expanded"), false, "and the title agrees");
  assert.equal(scrolls.length, afterExpand, "collapsing scrolls nothing");
  assert.equal(messages.length, 2, "both passes ask the host to re-measure the frame");
});

test("the titles start marked collapsed, matching the hidden tables", async () => {
  const {title} = await load({titleTop: 100, panelHeight: 400, scrollY: 0, docHeight: 1200});
  // the markup ships class="configTitle expanded" for the no-scripting case
  assert.equal(title.classList.contains("expanded"), false);
});
