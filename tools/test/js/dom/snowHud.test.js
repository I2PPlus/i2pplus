/**
 * Tier-2 contract tests for apps/routerconsole/jsp/js/snowflakes/hud.js — the snow
 * field's tuning card — run against linkedom plus the worker module it reads its
 * constants from (no browser needed).
 *
 * The card is the only way a reader touches the field, so what this pins is that every
 * control says what it does and reaches the worker with it:
 *
 *   - the direction slider is centred: its middle is the field as dealt, its two ends
 *     blow it sideways, and the readout names which way rather than showing a bare
 *     signed number;
 *   - a slider's filled track runs out from its own zero, not from the left end of the
 *     track, so a centred control at its default shows an empty track and one at either
 *     end shows half of it;
 *   - every move is stored, so a half-tuned field survives a reload, and a query string
 *     overrides what was stored;
 *   - reset puts the direction back to the middle and tells the worker, and randomize
 *     leaves it inside the range;
 *   - the arrow keys drive the same two settings the sliders do, through the same table
 *     entry, so a shortcut cannot disagree with the control it mirrors;
 *   - pause says so to the worker with visible:false, and renames itself to the thing
 *     it now offers.
 *
 * @license AGPL3 or later
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { parseHTML } from "linkedom";
import vm from "node:vm";

const WORKER_SRC = readFileSync(
  new URL("../../../../apps/routerconsole/jsp/js/snowflakes/snowman.js", import.meta.url), "utf8");
const HUD_SRC = readFileSync(
  new URL("../../../../apps/routerconsole/jsp/js/snowflakes/hud.js", import.meta.url), "utf8");

/** The card's own storage key, as hud.js names it. */
const STORE = "i2p.snow.panel";

/**
 * Puts the card on a page.
 *
 * The worker module is loaded into the same context first: the card reads its ranges,
 * defaults and habit list off it, and a stub would let a renamed constant pass. The
 * canvas has no 2D context here, which is the case hud.js already handles by drawing no
 * thumbnail rather than failing.
 *
 * @param {Object} [options] the environment to imitate
 * @param {string} [options.search=""] the page's query string
 * @param {Object} [options.stored] what localStorage holds, keyed by name
 * @returns {{hud: Object, sent: Object[], store: Map, card: Object,
 *   fire: function(Object): void, move: function(string, number): void,
 *   click: function(string): void, last: function(string): Object|undefined}} the card's
 *   element, the messages it sent, its storage, the handle it handed the page, and the
 *   ways to act on it and read what came of it
 */
