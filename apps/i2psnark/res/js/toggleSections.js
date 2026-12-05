/**
 * @module toggleSections
 * @file toggleSections.js - Keep an expanded toggle section readable, and put the page back when it collapses.
 * @description One handler for every collapsible section of the torrent pages: Add Torrent,
 * Create Torrent, Files, Comments and Edit Torrent. Each is a hidden checkbox whose CSS shows
 * its content when it is checked, so nothing in the page scrolls when the content appears - and
 * the console hosts these pages in an iframe sized to their content, so the window the section
 * lives in has no scroll range to move it either. This finds the window that does scroll, and
 * moves it only when the expanded section would otherwise sit outside the viewport.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import {sectionScrollTarget} from "./sectionScroll.js";
import {sectionRestoreTarget} from "./sectionRestore.js";
import {preferFreshOffset} from "./sectionOffset.js";

(function toggleSnarkSections() {

  "use strict";

  /**
   * @type {boolean}
   * @description Whether the page is running inside an iframe.
   */
  const isIframed = document.documentElement.classList.contains("iframed") || window.self !== window.top;

  /**
   * @type {Map<string, Object>}
   * @description Scroll offsets captured when each section was expanded, keyed by the
   * toggle's id, so collapsing one section puts the page back where the reader was
   * before that section opened even while another section is still open.
   */
  const savedScrolls = new Map();

  /**
   * @type {Map<string, Object>}
   * @description Scroll offsets captured when a pointer went down on each toggle, keyed
   * by the toggle's id, so the reader's own position is saved rather than the position
   * the browser scrolled to while activating the hidden checkbox.
   */
  const pendingScrolls = new Map();

  /**
   * @type {number}
   * @description How old a pointer-down capture may be and still be trusted, in ms.
   * A capture older than this belongs to a click that never fired a change.
   */
  const CAPTURE_MAX_AGE_MS = 1500;

  /**
   * @type {number}
   * @description How far below the top of the viewport an expanded section's toggle is
   * placed, so the label is not flush against the edge of the window.
   */
  const TOP_MARGIN = 8;

  /**
   * @type {number}
   * @description How many times to wait for the host page to grow its iframe before
   * giving up and scrolling to wherever the page has reached. The iframe is resized by
   * a mutation observer in the host page, so the room to scroll to a low section does
   * not exist the moment the section opens.
   */
  const RESIZE_WAIT_ATTEMPTS = 8;

  /**
   * @type {number}
   * @description Delay in ms between those waits, roughly one frame at 60fps.
   */
  const RESIZE_WAIT_MS = 60;

  /**
   * The window that scrolls this page: this one standalone, the console page when
   * this one is embedded. An embedded page is sized to its own content, so its own
   * document is never taller than its own window and scrolling it is a no-op.
   *
   * @returns {Window} the window to scroll
   */
  function scroller() {
    return isIframed ? parent.window : window;
  }

  /**
   * The iframe element hosting this page, when it is hosted.
   *
   * @returns {?Element} the frame element, or null when this page is standalone or
   *                     the host page is not reachable
   */
  function frameElement() {
    if (!isIframed) {return null;}
    try {
      return window.frameElement ?? parent.document.getElementById("i2psnarkframe");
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
   * The section's toggle, in the document coordinates of the window that scrolls it -
   * this page's document when standalone, the host page's document when embedded, where
   * the section's own offset has to be added to the frame's.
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
   * Scrolls to the target, waiting out the host page's iframe resize when the target
   * is past what the page can currently reach. Scrolling to a clamped offset and then
   * leaving it there is what makes an expansion below the fold look like a failure to
   * scroll at all.
   *
   * @param {number} target - the scroll offset to reach, in px
   * @param {number} attempts - how many waits remain
   * @returns {void}
   */
  function scrollToTarget(target, attempts) {
    if (target > maxScroll() && attempts > 0) {
      setTimeout(() => {scrollToTarget(target, attempts - 1);}, RESIZE_WAIT_MS);
      return;
    }
    scroller().scrollTo({top: target, behavior: "smooth"});
  }

  /**
   * Records the scroll offsets of this window and, when embedded, the host page as
   * well, so a collapse can put the page back where the reader was.
   *
   * @param {string} key - the toggle's id, so each section restores its own position
   * @returns {void}
   */
  function saveScroll(key) {
    const pending = pendingScrolls.get(key);
    pendingScrolls.delete(key);
    const age = pending === undefined ? -1 : Date.now() - pending.at;
    const y = preferFreshOffset(pending === undefined ? null : pending.y, window.pageYOffset,
                                age, CAPTURE_MAX_AGE_MS);
    const parentY = preferFreshOffset(pending === undefined ? null : pending.parentY,
                                      isIframed ? parent.window.pageYOffset : 0, age, CAPTURE_MAX_AGE_MS);
    savedScrolls.set(key, {y: y, parentY: parentY});
  }

  /**
   * Puts one window back at the offset captured when the section was expanded,
   * clamped to what its document allows now that the section is gone.
   *
   * @param {Window} win - the window to move
   * @param {number} savedY - the offset the reader was at when the section opened
   * @returns {void}
   */
  function restoreWindow(win, savedY) {
    const limit = win.document.documentElement.scrollHeight - win.innerHeight;
    const target = sectionRestoreTarget(savedY, limit, win.scrollY);
    if (target === null) {return;}
    // Instant, not smooth. The document loses the section's height in this same
    // frame, so an animation started toward the geometry the section left behind
    // is cut short by the shorter document and stops wherever it had reached -
    // measured 32 px short of the saved offset on a live page.
    win.scrollTo({top: target, behavior: "auto"});
    // The page's own scroll anchoring moves it again once the collapse is laid
    // out, so put it back if it drifted off the target.
    requestAnimationFrame(() => {
      if (Math.abs(win.scrollY - target) > 1) {win.scrollTo({top: target, behavior: "auto"});}
    });
  }

  /**
   * Returns this window and, when embedded, the host page to the offsets captured when
   * the section was expanded.
   *
   * @param {string} key - the toggle's id the offsets were saved under
   * @returns {void}
   */
  function restoreScroll(key) {
    const saved = savedScrolls.get(key);
    if (saved === undefined) {return;}
    savedScrolls.delete(key);
    restoreWindow(window, saved.y);
    if (isIframed) {restoreWindow(parent.window, saved.parentY);}
  }

  /**
   * Runs the callback once the expansion has been laid out. The collapse is plain
   * display:none in the themes, so the layout is settled on the next frame; the wait
   * is what lets that frame paint before the section is measured.
   *
   * @param {Function} callback - the function to invoke
   * @returns {void}
   */
  function runAfterLayout(callback) {
    requestAnimationFrame(() => {requestAnimationFrame(callback);});
  }

  /**
   * Finds the toggle checkbox a pointer-down was made on, whether the pointer hit the
   * hidden input itself or the label that stands in for it.
   *
   * @param {EventTarget} node - the event target
   * @returns {?Element} the toggle input, or null when the pointer was not on a toggle
   */
  function toggleBoxFor(node) {
    if (!(node instanceof Element)) {return null;}
    if (node.classList.contains("toggle_input")) {return node;}
    const label = node.closest("label");
    if (label === null) {return null;}
    const input = label.htmlFor ? document.getElementById(label.htmlFor)
                                : label.querySelector("input.toggle_input");
    return input !== null && input.classList.contains("toggle_input") ? input : null;
  }

  /**
   * Records where the reader is the moment a pointer goes down on a toggle. Activating
   * the toggle scrolls the page first - the hidden checkbox is focused and scrolled into
   * view before the change event arrives - so the offset read in the change handler is
   * the browser's, not the reader's.
   *
   * @param {PointerEvent} event - the pointer-down event
   * @returns {void}
   */
  function captureBeforeActivation(event) {
    const box = toggleBoxFor(event.target);
    if (box === null) {return;}
    const key = box.id || box.name;
    if (!key) {return;}
    pendingScrolls.set(key, {y: window.pageYOffset,
                             parentY: isIframed ? parent.window.pageYOffset : 0,
                             at: Date.now()});
  }

  /**
   * Handles expansion and collapse of any of the page's toggle sections. Expanded, the
   * section is placed in the viewport by sectionScrollTarget() and the reader's position
   * is saved. Collapsed, that position is restored.
   *
   * @param {Event} event - the change event fired by the toggle checkbox
   * @returns {void}
   */
  function toggleSection(event) {
    const box = event.target;
    if (!box.classList || !box.classList.contains("toggle_input")) {return;}
    const section = box.closest(".mainsection, .sectionPanel");
    if (section === null) {return;}
    const key = box.id || box.name;
    if (box.checked) {
      saveScroll(key);
      runAfterLayout(() => {
        const anchor = section.querySelector(".toggleview") || box;
        const target = sectionScrollTarget(anchorTop(anchor), section.getBoundingClientRect().height,
                                           viewportHeight(), scroller().scrollY, TOP_MARGIN);
        if (target !== null) {scrollToTarget(target, RESIZE_WAIT_ATTEMPTS);}
      });
    } else {
      runAfterLayout(() => {restoreScroll(key);});
    }
  }

  document.addEventListener("change", toggleSection, true);
  document.addEventListener("pointerdown", captureBeforeActivation, true);
}());
