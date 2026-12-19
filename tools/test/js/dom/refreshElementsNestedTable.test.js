/**
 * Tier-2 contract tests for the selector a live refresh patches with, using the
 * real morphdom and the real positionKey.
 *
 * A page whose rows carry a nested table - the /bandwidth peer cell holds a
 * <table class=rid> for the flag, the hash and the capability badge - matches a
 * descendant "tbody" selector nine times in a ten-row table: the body itself and
 * one implied body per nested table. The refresh morphs every match, and morphdom
 * moves the response's nodes into the page rather than copying them, so the body
 * morph moves the new rows in and the nested-body morphs then pull the content of
 * those fresh rows back out into the discarded old ones. The page is left with
 * peer cells that have the right classes and nothing inside them.
 *
 * A child-combinator selector matches the body once, the nested tables ride
 * along inside the moved rows untouched, and the cells keep their content.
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

installBrowserShim();
// morphdom captures `document` at module load, so the shim has to be in place
// before the import.
globalThis.document = parseHTML("<!DOCTYPE HTML><html><body></body></html>").document;

const { default: morphdom } = await import(
  "../../../../apps/routerconsole/jsp/js/morphdom.js"
);

const refreshSrc = readFileSync(
  fileURLToPath(new URL("../../../../apps/routerconsole/jsp/js/refreshElements.js", import.meta.url)),
  "utf8"
);

/**
 * Evaluates the refresh module with its morphdom import stubbed and returns
 * positionKey, the pairing key the patch loop uses.
 *
 * @returns {Function} positionKey
 */
function loadPositionKey() {
  const withoutModuleSyntax = refreshSrc
    .replace(/^import .*$/gm, "")
    .replace(/^export /gm, "");
  const sandbox = { morphdom: null };
  vm.runInNewContext(withoutModuleSyntax, sandbox);
  return sandbox.positionKey;
}

const positionKey = loadPositionKey();

/**
 * One row of the peers table. The label cell holds a nested table - flag, hash,
 * capability badge - and the browser gives that nested table an implied tbody,
 * which is what makes a descendant "tbody" selector match the table's body more
 * than once.
 *
 * The two shapes are what the server renders for the two kinds of peer: one with
 * a RouterInfo wraps the flag and the hash in links, one without sends a bare
 * placeholder flag and the hash as text. That difference is what makes morphdom
 * move nodes rather than rewrite them in place, and a moved node is taken out of
 * the response tree.
 *
 * @param {string} label the text of the hash cell
 * @param {boolean} known true for a peer with a RouterInfo
 * @returns {string} the row markup
 */
function peerRow(label, known) {
  const flag = known
    ? `<a href="/netdb?c=se"><img width=20 height=15 alt=SE src="/flags.jsp?c=se"></a>`
    : `<img class=unknownflag width=24 height=18 alt="??" src="/flags.jsp?c=xx">`;
  const hash = known ? `<a href="netdb?r=abcdefghij">${label}</a>` : label;
  const caps = known ? `<td class="rbw X isff"><a href="/netdb?caps=XfR">X</a></td>`
                     : `<td class=rbw>?</td>`;
  return `<tr><td class=bw-label><table class=rid><tbody><tr>` +
         `<td class=rif>${flag}</td><td class=rih>${hash}</td>${caps}` +
         `</tr></tbody></table></td><td class="bw-num bw-in" data-sort=10>10K/s</td></tr>`;
}

/**
 * The whole table, in either shape. The tbody carries an id, as the page's does.
 *
 * @param {string[]} labels the hash text of each row
 * @param {boolean} known true to render every row as a peer with a RouterInfo
 * @returns {string} the table markup
 */
function peersTable(labels, known) {
  return `<table id=bandwidthpeers><colgroup><col class=bw-label><col></colgroup>` +
         `<thead><tr><th class=bw-label>Peer</th><th>Data In</th></tr></thead>` +
         `<tbody id=bandwidthpeersBody>` +
         labels.map(l => peerRow(l, known)).join("") + `</tbody></table>`;
}