function openHud(options = {}) {
  const {window, document} = parseHTML("<!DOCTYPE html><html><body></body></html>");
  const store = new Map();
  for (const [key, value] of Object.entries(options.stored || {})) {store.set(key, String(value));}
  const sent = [];
  const page = [];
  const context = {
    document,
    // A page has these; a bare vm context does not, and the card reads the query string
    // with the first of them.
    URL,
    URLSearchParams,
    localStorage: {
      getItem: key => (store.has(key) ? store.get(key) : null),
      setItem: (key, value) => {store.set(key, String(value));}
    },
    location: {search: options.search || ""},
    devicePixelRatio: 1,
    setTimeout: () => 0,
    clearTimeout: () => {},
    requestAnimationFrame: () => 0,
    cancelAnimationFrame: () => {},
    getComputedStyle: () => ({}),
    addEventListener: (type, handler) => {page.push([type, handler]);}
  };
  context.self = context;
  vm.createContext(context);
  vm.runInContext(WORKER_SRC, context);
  // linkedom ships a canvas element with no 2D context, which is the one case the card's
  // thumbnail drawing already branches for.
  Object.getPrototypeOf(document.createElement("canvas")).getContext = () => null;
  vm.runInContext(HUD_SRC, context);

  const hud = document.createElement("div");
  hud.id = "hud";
  document.body.appendChild(hud);
  const card = context.SNOWHUD.attach({root: hud, send: message => sent.push(message),
                                        baseColor: "#78c3f2"});

  /**
   * Dispatches one event at a control.
   *
   * @param {Element} target the control
   * @param {string} type the event name
   * @returns {void}
   */
  const dispatch = (target, type) => {target.dispatchEvent(new window.Event(type));};
  return {
    hud,
    sent,
    store,
    /**
     * The handle attach() handed back: prefs, applyTo, open, close, stats, field.
     */
    card,
    /**
     * Types one key at the page, as the card's keydown listener sees it.
     *
     * @param {Object} key the key event the card is handed
     * @returns {void}
     */
    fire: key => {for (const [type, handler] of page) {if (type === "keydown") {handler(key);}}},
    /**
     * Moves a slider and fires the input event the card listens for.
     *
     * @param {string} id the control's id
     * @param {number} value where the reader left it
     * @returns {void}
     */
    move: (id, value) => {
      const control = hud.querySelector("#" + id);
      control.value = String(value);
      dispatch(control, "input");
    },
    /**
     * Presses a button.
     *
     * @param {string} id the control's id
     * @returns {void}
     */
    click: id => {dispatch(hud.querySelector("#" + id), "click");},
    /**
     * The last message of one type, checked field by field against what it should carry.
     *
     * The message was built inside the vm context, so its prototype is that context's
     * Object.prototype and a strict deep-equal would reject it for that reason alone. The
     * type and the fields are what a reader of the failure wants anyway.
     *
     * @param {string} type the message type
     * @param {Object|null} expected the fields it carries, or null for "no such message"
     * @param {string} [why] what the card was doing when it sent it
     * @returns {void}
     */
    sentAs: (type, expected, why) => {
      const message = sent.filter(each => each && each.type === type).pop();
      if (expected === null) {
        assert.equal(message, undefined, why || `a card that has not been touched sends no ${type}`);
        return;
      }
      assert.ok(message, why || `no ${type} message was sent`);
      for (const [key, value] of Object.entries(expected)) {
        assert.equal(message[key], value, `${type} carries ${key}: ${JSON.stringify(value)}` +
                                          (why ? ` — ${why}` : ""));
      }
    }
  };
}

test("the card carries a direction slider, centred on the field as dealt", () => {
  const page = openHud();
  const slider = page.hud.querySelector("#hud-direction");
  assert.ok(slider, "the card has a direction control");
  assert.equal(slider.getAttribute("min"), "-100");
  assert.equal(slider.getAttribute("max"), "100");
  assert.equal(slider.value, "0", "the middle is where it starts");
  assert.equal(page.hud.querySelector("#hud-direction-v").textContent, "down",
              "and the readout says what the middle means");
  page.sentAs("motion", null);
});

test("moving the direction slider blows the field that way, and says which way", () => {
  const page = openHud();
  page.move("hud-direction", -45);
  page.sentAs("motion", {direction: -0.45});
  assert.equal(page.hud.querySelector("#hud-direction-v").textContent, "\u219045%",
               "the readout names the side, not just the sign");
  page.move("hud-direction", 80);
  page.sentAs("motion", {direction: 0.8});
  assert.equal(page.hud.querySelector("#hud-direction-v").textContent, "80%\u2192");
  page.move("hud-direction", 0);
  page.sentAs("motion", {direction: 0});
});

test("a centred slider fills out from its zero and an ordinary one from its left end", () => {
  const page = openHud();
  const slider = page.hud.querySelector("#hud-direction");
  const fill = () => [slider.style.getPropertyValue("--from"), slider.style.getPropertyValue("--to")];
  assert.deepEqual(fill(), ["50.0%", "50.0%"], "at the middle there is nothing to fill");
  page.move("hud-direction", -45);
  assert.deepEqual(fill(), ["27.5%", "50.0%"], "the fill runs from the thumb to the middle");
  page.move("hud-direction", 80);
  assert.deepEqual(fill(), ["50.0%", "90.0%"], "and from the middle to the thumb the other way");
  // The gravity slider shares the card and shares none of its geometry: its fill still
  // starts at the left end of its own track.
  const gravity = page.hud.querySelector("#hud-gravity");
  assert.equal(gravity.style.getPropertyValue("--from"), "0.0%");
  assert.equal(gravity.style.getPropertyValue("--to"), "28.6%",
               "100 of a 20-300 range is 28.6% of the track");
});

