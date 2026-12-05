/**
 * @module sectionRestore
 * @file sectionRestore.js - Pure scroll placement when a toggle section collapses.
 * @description DOM-free decision extracted from toggleSections.js so it can be unit-tested under
 * Node (tools/test/js/pure) without a DOM implementation. Nothing here may touch document/window,
 * at module scope or inside any function, and nothing here may import a module that does.
 *
 * <p>Its own module, not another export of sectionScroll.js, for the reason that file records:
 * the console serves these scripts immutable for a week with no build stamp in the URL, so a
 * browser holding the older sectionScroll.js would resolve a new export name to nothing and the
 * whole importing module would fail. A URL this change introduces cannot be in any cache.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * Decides where to put the page when a collapsible section closes.
 *
 * <p>The offset to restore was captured while the section was open, so the
 * document it belongs to was taller than the one now on screen: collapsing the
 * section removes its height in the same frame the restore runs in. An offset
 * past what the shortened document allows cannot be reached at all - the
 * browser stops at its own limit, and a scroll animated toward an unreachable
 * offset stops short of it by however far the limit fell. So the saved offset is
 * clamped to the current limit before it is asked for, and a page already at the
 * clamped offset is left alone rather than scrolled to where it already is.
 *
 * @param {number} savedY - the offset the reader was at when the section opened, in px
 * @param {number} maxScroll - how far the document can be scrolled now, in px;
 *                             the height it has after the section collapsed
 * @param {number} currentScroll - the window's current scroll offset, in px
 * @returns {?number} the offset to scroll to, or null when no move is needed
 * @since 0.9.72+
 */
export function sectionRestoreTarget(savedY, maxScroll, currentScroll) {
  if (!Number.isFinite(savedY) || !Number.isFinite(maxScroll) || !Number.isFinite(currentScroll)) {
    return null;
  }
  const limit = maxScroll > 0 ? maxScroll : 0;
  const target = savedY > 0 ? (savedY < limit ? savedY : limit) : 0;
  // Already there: asking for the offset the window holds still moves the page,
  // and the move is visible even though it goes nowhere.
  if (Math.abs(target - currentScroll) < 1) {return null;}
  return target;
}
