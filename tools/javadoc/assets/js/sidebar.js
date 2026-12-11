/**
 * @module sidebar
 * @description The behaviours of the left-hand sidebar.
 *
 * Three things live here: the draggable divider between the sidebar and the text,
 * the switch between the type tree and a page's own index, and the arrow-key
 * navigation between the sidebar's links. They share the sidebar element and the
 * fact that its markup is emitted twice - once in the navigation bar for narrow
 * screens and once beside the text column - so every control drives both copies
 * together and they cannot disagree.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * The floor is zero: dragging the divider all the way left collapses the sidebar.
 * Zero is workable because the divider is a separate 7px element beside it, so a
 * collapsed sidebar still leaves something to drag back.
 */
const NAV_MIN = 0;
const NAV_MAX_PX = 640;
const NAV_STEP = 24;

/**
 * The width a page starts at.
 *
 * Mirrors the fallback in the stylesheets, `flex-basis: var(--nav-w, 300px)`, and is
 * kept in step with it by hand. The layout cannot be read for it: the reveal holds
 * the sidebar at zero width until the page is shown.
 * @type {number}
 */
const NAV_DEFAULT_PX = 300;

/**
 * The width this page has been given, or null while it still has the default. A
 * width lasts for the page it was set on, so no page can inherit a width that does
 * not fit it.
 * @type {number|null}
 */
let navWidth = null;

/**
 * The sidebar width in force on this page.
 * @returns {number} the width in pixels the divider last set, or the default.
 */
function currentNavWidth() {
  return navWidth === null ? NAV_DEFAULT_PX : navWidth;
}

/**
 * The widest sidebar worth having, in pixels.
 *
 * The limit is the widest entry the sidebar holds - its padding, margins and tree
 * indentation included - rather than a constant: dragging past the widest row buys
 * nothing but empty space between the two columns, and a divider that keeps moving
 * while nothing changes reads as broken. The window still caps it at three quarters
 * of the viewport, and NAV_MAX_PX caps the measurement on a very wide page.
 *
 * It is measured from one off-screen clone of the sidebar with every fold open, laid
 * out at its natural width: a live row reports the clipped width, and a row in a
 * closed fold reports nothing. The clone is one layout pass, so the result is cached
 * and dropped when the tree changes shape or the window resizes.
 * @returns {number} the width the divider will accept.
 */
let capCache = null;

function navWidthCap() {
  const viewport = Math.round(window.innerWidth * 0.75);
  if (capCache !== null) {
    return capCache;
  }
  const nav = document.querySelector(".mainGrid nav.toc");
  if (!nav) {
    capCache = Math.min(NAV_MAX_PX, viewport);
    return capCache;
  }
  const probe = document.createElement("nav");
  probe.className = nav.className;
  probe.setAttribute("aria-hidden", "true");
  // Inside the grid, so the same descendant selectors style it; out of the flow and
  // unclipped, so its natural width is what gets measured.
  probe.style.cssText = "position:absolute;left:-9999px;top:0;width:max-content;" +
                        "max-width:none;overflow:visible;visibility:hidden;pointer-events:none";
  for (const child of nav.children) {
    probe.appendChild(child.cloneNode(true));
  }
  probe.querySelectorAll("details").forEach((fold) => {
    fold.open = true;
  });
  nav.parentElement.appendChild(probe);
  const widest = Math.ceil(probe.scrollWidth);
  probe.remove();
  capCache = Math.max(NAV_MIN, Math.min(NAV_MAX_PX, viewport, widest));
  return capCache;
}

/**
 * Drops the cached width cap so the next measurement re-clones the sidebar.
 *
 * Called when the tree changes shape - a fold opening adds rows that were never
 * measured - and when the window resizes, which moves the viewport limit.
 * @returns {void}
 */
function invalidateNavCap() {
  capCache = null;
}

/**
 * Applies a sidebar width, clamped to the limits, and updates the divider's
 * reported value for assistive technology.
 * @param {number} px the desired width in pixels.
 * @returns {void}
 */
function applyNavWidth(px) {
  const cap = navWidthCap();
  const w = Math.max(NAV_MIN, Math.min(px, cap));
  navWidth = w;
  document.documentElement.style.setProperty("--nav-w", `${w}px`);
  const handle = document.querySelector(".mainGrid div.navResize");
  if (handle) {
    handle.setAttribute("aria-valuenow", String(w));
    handle.setAttribute("aria-valuemax", String(cap));
  }
}