/**
 * Patches the live document from the fragment the way refreshElements does:
 * the fragment is realised into a detached container, each selector is matched
 * in both trees, and matches are paired by position key.
 *
 * @param {Document} document the live document
 * @param {string} fragmentHtml the contentonly fragment the server rendered
 * @param {string[]} selectors the targets the page asked to refresh
 * @returns {void}
 */
function patch(document, fragmentHtml, selectors) {
  const container = document.createElement("div");
  const parsed = parseHTML(`<!DOCTYPE HTML><html><body>${fragmentHtml}</body></html>`).document;
  for (const el of parsed.body.children) { container.appendChild(el); }
  for (const selector of selectors) {
    const live = [...document.querySelectorAll(selector)];
    const byKey = new Map();
    for (const el of container.querySelectorAll(selector)) { byKey.set(positionKey(el), el); }
    for (const el of live) {
      const src = byKey.get(positionKey(el));
      if (!src) { continue; }
      morphdom(el, src, { onBeforeElUpdated: (fromEl, toEl) => !fromEl.isEqualNode(toEl) });
    }
  }
}

/**
 * @param {Document} document the live document
 * @returns {string} the first peer cell's markup, whitespace collapsed
 */
function firstPeerCell(document) {
  const td = document.querySelector("#bandwidthpeers tbody tr td");
  return td.innerHTML.replace(/\s+/g, " ");
}

const PAGE = `<!DOCTYPE HTML><html><body><div class=main id=bandwidthWrap>` +
             `${peersTable(["old1", "old2"], true)}</div></body></html>`;

test("a descendant tbody selector drains the nested peer cell it also matched", () => {
  const { document } = parseHTML(PAGE);
  // the defect, kept as a case so the mechanism stays visible: one tbody selector
  // matches the body and every implied body inside it, and the response nodes a
  // structural difference moves into the page are gone by the time the nested
  // bodies are patched
  assert.equal(document.querySelectorAll("#bandwidthpeers tbody").length, 3,
               "the body plus one implied body per nested table");
  patch(document, peersTable(["new1", "new2"], false), ["#bandwidthpeers tbody"]);
  const cell = firstPeerCell(document);
  assert.ok(!cell.includes("<img"), `the flag cell kept its content: ${cell}`);
  assert.ok(!cell.includes("new1"), `the hash cell kept its content: ${cell}`);
});

test("a child-scoped tbody selector patches the body once and keeps the cells", () => {
  const { document } = parseHTML(PAGE);
  patch(document, peersTable(["new1", "new2"], false), ["#bandwidthpeers > tbody"]);
  assert.equal(document.querySelectorAll("#bandwidthpeers > tbody").length, 1,
               "the body alone, not the implied bodies inside it");
  const cell = firstPeerCell(document);
  assert.ok(cell.includes("new1"), `the hash cell lost its content: ${cell}`);
  assert.ok(cell.includes("unknownflag"), `the flag image was moved out: ${cell}`);
  assert.ok(cell.includes("rbw"), `the capability badge was dropped: ${cell}`);
});

test("a child-scoped footer selector patches the totals row in place", () => {
  const { document } = parseHTML(`<!DOCTYPE HTML><html><body><div class=main id=bandwidthWrap>` +
    `<table id=bandwidthdrops><tbody><tr><td>a</td></tr></tbody>` +
    `<tfoot class=statusnotes><tr class=bwUsage><td class=bw-label>Total</td><td>1</td></tr></tfoot></table>` +
    `</div></body></html>`);
  const fragment = `<table id=bandwidthdrops><tbody><tr><td>b</td></tr></tbody>` +
    `<tfoot class=statusnotes><tr class=bwUsage><td class=bw-label>Total</td><td>2</td></tr></tfoot></table>`;
  patch(document, fragment, ["#bandwidthdrops > tbody", "#bandwidthdrops > tfoot"]);
  const foot = document.querySelector("#bandwidthdrops tfoot");
  assert.equal(foot.querySelectorAll("tr").length, 1, "one row in the footer");
  assert.equal(foot.textContent.replace(/\s+/g, ""), "Total2");
});
