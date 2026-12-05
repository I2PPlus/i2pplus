/**
 * Tier-1 unit tests for the scroll placement of an expanded toggle section —
 * the decision in sectionScroll.js sectionScrollTarget(), no DOM.
 *
 * The rule under test: a section that fits the viewport is brought wholly into
 * it, a section taller than the viewport gets its toggle placed as far up as the
 * page allows, and a section the reader can already see is not moved at all.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { sectionScrollTarget } from "../../../../apps/i2psnark/res/js/sectionScroll.js";

/** Viewport height used by most cases — a typical console window. */
const VIEW = 720;
/** Scroll offset used by the cases that start mid-page. */
const AT = 1000;

test("a section already wholly inside the viewport is not moved", () => {
  assert.equal(sectionScrollTarget(AT + 100, 400, VIEW, AT), null);
  assert.equal(sectionScrollTarget(AT, 400, VIEW, AT), null, "flush with the top still counts as visible");
  assert.equal(sectionScrollTarget(AT + 20, VIEW - 20, VIEW, AT), null, "flush with the bottom too");
});

test("a section below the fold is brought wholly into the viewport", () => {
  // top at 1600, 400 tall, viewport 720 starting at 1000: wholly off screen
  assert.equal(sectionScrollTarget(1600, 400, VIEW, AT), 1592);
  // top inside, bottom overhanging: still moved, or the form's last rows are unreachable
  assert.equal(sectionScrollTarget(AT + 600, 400, VIEW, AT), AT + 592);
});

test("a section taller than the viewport gets its toggle as far up as possible", () => {
  // the files table of a large torrent: no placement shows all of it, so the
  // toggle goes to the top and the reader scrolls the rest
  assert.equal(sectionScrollTarget(1600, 4000, VIEW, AT), 1592);
  assert.equal(sectionScrollTarget(AT + 50, 4000, VIEW, AT), AT + 42);
});

test("a section scrolled past above the viewport is scrolled back to it", () => {
  assert.equal(sectionScrollTarget(400, 300, VIEW, AT), 392);
});

test("no move is made when the page already sits at the placement the rule asks for", () => {
  assert.equal(sectionScrollTarget(AT + 8, 4000, VIEW, AT), null);
  assert.equal(sectionScrollTarget(AT + 8, 4000, VIEW, AT, 8), null);
});

test("the target never goes below the top of the document", () => {
  assert.equal(sectionScrollTarget(3, 900, VIEW, 0), 0, "taller than the viewport, so it is placed, at 0");
  assert.equal(sectionScrollTarget(0, 4000, VIEW, 0), 0);
});

test("the margin is honoured, including a margin of none", () => {
  assert.equal(sectionScrollTarget(1600, 400, VIEW, AT, 40), 1560);
  assert.equal(sectionScrollTarget(1600, 400, VIEW, AT, 0), 1600);
});

test("degenerate measurements ask for no move rather than a scroll to zero", () => {
  assert.equal(sectionScrollTarget(1600, 0, VIEW, AT), null, "a collapsed section has nothing to show");
  assert.equal(sectionScrollTarget(1600, -5, VIEW, AT), null);
  assert.equal(sectionScrollTarget(1600, 400, 0, AT), null, "an unmeasurable viewport");
  assert.equal(sectionScrollTarget(1600, NaN, VIEW, AT), null);
  assert.equal(sectionScrollTarget(NaN, 400, VIEW, AT), null);
});

test("a section exactly as tall as the viewport is treated as fitting", () => {
  assert.equal(sectionScrollTarget(AT + 100, VIEW, VIEW, AT), AT + 92);
  assert.equal(sectionScrollTarget(AT, VIEW, VIEW, AT), null);
});