test("the direction is stored, and a query string overrides it", () => {
  const moved = openHud();
  moved.move("hud-direction", -60);
  const stored = JSON.parse(moved.store.get(STORE));
  assert.equal(stored.direction, -60, "a half-tuned field survives a reload");
  assert.equal(openHud({stored: {[STORE]: JSON.stringify({direction: -60})}})
                 .hud.querySelector("#hud-direction").value, "-60", "and comes back on the next page");
  assert.equal(openHud({search: "?direction=25", stored: {[STORE]: JSON.stringify({direction: -60})}})
                 .hud.querySelector("#hud-direction").value, "25",
               "a link or a screenshot run wins over what was stored");
});

test("reset puts the direction back to the middle and tells the worker", () => {
  const page = openHud();
  page.move("hud-direction", 80);
  page.click("hud-reset");
  const slider = page.hud.querySelector("#hud-direction");
  assert.equal(Number(slider.value), 0);
  page.sentAs("motion", {direction: 0});
  assert.equal(JSON.parse(page.store.get(STORE)).direction, 0, "and the stored field agrees");
});

test("randomize leaves the direction inside the range it drew it from", () => {
  for (let attempt = 0; attempt < 20; attempt++) {
    const page = openHud();
    page.click("hud-random");
    const value = Number(page.hud.querySelector("#hud-direction").value);
    assert.ok(value >= -100 && value <= 100, `randomized to ${value}`);
    assert.equal(JSON.parse(page.store.get(STORE)).direction, value, "and stores what it drew");
  }
});

test("the arrow keys drive the direction and the flake count through the card", () => {
  const page = openHud();
  const slider = page.hud.querySelector("#hud-direction");
  const typed = key => page.fire({key, target: {tagName: "BODY"}});
  typed("ArrowRight");
  typed("ArrowRight");
  assert.equal(Number(slider.value), 10);
  page.sentAs("motion", {direction: 0.1});
  assert.equal(page.hud.querySelector("#hud-direction-v").textContent, "10%\u2192",
               "the readout moves with the key, not only with the slider");
  typed("ArrowLeft");
  assert.equal(Number(slider.value), 5);
  typed("ArrowLeft");
  typed("ArrowLeft");
  assert.equal(Number(slider.value), -5, "and crosses the middle going left");
  assert.equal(page.hud.querySelector("#hud-direction-v").textContent, "\u21905%");
  // The other pair of keys still belongs to the flakes, and still stops at the ends.
  const count = page.hud.querySelector("#hud-count");
  const before = Number(count.value);
  typed("ArrowUp");
  assert.equal(Number(count.value), before + 2);
  page.sentAs("quality", {count: before + 2});
  for (let i = 0; i < 400; i++) {typed("ArrowDown");}
  assert.equal(Number(count.value), 0, "the shortcut honours the slider's own ends");
  typed("ArrowRight");
  assert.equal(Number(slider.value), 0, "and so does this one");
  // Typing in a field is not a shortcut.
  page.fire({key: "ArrowRight", target: {tagName: "INPUT"}});
  assert.equal(Number(slider.value), 0, "a keystroke in a text field stays in the text field");
});

test("pause tells the worker to stop drawing and renames itself", () => {
  const page = openHud();
  page.click("hud-pause");
  page.sentAs("visible", {visible: false}, "the message that takes the flakes off the viewport");
  const button = page.hud.querySelector("#hud-pause");
  assert.equal(button.textContent, "snow", "a stopped field offers snow, not stopping");
  assert.equal(button.getAttribute("aria-pressed"), "true");
  page.click("hud-pause");
  page.sentAs("visible", {visible: true});
  assert.equal(button.textContent, "pause");
  assert.equal(JSON.parse(page.store.get(STORE)).paused, false, "and the stored field agrees");
});

test("a card that starts paused hands a field it is pointed at its own settings", () => {
  const page = openHud({stored: {[STORE]: JSON.stringify({paused: true, direction: -50})}});
  page.card.applyTo(null, () => {});
  page.sentAs("visible", {visible: false}, "the pause is pushed at the field, not just drawn on the button");
  page.sentAs("motion", {direction: -0.5}, "and so is the direction the reader left it at");
  assert.equal(page.hud.querySelector("#hud-pause").textContent, "snow");
});
