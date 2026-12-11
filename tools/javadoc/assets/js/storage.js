/**
 * @module storage
 * @description Safe access to the browser's Web Storage areas.
 *
 * localStorage and sessionStorage throw rather than returning null when a page has
 * no usable storage: a sandboxed iframe, a browser with site data blocked, or a
 * file:// page under a restrictive privacy setting. A preference that cannot be read
 * must not be able to abort the rest of the script, and one that cannot be written
 * should still apply to the current page. Every access is therefore guarded here,
 * once, so a caller gets a plain read-or-null and a write that never throws. How the
 * value is decoded - a number, a JSON tree - stays with the caller that knows its
 * shape; this module only guarantees the store cannot be the thing that fails.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * Reads a key from localStorage.
 * @param {string} key the key to read.
 * @returns {string|null} the stored value, or null when it is absent or the store is
 *   unavailable.
 */
export function readLocal(key) {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

/**
 * Writes a key to localStorage, tolerating a store that refuses writes.
 * @param {string} key the key to write.
 * @param {string} value the value to store.
 * @returns {void}
 */
export function writeLocal(key, value) {
  try {
    localStorage.setItem(key, value);
  } catch {
    // The value still applies to this page; it just will not be remembered.
  }
}

/**
 * Reads a key from sessionStorage.
 * @param {string} key the key to read.
 * @returns {string|null} the stored value, or null when it is absent or the store is
 *   unavailable.
 */
export function readSession(key) {
  try {
    return sessionStorage.getItem(key);
  } catch {
    return null;
  }
}

/**
 * Writes a key to sessionStorage, tolerating a store that refuses writes.
 * @param {string} key the key to write.
 * @param {string} value the value to store.
 * @returns {void}
 */
export function writeSession(key, value) {
  try {
    sessionStorage.setItem(key, value);
  } catch {
    // A full or unavailable store is not worth failing over.
  }
}
