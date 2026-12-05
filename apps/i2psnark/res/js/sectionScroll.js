/**
 * @module sectionScroll
 * @file sectionScroll.js - Pure scroll placement for an expanded toggle section.
 * @description DOM-free decision extracted from toggleSections.js so it can be unit-tested under
 * Node (tools/test/js/pure) without a DOM implementation. Nothing here may touch document/window,
 * at module scope or inside any function, and nothing here may import a module that does.
 *
 * <p>It is its own module rather than another export of uiLogic.js for one reason that is not
 * visible in the source: the console serves these scripts immutable for a week and their URLs
 * carry no build stamp, so a browser that fetched uiLogic.js before this change keeps the copy
 * without the new export, and a static import of a name it does not provide fails the whole
 * module - the feature would be absent, not merely wrong. A URL this change introduces cannot be
 * in any cache, so the pair is always fresh together.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * Decides where to scroll so an expanded toggle section can be read.
 *
 * <p>Two cases, one rule between them. A section that fits the viewport is
 * brought entirely into it; a section taller than the viewport cannot fit, so
 * its toggle is put as far up as the page allows and the reader scrolls the
 * rest. Both are the same move — align the toggle with the top of the viewport
 * — and the difference is only whether a move is needed at all: a section
 * already wholly inside the viewport is left exactly where it is, because
 * moving the page for a section the reader can already see is the jank this
 * replaces.
 *
 * <p>All coordinates are in the document of the window that actually scrolls,
 * which is not always the window the section lives in: the console hosts these
 * pages in an iframe sized to its content, so the inner window has no scroll
 * range and the parent is the scroller.
 *
 * @param {number} anchorTop - the section's toggle, in document coordinates of
 *                             the scrolling window; the section's content
 *                             begins here, so this is also the section's top
 * @param {number} sectionHeight - the section's height once expanded, in px
 * @param {number} viewportHeight - the scrolling window's viewport height, in px
 * @param {number} currentScroll - the scrolling window's current scroll offset, in px
 * @param {number} [margin] - how far below the viewport top the toggle is placed,
 *                            so it is not flush against the edge; defaults to 8
 * @returns {?number} the scroll offset to apply, or null when no move is needed
 * @since 0.9.72+
 */
export function sectionScrollTarget(anchorTop, sectionHeight, viewportHeight, currentScroll, margin = 8) {
  if (!Number.isFinite(anchorTop) || !Number.isFinite(currentScroll) ||
      !(sectionHeight > 0) || !(viewportHeight > 0)) {return null;}
  const viewTop = currentScroll;
  const viewBottom = currentScroll + viewportHeight;
  if (sectionHeight <= viewportHeight && anchorTop >= viewTop && anchorTop + sectionHeight <= viewBottom) {
    return null;
  }
  const target = anchorTop - margin;
  // Already at the placement this rule asks for: scrolling "smooth" to the
  // offset the window already holds still animates, and animates to nowhere.
  if (Math.abs(target - currentScroll) < 1) {return null;}
  return target > 0 ? target : 0;
}
