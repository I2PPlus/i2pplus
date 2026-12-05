/**
 * Tier-1 unit tests for the scroll placement when a toggle section collapses —
 * the decision in sectionRestore.js sectionRestoreTarget(), no DOM.
 *
 * The rule under test: the offset the reader was at when the section opened is
 * where the page goes back to, clamped to what the document allows once the
 * section's height is gone, and a page already at that offset is not moved.
 *
 * The defect this replaces asked for the saved offset with an animated scroll
 * while the document had already lost the section's height in the same frame:
 * on a live page a reader at 300 px came back at 332 px, and one at the top of
 * the page came back at 362 px — the bottom — because the animation was cut
 * short by the shorter document.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { sectionRestoreTarget } from "../../../../apps/i2psnark/res/js/sectionRestore.js";

/** Viewport height used by most cases — a typical console window. */
const VIEW = 720;

test("a saved offset the collapsed document still allows is restored exactly", () => {
  // the live case: reader at 300, section open, document 1,864 px tall,
  // collapsed to 1,082 px, so 362 px is the most the page can be scrolled
  assert.equal(sectionRestoreTarget(300, 1082 - VIEW, 1006), 300);
  assert.equal(sectionRestoreTarget(120, 5000 - VIEW, 1006), 120, "a long page has room to spare");
});

test("a saved offset the collapsed document cannot reach is clamped to its limit", () => {
  // the section was the last thing on the page: closing it leaves nothing below
  assert.equal(sectionRestoreTarget(1006, 1082 - VIEW, 1006), 362);
  assert.equal(sectionRestoreTarget(5000, 0, 5000), 0, "a document no taller than the window");
});

test("a page already at the offset is left alone", () => {
  assert.equal(sectionRestoreTarget(300, 1082 - VIEW, 300), null);
  assert.equal(sectionRestoreTarget(900, 1082 - VIEW, 362), null, "clamped to the limit it is already at");
  assert.equal(sectionRestoreTarget(0, 1082 - VIEW, 0), null, "the top of the page");
});

test("a saved offset at or below the top restores the top", () => {
  assert.equal(sectionRestoreTarget(0, 4000 - VIEW, 1006), 0);
  assert.equal(sectionRestoreTarget(-40, 4000 - VIEW, 1006), 0, "a negative offset is the top");
});

test("a document shorter than the window has no scroll range, so the top is the only target", () => {
  assert.equal(sectionRestoreTarget(300, VIEW - 1082, 1006), 0);
  assert.equal(sectionRestoreTarget(300, 0, 1006), 0);
});

test("an offset that is not a number restores nothing rather than jumping", () => {
  assert.equal(sectionRestoreTarget(undefined, 362, 1006), null);
  assert.equal(sectionRestoreTarget(NaN, 362, 1006), null);
  assert.equal(sectionRestoreTarget(300, undefined, 1006), null);
  assert.equal(sectionRestoreTarget(300, 362, undefined), null);
  assert.equal(sectionRestoreTarget(300, Infinity, 1006), null);
});

test("the clamp is applied before the no-move test, not after", () => {
  // saved 900, limit 362, sitting at 362: asking for 900 would move the page
  // away from where the clamp puts it, which is where the reader is
  assert.equal(sectionRestoreTarget(900, 362, 362), null);
  assert.equal(sectionRestoreTarget(900, 362, 300), 362);
});
