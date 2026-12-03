/**
 * Tier-2 pure tests for the decisions behind the tunnel manager's two boxes
 * (apps/i2ptunnel/jsp/js/refreshIndex.js), which are kept in
 * tunnelManagerState.js so they can be pinned without a browser.
 *
 * These pin what stopped holding after a router restart: the page renders one
 * box while the tunnel manager is starting and the script adds a second when a
 * poll goes unanswered, and both stayed on screen at once with neither ever
 * coming off. The overlay has to say what is actually not up rather than
 * "Router is down" over a page that already says the tunnel manager is starting;
 * the page has to be reloaded outright when the tunnel manager comes back,
 * because the tables, the per-tunnel forms and their nonces were never rendered
 * on the page being patched; and a box left over from an earlier outage must
 * neither suppress the next overlay nor survive it.
 *
 * The last two cases read refreshIndex.js itself, because the defect was a
 * handle to the box taken at script load and a stylesheet rule that styled the
 * box whether or not the overlay was up - neither of which is visible from the
 * decisions alone.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

import {
  DOWN_CLASS,
  DOWN_ID,
  DOWN_TEXT,
  FRAME_ID,
  NOT_READY_ID,
  OVERLAY_STYLE_ID,
  REPORT_HEIGHT,
  REQUEST_MEASURE,
  overlayHeight,
  overlayText,
  resizeAction,
  shouldArmOverlay,
  shouldHardReload,
} from "../../../../apps/i2ptunnel/jsp/js/tunnelManagerState.js";

/** The script these decisions are wired into. */
const SCRIPT = new URL(
  "../../../../apps/i2ptunnel/jsp/js/refreshIndex.js", import.meta.url);

/** The page's own wording, as index.jsp renders it. */
const INITIALIZING = "Initializing Tunnel Manager\u2026";

test("the overlay repeats the page's wording while the tunnel manager is starting", () => {
  assert.equal(overlayText(true, INITIALIZING), INITIALIZING);
});

test("the overlay says the router is down only when nothing else is reported", () => {
  assert.equal(overlayText(false, INITIALIZING), DOWN_TEXT);
  // Nothing on the page to quote, so the generic wording is all there is.
  assert.equal(overlayText(true, ""), DOWN_TEXT);
  assert.equal(overlayText(false, ""), DOWN_TEXT);
});

test("the page reloads when the tunnel manager comes back under it", () => {
  // The box is on the page and gone from the response: the tunnel tables, the
  // per-tunnel forms and the nonces in them were never rendered here.
  assert.equal(shouldHardReload(true, false), true);
});

test("the page is not reloaded for any other combination", () => {
  // Still starting: patch the text, do not reload on every poll.
  assert.equal(shouldHardReload(true, true), false);
  // Never was, still isn't.
  assert.equal(shouldHardReload(false, false), false);
  // The tunnel manager went away under a rendered page: patch in the box.
  assert.equal(shouldHardReload(false, true), false);
});

test("the overlay arms whenever the page is not already showing it", () => {
  // A box left over from an earlier outage must not suppress this one.
  assert.equal(shouldArmOverlay(false), true);
  assert.equal(shouldArmOverlay(true), false);
});

test("the ids and the class are the ones the page and the script share", async () => {
  assert.equal(NOT_READY_ID, "notReady");
  assert.equal(DOWN_ID, "down");
  assert.equal(OVERLAY_STYLE_ID, "isDownOverlay");
  assert.equal(DOWN_CLASS, "isDown");
  const jsp = await readFile(
    new URL("../../../../apps/i2ptunnel/jsp/index.jsp", import.meta.url), "utf8");
  assert.match(jsp, new RegExp(`<div id=${NOT_READY_ID} class=notReady>`));
  // The frame id is how the host page finds the frame to resize, and how the
  // host's listener decides a message is for this frame and not another.
  const host = await readFile(
    new URL("../../../../apps/routerconsole/jsp/tunnelmanager.jsp", import.meta.url), "utf8");
  assert.match(host, new RegExp(`<iframe id=${FRAME_ID}[ >]`));
  assert.match(host, new RegExp(`initResizer\\("${FRAME_ID}"\\)`));
});