/**
 * Wires the draggable divider between the sidebar and the text.
 *
 * Pointer events rather than mouse events, so a touch drag works the same way.
 * setPointerCapture keeps the pointer with the handle even when it outruns the
 * cursor, which is what stops the drag dying half way across the window. The width
 * lasts for the page it was set on - see navWidth. The arrow keys move it in fixed
 * steps and Home/End take it to its limits, because a divider that can only be
 * dragged is a divider some readers cannot move at all.
 * @returns {void}
 */
export function initSidebarResize() {
  const handle = document.querySelector(".mainGrid div.navResize");
  if (!handle) {
    return;
  }
  const grid = handle.parentElement;
  handle.setAttribute("aria-orientation", "vertical");
  handle.setAttribute("aria-valuemin", String(NAV_MIN));
  handle.setAttribute("aria-valuenow", String(currentNavWidth()));
  // The limit is not measured here. This runs before the type tree has painted, and
  // a clone of an empty sidebar gives a limit far below the one the finished tree
  // needs, so it is measured the first time the divider is touched.
  const reportCap = () => handle.setAttribute("aria-valuemax", String(navWidthCap()));

  // Opening a fold adds rows the measurement never saw, so the cap is dropped and
  // re-reported: a reader who expands a package and drags right must be able to
  // widen far enough to read what just appeared. `toggle` does not bubble, hence the
  // capture. A resize only drops the cache - the viewport limit moves, and the next
  // apply re-measures.
  grid.addEventListener("toggle", () => {
    invalidateNavCap();
    reportCap();
  }, true);
  window.addEventListener("resize", invalidateNavCap);

  handle.addEventListener("pointerdown", (e) => {
    if (e.button !== 0) {
      return;
    }
    e.preventDefault();
    handle.setPointerCapture(e.pointerId);
    handle.classList.add("dragging");
    document.body.classList.add("resizing");
    const left = grid.getBoundingClientRect().left;
    const move = (ev) => applyNavWidth(ev.clientX - left);
    const up = () => {
      handle.classList.remove("dragging");
      document.body.classList.remove("resizing");
      handle.removeEventListener("pointermove", move);
      handle.removeEventListener("pointerup", up);
      handle.removeEventListener("pointercancel", up);
    };
    handle.addEventListener("pointermove", move);
    handle.addEventListener("pointerup", up);
    handle.addEventListener("pointercancel", up);
  });

  handle.addEventListener("keydown", (e) => {
    const cur = currentNavWidth();
    let next = null;
    if (e.key === "ArrowLeft") {
      next = cur - NAV_STEP;
    } else if (e.key === "ArrowRight") {
      next = cur + NAV_STEP;
    } else if (e.key === "Home") {
      next = NAV_MIN;
    } else if (e.key === "End") {
      next = NAV_MAX_PX;
    }
    if (next === null) {
      return;
    }
    e.preventDefault();
    applyNavWidth(next);
  });
}

/**
 * Makes the arrow keys move focus between the visible links of a sidebar.
 *
 * Only the top-level links of each entry are in the ring; a modifier held with the
 * arrow is left to the browser, since it is a shortcut rather than navigation.
 * @param {HTMLElement|null} sidebar the sidebar to wire, or null to do nothing.
 * @returns {void}
 */
export function wireSidebarKeys(sidebar) {
  if (!sidebar) {
    return;
  }
  sidebar.addEventListener("keydown", (e) => {
    if (e.ctrlKey || e.altKey || e.metaKey) {
      return;
    }
    if (e.key === "ArrowUp" || e.key === "ArrowDown") {
      handleTocFocus(e);
    }
  });

  function handleTocFocus(event) {
    const links = Array.from(sidebar.querySelectorAll("ol > li > a"))
      .filter((link) => link.offsetParent && link.tabIndex === 0);
    const current = links.indexOf(document.activeElement);
    if (event.key === "ArrowUp") {
      if (current > 0) {
        links[current - 1].focus({ focusVisible: true });
      }
    } else if (event.key === "ArrowDown" && current < links.length - 1) {
      links[current + 1].focus({ focusVisible: true });
    }
    event.preventDefault();
  }
}
