/**
 * @module search-index
 * @description Loading the search index and the contract it shares with search.js.
 *
 * The search scripts and their indexes are loaded here rather than by a script tag
 * in the head so they stay off the critical path. They are started from the page
 * bootstrap, so a failure of the main script leaves the search box wired to nothing
 * rather than half-wired.
 *
 * The generated index files and search.js are classic scripts: an index file
 * assigns its array to a global and then calls updateSearchResults(), and search.js
 * reads those globals and calls indexFilesLoaded(). A module keeps those names to
 * itself, so the two names both scripts reach by name are published on the global
 * object here.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * Starts the search script and the five index files it reads.
 *
 * member-search-index.js is by far the largest file, so it is queued last and the
 * navbar search box is revealed only once it lands: search cannot answer a query
 * before it exists, and loading it last keeps it off the critical path of the
 * smaller files and the page's own resources.
 * @returns {void}
 */
export function loadScripts() {
  createScript("assets/js/search.js");
  createScript("assets/js/module-search-index.js");
  createScript("assets/js/package-search-index.js");
  createScript("assets/js/type-search-index.js");
  createScript("assets/js/tag-search-index.js");
  createScript("assets/js/member-search-index.js", revealSearch);
}

/**
 * Injects a classic script ahead of the first script already in the document.
 * @param {string} path the path to the script, relative to the documentation root.
 * @param {() => void} [onload] called once when the script has loaded, if given.
 * @returns {void}
 */
function createScript(path, onload) {
  const script = document.createElement("script");
  script.src = `${pathtoroot}${path}`;
  if (onload) {
    script.addEventListener("load", onload);
  }
  const firstScript = document.getElementsByTagName("script")[0];
  firstScript.parentNode.insertBefore(script, firstScript);
}

/**
 * Shows the navbar search box now that the index can answer a query.
 * @returns {void}
 */
function revealSearch() {
  document.querySelectorAll(".navListSearch").forEach((el) => el.removeAttribute("hidden"));
}

/**
 * Whether every search index has arrived.
 * @returns {boolean} true once all five index globals are present.
 */
function indexFilesLoaded() {
  return !!(window.moduleSearchIndex && window.packageSearchIndex
    && window.typeSearchIndex && window.memberSearchIndex && window.tagSearchIndex);
}

// Publish the shared contract. indexFilesLoaded() is called by search.js; the
// default updateSearchResults() is a no-op that stands in until search.js replaces
// it, so an index file that loads first has something to call.
window.indexFilesLoaded = indexFilesLoaded;
window.updateSearchResults = () => {};
