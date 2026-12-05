/**
 * @module sectionOffset
 * @file sectionOffset.js - Pure choice of which scroll offset a toggle may restore.
 * @description DOM-free decision extracted from toggleSections.js so it can be unit-tested under
 * Node (tools/test/js/pure) without a DOM implementation. Nothing here may touch document/window,
 * at module scope or inside any function, and nothing here may import a module that does.
 *
 * <p>Its own module, not another export of sectionRestore.js, for the reason recorded there:
 * the console serves these scripts immutable for a week with no build stamp in the URL, so a
 * browser holding the older sectionRestore.js would resolve a new export name to nothing and the
 * whole importing module would fail. A URL this change introduces cannot be in any cache.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * Chooses the offset a toggle section should return the reader to.
 *
 * <p>Activating a toggle scrolls the page first: the label's hidden checkbox is
 * focused and scrolled into view before the change event reaches the handler, so
 * the offset the handler reads is the browser's, not the reader's. Measured on a
 * live page: a reader at the top of the page clicked Create Torrent's label, the
 * browser moved them to 362px to reveal the checkbox, and collapsing the section
 * returned them to 362px - the bottom of the page - instead of the top. The
 * offset captured when the pointer went down predates that scroll, so it wins
 * while it is fresh; a keyboard activation captures nothing, and then the
 * current offset is the right answer because no scroll happened first.
 *
 * @param {?number} captured - the offset at pointer-down, in px; null when none was captured
 * @param {number} current - the window's offset when the toggle fired, in px
 * @param {number} ageMs - how long ago the capture was made, in ms
 * @param {number} maxAgeMs - the oldest capture still trusted, in ms
 * @returns {number} the offset to save, in px
 * @since 0.9.72+
 */
export function preferFreshOffset(captured, current, ageMs, maxAgeMs) {
  if (!Number.isFinite(captured)) {return Number.isFinite(current) ? current : 0;}
  if (!Number.isFinite(current)) {return captured;}
  if (!(ageMs >= 0) || !(maxAgeMs >= 0) || ageMs > maxAgeMs) {return current;}
  return captured;
}
