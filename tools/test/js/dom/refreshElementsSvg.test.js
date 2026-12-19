/**
 * Contract tests for the element creation behind a live refresh.
 *
 * A refresh fragment is parsed in the SharedWorker and realized on the main
 * thread, and the /bandwidth ring box is SVG: <svg>, <circle>, <path>, <text>.
 * Realizing those names with document.createElement produces HTML elements that
 * only share the name - they draw nothing, their text falls back to the
 * inherited colour instead of the theme's fill, and setAttribute lowercases
 * camelCase names, so viewBox lands as viewbox and the graphic loses its
 * coordinate system. morphdom then compares an HTML <text> against the live SVG
 * one, finds them different, and replaces the subtree: the ring is left as black
 * text with no arc.
 *
 * Creating the subtree in the SVG namespace keeps the ring a ring.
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
globalThis.document = parseHTML("<!DOCTYPE HTML><html><body></body></html>").document;

const SVG_NS = "http://www.w3.org/2000/svg";
const XHTML_NS = "http://www.w3.org/1999/xhtml";

/**
 * Strips a module's import and export syntax so it can be evaluated in a bare
 * sandbox, the way the worker sees it after bundling.
 *
 * @param {string} path the path of the module source, relative to this file
 * @returns {string} the source without its module syntax
 */
function stripModuleSyntax(path) {
  return readFileSync(fileURLToPath(new URL(path, import.meta.url)), "utf8")
    .replace(/^import .*$/gm, "")
    .replace(/^export /gm, "");
}

/**
 * Evaluates the parser source and returns its parse entry point.
 *
 * @returns {Object} VdomParser, as the SharedWorker sees it
 */
function loadParser() {
  const sandbox = { self: {} };
  vm.createContext(sandbox);
  vm.runInContext(stripModuleSyntax("../../../../apps/routerconsole/jsp/js/vdomParser.js"), sandbox);
  return sandbox.self.VdomParser;
}

/**
 * Evaluates the refresh module with the DOM it needs and returns realizeVdom,
 * the function that turns a VDOM node into a live node.
 *
 * @returns {Function} realizeVdom
 */
function loadRealize() {
  const sandbox = { document: globalThis.document, morphdom: null };
  vm.createContext(sandbox);
  vm.runInContext(stripModuleSyntax("../../../../apps/routerconsole/jsp/js/refreshElements.js"), sandbox);
  return sandbox.realizeVdom;
}

const parser = loadParser();
const realizeVdom = loadRealize();

/**
 * One ring, as RingRenderer writes it: an svg with a viewBox, a clipPath whose
 * name is camelCase, the arc, and the centre text.
 *
 * @param {string} value the centre text
 * @returns {string} the ring cell markup
 */
function ringCell(value) {
  return `<div class=ring-cell><svg class=ring viewBox="0 0 90 90">` +
         `<defs><clipPath id=cp91><circle cx="45" cy="45" r="35"/></clipPath></defs>` +
         `<circle class=ring-bg cx="45" cy="45" r="41"/>` +
         `<circle class="ring-arc cyan" cx="45" cy="45" r="41" stroke-dasharray="257 257"/>` +
         `<text class="ring-pct cyan" x="45" y="43">${value}</text>` +
         `<text class=ring-label x="45" y="57">Inbound</text></svg>` +
         `<div class=ring-tip>Full at 512KBps</div></div>`;
}

/**
 * Parses fragment markup and realizes it, the way a refresh applies a response.
 *
 * @param {string} html the fragment the server rendered
 * @returns {Node} the realized fragment root
 */
function realize(html) {
  const vdom = parser.parse(`<div id=frag>${html}</div>`);
  return realizeVdom(vdom);
}

/**
 * Every element below a node, the node itself included.
 *
 * @param {Element} el the node to walk
 * @returns {Element[]} the elements found
 */
function elements(el) {
  const out = [el];
  for (const child of el.querySelectorAll("*")) { out.push(child); }
  return out;
}

test("a realized ring stays in the SVG namespace", () => {
  const frag = realize(ringCell("498KBps"));
  const svg = frag.querySelector("svg");
  assert.ok(svg, "the fragment carries the ring");
  assert.equal(svg.namespaceURI, SVG_NS, "the svg itself");
  const graphic = svg.querySelectorAll("circle, text, defs, clipPath");
  assert.ok(graphic.length >= 5, `the ring's parts are all there: ${graphic.length}`);
  for (const el of graphic) {
    assert.equal(el.namespaceURI, SVG_NS, `<${el.tagName}> fell out of the SVG namespace`);
  }
});

test("a realized ring keeps its camelCase name and its coordinate system", () => {
  const frag = realize(ringCell("498KBps"));
  const svg = frag.querySelector("svg");
  // an HTML element lowercases the name on the way in, which leaves a second,
  // useless attribute and a graphic with no viewBox to scale by
  assert.equal(svg.getAttribute("viewBox"), "0 0 90 90", "viewBox survived realization");
  assert.ok(!svg.outerHTML.includes("viewbox=\""), `no lowercased duplicate: ${svg.outerHTML}`);
  assert.ok(svg.querySelector("clipPath"), "clipPath keeps its camelCase tag name");
});

test("the namespace flag does not leak out of the svg", () => {
  const frag = realize(ringCell("498KBps") + ringCell("419KBps"));
  const cells = frag.querySelectorAll("div");
  assert.ok(cells.length >= 2, "both ring cells are HTML");
  for (const cell of cells) {
    assert.equal(cell.namespaceURI, XHTML_NS, `<div class=ring-cell> is HTML`);
  }
  for (const svg of frag.querySelectorAll("svg")) {
    assert.equal(svg.namespaceURI, SVG_NS, "every ring, not just the first");
  }
  const tips = frag.querySelectorAll("div.ring-tip");
  assert.equal(tips.length, 2, "the tooltips are HTML siblings of the svg");
  for (const tip of tips) { assert.equal(tip.namespaceURI, XHTML_NS); }
});

test("a realized table row is still HTML", () => {
  const frag = realize(`<table id=bandwidthpeers><tbody><tr><td class=bw-label>x</td></tr></tbody></table>`);
  const nonSvg = elements(frag).filter(el => el.tagName !== "svg");
  for (const el of nonSvg) {
    assert.equal(el.namespaceURI, XHTML_NS, `<${el.tagName}> stayed HTML`);
  }
});
