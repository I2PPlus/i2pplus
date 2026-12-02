/**
 * Contract tests joining apps/routerconsole/jsp/js/diffWorker.js to the
 * patchRows() half of apps/routerconsole/jsp/js/refreshElements.js — the two
 * files that carry a console table refresh from the worker to the live DOM.
 *
 * The worker diffs one tick against the last and posts back only what moved;
 * patchRows applies that to the tbody the page is showing. The two ends agree
 * on nothing less than the payload's field names, and a drift between them is
 * silent: the page keeps inserting and removing rows, so the table looks alive,
 * while every surviving row keeps the cell it was first rendered with. On the
 * banned-peers page that is a flag stuck at flags.jsp?c=xx after the background
 * GeoIP lookup resolved the country, fixed only by reloading the page.
 *
 * So these drive the real worker and the real patcher over one document and
 * assert the DOM that results — a changed cell in a row that stayed, an insert
 * at its named position, a removal, and the lazy-row signal the page uses to
 * re-scan.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import vm from "node:vm";
import { parseHTML } from "linkedom";
import { installBrowserShim } from "../helpers/browserShim.js";

const JS_DIR = new URL("../../../../apps/routerconsole/jsp/js/", import.meta.url);
const src = name => readFileSync(fileURLToPath(new URL(name, JS_DIR)), "utf8");

const VDOM_SRC = src("vdomParser.js");
const WORKER_SRC = src("diffWorker.js");
// refreshElements.js is an ES module; the harness evaluates its body the way
// the page runs it, with the morphdom import supplied by the sandbox.
const ELEMENTS_SRC = src("refreshElements.js")
  .replace(/^import .*$/gm, "")
  .replace(/^export /gm, "");

installBrowserShim();
// morphdom captures `document` at module load, so the shim has to be in place
// before the import, and the page's rows have to come from the same document.
const doc = parseHTML("<!DOCTYPE HTML><html><body></body></html>").document;
globalThis.document = doc;

const {default: morphdom} = await import(
  "../../../../apps/routerconsole/jsp/js/morphdom.js"
);

/** One ban row: a country flag cell and an expiry cell. */
const row = (key, country, expiry) =>
  `<tr data-key="${key}"><td class=country data-sort=${country}>` +
  `<img width=28 height=21 title="${country}" src="/flags.jsp?c=${country}" loading=lazy></td>` +
  `<td class=expires data-sort=${expiry}>${expiry}&nbsp;min</td></tr>`;

/** The tbody the page is showing when a tick arrives. */
const tbodyHtml = rows =>
  `<!DOCTYPE HTML><html><body><table><tbody id=sbans>${rows.join("")}</tbody></table></body></html>`;

/**
 * Loads the worker and the patcher over one document and returns what a page
 * would call: the message one tick answers with, and patchRows.
 *
 * @param {string} html the markup the page's document holds at the start
 * @returns {{tick: function(string): Object, patch: function(Object): boolean,
 *   cell: function(string): string}}
 */
function openPage(html) {
  doc.documentElement.innerHTML = parseHTML(html).document.body.innerHTML;

  const ctx = {document: doc, morphdom, console};
  ctx.self = ctx;
  vm.createContext(ctx);
  ctx.importScripts = () => vm.runInContext(VDOM_SRC, ctx, {filename: "vdomParser.js"});
  vm.runInContext(WORKER_SRC, ctx, {filename: "diffWorker.js"});
  vm.runInContext(ELEMENTS_SRC, ctx, {filename: "refreshElements.js"});

  const sent = [];
  const port = {postMessage: (msg) => sent.push(msg)};
  ctx.self.onconnect({ports: [port]});

  return {
    /**
     * Runs one refresh tick for the given fragment markup.
     *
     * @param {string} fragment the tbody markup the server just sent
     * @returns {Object} the message the worker answered with
     */
    tick: fragment => {
      port.onmessage({data: {url: "/profiles?show=banned", html: fragment, tbodyId: "sbans"}});
      return sent.shift();
    },
    /**
     * Applies a worker message to the live tbody.
     *
     * @param {Object} result the message the worker posted
     * @returns {boolean} whether a lazy row was added
     */
    patch: result => ctx.patchRows("sbans", result),
    /**
     * The country code the live DOM holds for one row.
     *
     * @param {string} key the row's data-key
     * @returns {string} its country cell's data-sort, "gone" for a row that is
     *   not in the DOM, and "no-cell" for a row without a country cell
     */
    cell: key => {
      const tr = doc.querySelector(`tr[data-key="${key}"]`);
      if (!tr) { return "gone"; }
      const td = tr.querySelector("td.country");
      return td ? td.getAttribute("data-sort") : "no-cell";
    }
  };
}

