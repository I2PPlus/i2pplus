/**
 * @module sectionViewport
 * @file sectionViewport.js - The window that scrolls a collapsible section, and how to move it.
 * @description The DOM half of the pair whose pure half is sectionScroll.js: which window to
 * scroll, where a section sits in that window's document, and how to get it there once the page
 * has grown around it. Extracted from toggleSections.js so that every collapsible section of the
 * I2PSnark pages is placed by one implementation - the torrent pages' checkbox toggles and the
 * configuration page's tracker and filter panels - rather than by two that have drifted. The
 * drift is visible: the configuration panels scroll their title to the middle of the viewport,
 * which pushes the panel's last rows below the fold, while the toggle sections place the section
 * top at the top of the viewport and leave it alone when it is already wholly visible.
 *
 * <p>Its own module, not another export of sectionScroll.js, for the reason recorded there: the
 * console serves these scripts immutable for a week with no build stamp in the URL, so a browser
 * holding the older sectionScroll.js would resolve a new export name to nothing and the whole
 * importing module would fail. A URL this change introduces cannot be in any cache.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * The console's frame id, used to ask the host page to re-measure the frame this page lives in.
 *
 * @type {string}
 */
const HOST_FRAME_ID = "i2psnarkframe";

/**
 * Builds the viewport accessors for one page, bound to whether that page is embedded.
 *
 * <p>The console hosts these pages in an iframe sized to their content, so the inner window is
 * never taller than its own window and scrolling it is a no-op: the host is the scroller, and a
 * section's position in the host's document is its position here plus this frame's position
 * there. Standalone, both are this window.
 *
 * @param {boolean} isIframed - whether this page runs inside a frame
 * @returns {{scroller: function(): Window, frameElement: function(): ?Element,
 *            anchorTop: function(Element): number, viewportHeight: function(): number,
 *            maxScroll: function(): number,
 *            scrollToTarget: function(number, number, number): void,
 *            afterLayout: function(Function): void}} the accessors
 * @since 0.9.72+
 */
export function createSectionViewport(isIframed) {

  /**
   * The window that scrolls this page: this one standalone, the console page when embedded.
   *
   * @returns {Window} the window to scroll
   */
  function scroller() {
    return isIframed ? parent.window : window;
  }

  /**
   * The iframe element hosting this page, when it is hosted.
   *
   * @returns {?Element} the frame element, or null when this page is standalone or the host
   *                     page is not reachable
   */
  function frameElement() {
    if (!isIframed) {return null;}
    try {
      return window.frameElement ?? parent.document.getElementById(HOST_FRAME_ID);
    } catch (e) {
      // A host page on another origin gives no geometry; scroll what we can.
      return null;
    }
  }

  /**
   * An element's distance from the top of the document its own window scrolls.
   *
   * @param {Element} element - the element to measure
   * @param {Window} win - the window whose document contains the element
   * @returns {number} the offset in px
   */
  function docTop(element, win) {
    return element.getBoundingClientRect().top + win.scrollY;
  }

  /**
   * A section's toggle, in the document coordinates of the window that scrolls it - this page's
   * document when standalone, the host page's document when embedded, where the section's own
   * offset has to be added to the frame's.
   *
   * @param {Element} anchor - the toggle label inside this page
   * @returns {number} the offset in px, in the scrolling window's document
   */
  function anchorTop(anchor) {
    let top = docTop(anchor, window);
    const frame = frameElement();
    if (frame !== null) {top += docTop(frame, parent.window);}
    return top;
  }

  /**
   * The height of the scrolling window's viewport, page zoom included.
   *
   * @returns {number} the height in px
   */
  function viewportHeight() {
    const win = scroller();
    return win.visualViewport ? win.visualViewport.height : win.innerHeight;
  }

  /**
   * How far the scrolling window can be taken at the moment.
   *
   * @returns {number} the largest scroll offset in px
   */
  function maxScroll() {
    const win = scroller();
    const doc = win.document.documentElement;
    return Math.max(0, doc.scrollHeight - win.innerHeight);
  }

  /**
   * Scrolls to the target, waiting out the host page's frame resize when the target is past what
   * the page can currently reach. Scrolling to a clamped offset and then leaving it there is
   * what makes an expansion below the fold look like a failure to scroll at all.
   *
   * @param {number} target - the scroll offset to reach, in px
   * @param {number} attempts - how many waits remain
   * @param {number} waitMs - the delay between those waits, in ms
   * @returns {void}
   */
  function scrollToTarget(target, attempts, waitMs) {
    if (target > maxScroll() && attempts > 0) {
      setTimeout(() => {scrollToTarget(target, attempts - 1, waitMs);}, waitMs);
      return;
    }
    scroller().scrollTo({top: target, behavior: "smooth"});
  }

  /**
   * Runs the callback once an expansion has been laid out. The collapse is plain display:none in
   * the themes, so the layout is settled on the next frame; the wait is what lets that frame
   * paint before the section is measured.
   *
   * @param {Function} callback - the function to invoke
   * @returns {void}
   */
  function afterLayout(callback) {
    requestAnimationFrame(() => {requestAnimationFrame(callback);});
  }

  return {scroller, frameElement, anchorTop, viewportHeight, maxScroll, scrollToTarget, afterLayout};
}
