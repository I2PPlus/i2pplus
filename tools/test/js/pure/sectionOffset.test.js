/**
 * Tier-1 unit tests for which scroll offset a toggle section may restore — the
 * decision in sectionOffset.js preferFreshOffset(), no DOM.
 *
 * The rule under test: the offset captured when the pointer went down wins while
 * it is fresh, because activating a toggle scrolls the page to reveal the hidden
 * checkbox before the change handler runs; anything else falls back to the offset
 * the handler sees. On a live page a reader at the top clicked Create Torrent's
 * label, the browser moved them to 362px to activate the checkbox, and the
 * collapse returned them to 362px instead of the top.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { preferFreshOffset } from "../../../../apps/i2psnark/res/js/sectionOffset.js";

/** How old a capture may be and still be trusted, in ms — the page's own value. */
const MAX_AGE = 1500;

test("a fresh capture wins over the offset the handler sees", () => {
  // the live case: reader at the top, browser scrolled to 362 to activate the box
  assert.equal(preferFreshOffset(0, 362, 12, MAX_AGE), 0);
  assert.equal(preferFreshOffset(300, 1006, 400, MAX_AGE), 300, "a mid-page reader");
});

test("a capture of the top of the page is a capture, not a missing value", () => {
  assert.equal(preferFreshOffset(0, 362, 0, MAX_AGE), 0, "zero age, zero offset");
  assert.notEqual(preferFreshOffset(0, 362, 0, MAX_AGE), 362, "0 must not fall through");
});

test("a capture older than the limit is dropped", () => {
  assert.equal(preferFreshOffset(0, 362, MAX_AGE + 1, MAX_AGE), 362);
  assert.equal(preferFreshOffset(0, 362, 60000, MAX_AGE), 362, "a click that never fired a change");
});

test("the limit itself is still trusted", () => {
  assert.equal(preferFreshOffset(0, 362, MAX_AGE, MAX_AGE), 0);
});

test("no capture falls back to the current offset", () => {
  assert.equal(preferFreshOffset(null, 362, -1, MAX_AGE), 362, "keyboard activation");
  assert.equal(preferFreshOffset(undefined, 0, -1, MAX_AGE), 0);
});

test("a negative or missing age is not a fresh capture", () => {
  assert.equal(preferFreshOffset(0, 362, -1, MAX_AGE), 362, "clock skew or no capture");
  assert.equal(preferFreshOffset(0, 362, NaN, MAX_AGE), 362);
  assert.equal(preferFreshOffset(0, 362, 10, NaN), 362, "a broken limit falls back too");
});

test("a non-finite offset never reaches the page", () => {
  assert.equal(preferFreshOffset(120, NaN, 10, MAX_AGE), 120, "a capture still works");
  assert.equal(preferFreshOffset(NaN, 362, 10, MAX_AGE), 362);
  assert.equal(preferFreshOffset(null, undefined, 10, MAX_AGE), 0, "nothing usable is the top");
  assert.equal(preferFreshOffset(Infinity, 362, 10, MAX_AGE), 362);
});