const FIRST = tbodyHtml([row("k1", "us", 10), row("k2", "xx", 20), row("k3", "de", 30)]);
const SECOND = `<tbody id=sbans>` +
  row("k0", "fr", 5) + row("k1", "us", 10) + row("k2", "nl", 20) + `</tbody>`;

test("the first tick posts the whole tbody", () => {
  const page = openPage(FIRST);
  const msg = page.tick(`<tbody id=sbans>${row("k1", "us", 10)}${row("k2", "xx", 20)}${row("k3", "de", 30)}</tbody>`);
  assert.equal(msg.action, "full");
});

test("a cell resolved after the row was rendered is applied to the row that stayed", () => {
  const page = openPage(FIRST);
  // first tick matches the page, so the diff has nothing to report
  page.tick(`<tbody id=sbans>${row("k1", "us", 10)}${row("k2", "xx", 20)}${row("k3", "de", 30)}</tbody>`);
  // the background GeoIP lookup landed between ticks: k2 is now nl
  const msg = page.tick(SECOND);
  assert.equal(msg.action, "rows");
  page.patch(msg);
  assert.equal(page.cell("k2"), "nl", "the flag must follow the lookup, not stay at xx");
  const img = doc.querySelector('tr[data-key="k2"] td.country img');
  assert.equal(img.getAttribute("src"), "/flags.jsp?c=nl", "the img src must follow the cell");
  assert.equal(page.cell("k1"), "us", "an unchanged row keeps its cell");
  assert.equal(page.cell("k3"), "gone", "a row the server dropped is removed");
  assert.equal(page.cell("k0"), "fr", "a new row is inserted");
  const keys = [...doc.querySelectorAll("tr[data-key]")].map(tr => tr.getAttribute("data-key"));
  assert.deepEqual(keys, ["k0", "k1", "k2"], "the insert keeps server order");
});

test("patchRows reads the field the worker posts", () => {
  const page = openPage(FIRST);
  page.tick(`<tbody id=sbans>${row("k1", "us", 10)}${row("k2", "xx", 20)}${row("k3", "de", 30)}</tbody>`);
  const msg = page.tick(SECOND);
  assert.ok(Array.isArray(msg.rows), "the worker posts changed rows under rows");
  assert.ok(msg.rows.some(v => v.attributes["data-key"] === "k2"), "the resolved row is in the payload");
  page.patch({rows: msg.rows, inserts: msg.inserts, removed: msg.removed});
  assert.equal(page.cell("k2"), "nl");
});

test("a lazy inserted row asks the page to re-scan", () => {
  const page = openPage(FIRST);
  page.tick(`<tbody id=sbans>${row("k1", "us", 10)}${row("k2", "xx", 20)}${row("k3", "de", 30)}</tbody>`);
  const lazy = `<tbody id=sbans><tr class=lazy data-key=k9><td>x</td></tr>` +
    row("k1", "us", 10) + row("k2", "xx", 20) + row("k3", "de", 30) + `</tbody>`;
  const msg = page.tick(lazy);
  assert.equal(page.patch(msg), true, "a lazy row must trigger the re-scan");
  assert.equal(page.cell("k9"), "no-cell", "the lazy row is in the DOM");
});

test("a posted row the page does not have is skipped, not fatal", () => {
  const page = openPage(FIRST);
  const ghost = {tagName: "tr", attributes: {"data-key": "nope"},
    children: [{tagName: "td", attributes: {}, children: [{nodeName: "#text", nodeValue: "x"}]}]};
  assert.equal(page.patch({rows: [ghost], inserts: [], removed: ["nope"]}), false);
  assert.equal(page.cell("k1"), "us", "the rest of the patch still lands");
});