test("a paused frame reports its own height, a running one asks to be measured", () => {
  // The host hands a re-measure request to iFrameResizer.resize(), which returns
  // without acting while the frame has paused auto-resizing - so the request
  // that works the rest of the time does nothing at the moment the down overlay
  // needs the frame to grow.
  assert.equal(resizeAction(true), REPORT_HEIGHT);
  assert.equal(resizeAction(false), REQUEST_MEASURE);
});

test("the height reported for the overlay is not the collapsed frame", () => {
  // The host's content box is what the overlay is meant to fill.
  assert.equal(overlayHeight(900, 700), 900);
  // No box on the host page: the viewport is all there is to size against.
  assert.equal(overlayHeight(0, 700), 700);
  assert.equal(overlayHeight(undefined, 700), 700);
  assert.equal(overlayHeight(null, 700), 700);
  assert.equal(overlayHeight(Number.NaN, 700), 700);
  // Nothing measurable at all: 0, which the caller reports as nothing rather
  // than latching a zero-height frame - the collapse this is meant to undo.
  assert.equal(overlayHeight(0, 0), 0);
  assert.equal(overlayHeight(undefined, undefined), 0);
});

test("the frame is resized in the same pass that flips the auto-resize pause", async () => {
  const src = await readFile(SCRIPT, "utf8");
  for (const flip of ["autoResize(false)", "autoResize(true)"]) {
    const sites = [...src.matchAll(new RegExp(flip.replace(/[()]/g, "\\$&"), "g"))];
    assert.ok(sites.length > 0, `${flip} never happens`);
    for (const site of sites) {
      const following = src.slice(site.index, site.index + 600);
      assert.match(
        following, /resizeIframe\(\{immediate: true\}\)/,
        `${flip} leaves the frame at the height it had before the state changed`);
    }
  }
});

test("the resize request names the frame by the shared id, not a copy", async () => {
  const src = await readFile(SCRIPT, "utf8");
  assert.match(src, /iframeId:\s*FRAME_ID/);
  assert.doesNotMatch(src, /iframeId:\s*["']i2ptunnelframe["']/);
});

test("the parent origin is declared before anything posts to it", async () => {
  const src = await readFile(SCRIPT, "utf8");
  // The page posts 'actionComplete' to the parent while the module is still
  // evaluating, and a const declared below that post is in its temporal dead
  // zone there: the reference throws, and the rest of the module - the refresh
  // loop, the tunnel controls, the overlay - never runs at all.
  const first = src.indexOf("parentOrigin");
  assert.ok(first >= 0, "no parentOrigin in the script");
  const line = src.slice(0, first).split("\n").pop();
  assert.match(line, /\b(?:const|let|var)\s+$/,
    `parentOrigin is used before it is declared: ${line.trim()}`);
  // Read in a try: a cross-origin parent throws on the property access instead
  // of handing back undefined, and optional chaining does not catch a throw.
  assert.match(src, /try\s*\{[^}]*window\.parent\.location\.origin/s);
});

test("the box is looked up when needed, never captured at script load", async () => {
  const src = await readFile(SCRIPT, "utf8");
  // A handle taken at load is null for the rest of the page's life, because
  // neither box exists yet when the module runs - so neither was ever removed.
  const handles = "(?:DOWN_ID|NOT_READY_ID|OVERLAY_STYLE_ID|\"down\"|\"notReady\"|\"isDownOverlay\")";
  const pattern = new RegExp(
    `^const\\s+\\w+\\s*=\\s*document\\.(?:getElementById|head\\.querySelector)\\([^)]*${handles}`, "gmi");
  const captured = src.match(pattern) || [];
  assert.deepEqual(captured, [], `handles taken at load: ${captured.join(", ")}`);
});

test("the overlay stylesheet styles the box only while the overlay is up", async () => {
  const src = await readFile(SCRIPT, "utf8");
  // A bare "#down" rule kept a leftover box fixed, centered and on top after
  // the class that put it there had come off - the second box on the page.
  assert.doesNotMatch(src, /,\s*#(?:down|isDownOverlay)\s*[,{]/);
  assert.match(src, /body\." \+ DOWN_CLASS \+ " #" \+ DOWN_ID \+ "\{/);
});
