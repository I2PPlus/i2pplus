/**
 * @module theme
 * @description The reader's choice of light or dark theme, and the console palette
 * a build made for the router console is told to wear.
 *
 * The theme is one of two, chosen by the reader and remembered. There is no
 * "follow the system" setting to pick: the system preference decides the first
 * visit only, so a reader who has never chosen still gets the desktop they are on,
 * and after that the button is the whole interface.
 *
 * A console build is different: the console's own settings page owns the colours, so
 * the page loads the palette of whichever console theme is active - a stylesheet the
 * console serves from its theme directory, never a copy inside the documentation.
 * That choice is made in the markup, before this module runs: the generator bakes a
 * resolver that reads the framing console's theme name and writes the link for it
 * (see tools/javadoc/scripts/javadoc-fork.py), so one build serves all four themes,
 * a theme change needs no rebuild, and the colours are settled at the first paint.
 * The theme name is in the URL rather than a "current" alias because the console
 * caches its theme files as immutable for 30 days, so one URL cannot mean four
 * palettes.
 *
 * The tab icon follows the reader's chosen theme, not the operating system. The
 * markup declares both icons behind a media query so a no-script reader still gets
 * the desktop's icon; once script runs that pair is replaced by a single link whose
 * href is reassigned, because Chrome ignores a media query on an icon link and so
 * never switches on it.
 * @author dr|z3d
 * @license AGPL3 or later
 */

import { readLocal, writeLocal } from "./storage.js";

/** The light theme. */
export const THEME_LIGHT = "light";
/** The dark theme. */
export const THEME_DARK = "dark";

/** Key under which the reader's chosen theme is remembered. */
const THEME_KEY = "theme";

/**
 * The theme the reader chose, if any.
 * @returns {string|null} "light" or "dark", or null when nothing is stored or the
 *   store is unavailable.
 */
function readStoredTheme() {
  return readLocal(THEME_KEY);
}

/**
 * Remembers the chosen theme, tolerating a store that refuses writes.
 * @param {string} theme "light" or "dark".
 * @returns {void}
 */
export function storeTheme(theme) {
  writeLocal(THEME_KEY, theme);
}

/** The desktop's colour scheme, the first-visit fallback for a reader who has
    never pressed the button. */
const osDarkTheme = window.matchMedia("(prefers-color-scheme: dark)");

// Only a reader who has never chosen follows the desktop. Once the button has been
// pressed the choice is theirs, and a late-night system switch must not quietly
// reverse it.
osDarkTheme.addEventListener("change", () => {
  if (!readStoredTheme()) {
    setTheme(getTheme());
  }
});

/**
 * The theme to show: the reader's stored choice, or the desktop's on first visit.
 *
 * A value left behind by an older build - "system", or the original
 * "theme-light"/"theme-dark" names - is treated as unset rather than passed
 * through, because setTheme() writes whatever it is given into data-theme and a
 * name matching no selector leaves every themed rule falling through to :root.
 * @returns {string} THEME_LIGHT or THEME_DARK.
 */
export function getTheme() {
  const stored = readStoredTheme();
  if (stored === THEME_LIGHT || stored === THEME_DARK) {
    return stored;
  }
  return osDarkTheme.matches ? THEME_DARK : THEME_LIGHT;
}

/**
 * Applies a theme to the document and points the favicons at it.
 * @param {string} theme THEME_LIGHT or THEME_DARK.
 * @returns {void}
 */
export function setTheme(theme) {
  document.documentElement.setAttribute("data-theme", theme);
  setFavicon(theme);
}

/**
 * The two declared favicon hrefs, captured from the markup before the media-query
 * pair is replaced by a single script-controlled link.
 */
const favicons = {};

/**
 * Replaces the media-query favicon pair with one link whose href we control.
 *
 * The markup declares both icons behind a {@code prefers-color-scheme} media query
 * so a reader with no script still gets the desktop's icon. Chrome, however, ignores
 * {@code media} on {@code <link rel=icon>} entirely, so rewriting that attribute never
 * switches the tab icon there. Reassigning a single link's href does switch it in
 * every browser, so the pair is dropped as soon as script runs.
 * @returns {void}
 */
function initFavicon() {
  const light = document.getElementById("favicon-light");
  const dark = document.getElementById("favicon-dark");
  if (light) {
    favicons[THEME_LIGHT] = light.href;
    light.remove();
  }
  if (dark) {
    favicons[THEME_DARK] = dark.href;
    dark.remove();
  }
}

/**
 * Points the tab icon at the theme by reassigning the managed link's href.
 * @param {string} theme THEME_LIGHT or THEME_DARK.
 * @returns {void}
 */
function setFavicon(theme) {
  const href = favicons[theme === THEME_DARK ? THEME_DARK : THEME_LIGHT];
  if (!href) {
    return;
  }
  let link = document.getElementById("favicon");
  if (!link) {
    link = document.createElement("link");
    link.id = "favicon";
    link.rel = "icon";
    document.head.appendChild(link);
  }
  link.href = href;
}

/**
 * Sets the document to the theme the reader should see right now.
 * @returns {void}
 */
export function initTheme() {
  initFavicon();
  // A console build's palette is already in the markup by now - the resolver the
  // generator baked ran before the first paint - and it hides the button below
  // would contradict. Nothing to undo here; the attribute only carries the docs'
  // own colours, which the palette outranks.
  setTheme(getTheme());
}

/**
 * Points the theme toggle at what the next click will do, and says so for anyone
 * who cannot see the icon. CSS draws the glyph from the theme attribute, so only
 * the label needs setting here.
 * @param {HTMLElement|null} button the toggle button, or null to do nothing.
 * @param {string} theme the theme currently in force.
 * @returns {void}
 */
export function updateThemeButton(button, theme) {
  if (!button) {
    return;
  }
  const label = theme === THEME_DARK ? "Light" : "Dark";
  button.setAttribute("aria-label", label);
  button.setAttribute("title", label);
}
