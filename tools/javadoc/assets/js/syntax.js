/**
 * @file The Java highlighter and the source views for pages built with -linksource.
 *
 * Loaded as a classic script, deferred, and linked by every page: the example blocks
 * of a doc comment are on pages of every kind, and they are coloured here whether or
 * not the build embedded any source. Source itself stays a script's feature - a
 * reader with script off runs none of it, and the stylesheet hides the source block
 * and every control that asks for it when the script never arrives.
 *
 * Three jobs, one file, because all three read the same markup and share the line
 * machine. The first colours the source panes: the generator already splits a file
 * into one span per line, because that is the seam a member's snippet is cut along,
 * so there is nothing to discover and nothing to reflow - each line's text is
 * replaced where it stands. State carries from line to line, because Java lets a
 * block comment and a text block run over lines: a highlighter that restarts at
 * every newline colours the middle of a comment as code, which is the single most
 * common way this goes wrong.
 *
 * The second colours the pre blocks of a doc comment with that same machine, one
 * block at a time, and leaves any block holding markup of its own alone - a link the
 * reader can follow beats a colour.
 *
 * The third opens the snippets. A class page holds its file once, in the source
 * section at the foot of the page, and each member's "Source" control cuts that
 * member's lines out of it into a pane under the declaration - so a class of 16000
 * lines ships its source once per page, not once per member, and there is no second
 * copy of the source anywhere else in the documentation. The controls are buttons:
 * there is nowhere else to go.
 *
 * Five classes are emitted by the colouring, and the main stylesheet colours exactly
 * those: tokKey, tokCom, tokStr, tokNum, tokAnno. Anything left uncoloured keeps the
 * page's own ink, which is most of the file and the whole point of keeping this
 * lean.
 *
 * All of it sits inside one function. This is a classic script, so anything at its
 * top level lands in the page's global scope, where search.js - the other classic
 * script - has already declared names like escapeHtml and isDigit. Two top-level
 * consts of one name in one global scope is a SyntaxError that kills whichever
 * script parses second, and that reader would lose search.
 * @license AGPL3 or later
 */
(function () {
  "use strict";

  /**
   * Reserved words, plus the contextual ones (var, record, sealed, permits, yield)
   * that the tree uses as keywords rather than as identifiers.
   */
  const KEYWORDS = new Set(("abstract assert boolean break byte case catch char class const continue "
          + "default do double else enum extends final finally float for goto if implements import "
          + "instanceof int interface long native new package private protected public return short "
          + "static strictfp super switch synchronized this throw throws transient try void volatile "
          + "while var record sealed permits yield true false null").split(" "));

  /** Wraps text so it can be written back as HTML without the code's own angle brackets. */
  const escapeHtml = (text) =>
      text.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");

  /** Whether a character can start a Java identifier. */
  const isWordStart = (c) =>
      (c >= "a" && c <= "z") || (c >= "A" && c <= "Z") || c === "_" || c === "$";

  /** Whether a character is a decimal digit. */
  const isDigit = (c) => c >= "0" && c <= "9";

  /**
   * Colours one line of source.
   *
   * @param {string} line the line's text, as the browser decoded it
   * @param {string} open "" while in code, "/*" inside a block comment, and the three
   *         quote characters inside a text block - the state the lines above left
   * @returns {{html: string, open: string}} the line's new markup and the state it
   *          leaves for the line below
   */
  function colourLine(line, open) {
      const out = [];
      let plain = "";
      let i = 0;
      const n = line.length;

      const flush = () => {
          if (plain) {
              out.push(escapeHtml(plain));
              plain = "";
          }
      };
      // Every token flushes the plain run before it, so the pieces stay in the
      // order the source wrote them.
      const tok = (kind, text) => {
          flush();
          out.push(`<span class="tok${kind}">${escapeHtml(text)}</span>`);
      };

      while (i < n) {
          const c = line.charAt(i);

          if (open === '"""') {
              const stop = line.indexOf('"""', i);
              const end = stop < 0 ? n : stop + 3;
              tok("Str", line.slice(i, end));
              i = end;
              if (stop >= 0) {
                  open = "";
              }
              continue;
          }

          if (open === "/*") {
              const close = line.indexOf("*/", i);
              const end = close < 0 ? n : close + 2;
              tok("Com", line.slice(i, end));
              i = end;
              if (close >= 0) {
                  open = "";
              }
              continue;
          }

          if (c === "/" && line.charAt(i + 1) === "/") {
              tok("Com", line.slice(i));
              break;
          }

          if (c === "/" && line.charAt(i + 1) === "*") {
              open = "/*";
              continue;
          }

          if (line.startsWith('"""', i)) {
              open = '"""';
              continue;
          }

          if (c === '"') {
              let j = i + 1;
              while (j < n) {
                  if (line.charAt(j) === "\\") {
                      j += 2;
                  } else if (line.charAt(j) === '"') {
                      break;
                  } else {
                      j++;
                  }
              }
              if (j >= n) {
                  // No closing quote on this line. Java has no single-line string
                  // that runs off the end of one, so this is an apostrophe or a
                  // quote the source itself does not pair: leave it plain rather
                  // than colour everything after it as a string.
                  plain += line.slice(i);
                  break;
              }
              tok("Str", line.slice(i, j + 1));
              i = j + 1;
              continue;
          }

          if (c === "'") {
              let j = i + 1;
              while (j < n && line.charAt(j) !== "'" && line.charAt(j) !== "\\") {
                  j++;
              }
              if (j < n && line.charAt(j) === "'" && j > i + 1) {
                  tok("Str", line.slice(i, j + 1));
                  i = j + 1;
                  continue;
              }
              plain += c;
              i++;
              continue;
          }

          if (c === "@" && isWordStart(line.charAt(i + 1))) {
              let j = i + 1;
              while (j < n && (isWordStart(line.charAt(j)) || isDigit(line.charAt(j)))) {
                  j++;
              }
              tok("Anno", line.slice(i, j));
              i = j;
              continue;
          }

          if (isWordStart(c)) {
              let j = i + 1;
              while (j < n && (isWordStart(line.charAt(j)) || isDigit(line.charAt(j)))) {
                  j++;
              }
              const word = line.slice(i, j);
              if (KEYWORDS.has(word)) {
                  tok("Key", word);
              } else {
                  plain += word;
              }
              i = j;
              continue;
          }

          // A digit that does not follow a word character or a dot: 1e9 and 0x1f
          // start here, while the 2 in foo.2f and x1 does not.
          if (isDigit(c) && !(isWordStart(line.charAt(i - 1)) || isDigit(line.charAt(i - 1))
                  || line.charAt(i - 1) === "." || line.charAt(i - 1) === "_")) {
              let j = i + 1;
              while (j < n) {
                  const d = line.charAt(j);
                  if (isWordStart(d) || isDigit(d) || d === "." || d === "_") {
                      j++;
                  } else if ((d === "-" || d === "+")
                          && (line.charAt(j - 1) === "e" || line.charAt(j - 1) === "E")) {
                      j++;
                  } else {
                      break;
                  }
              }
              tok("Num", line.slice(i, j));
              i = j;
              continue;
          }

          plain += c;
          i++;
      }

      flush();
      return { html: out.join(""), open };
  }

  /**
   * Highlights every source pane on the page, carrying comment and text-block state
   * down each pane's lines in document order. A pane inside a closed disclosure is
   * still in the document, so the class page's own source is coloured before the
   * reader ever opens it.
   */
  function highlightSource() {
      for (const pane of document.querySelectorAll("div.sourceContainer pre")) {
          let open = "";
          for (const line of pane.querySelectorAll("span[id^='line-']")) {
              const result = colourLine(line.textContent, open);
              open = result.open;
              line.innerHTML = result.html;
          }
      }
  }

  /**
   * Colours the example blocks in the comments.
   *
   * A pre in a doc comment is code the reader is meant to copy, and the generator
   * writes it as plain text, so every one of them is monochrome until this runs. The
   * same line machine that colours the source panes colours it, and the state carries
   * down the block for the same reason: a block comment or a text block in an example
   * runs on past the line it starts on.
   *
   * A block with element children is left alone. An example that links to a class or
   * carries a code span holds markup this would flatten into text, and a link the
   * reader can follow beats a colour.
   */
  function colourExamples() {
      for (const pre of document.querySelectorAll("main pre")) {
          if (pre.closest("div.sourceContainer") || pre.children.length) {
              continue;
          }
          let open = "";
          const lines = [];
          for (const line of pre.textContent.split("\n")) {
              const result = colourLine(line, open);
              open = result.open;
              lines.push(result.html);
          }
          pre.innerHTML = lines.join("\n");
      }
  }

  /**
   * Indexes a source block by line number: the gutter span and the code span for
   * each line of the file.
   *
   * @param {Element} block the {@code div.sourceContainer} holding the file
   * @returns {Map<number, {gutter: Element, code: Element}>} one entry per line
   */
  function indexLines(block) {
      const index = new Map();
      for (const node of block.querySelector("pre").children) {
          if (node.classList.contains("sourceLineNo")) {
              index.set(Number(node.textContent), { gutter: node });
          } else if (node.id.startsWith("line-")) {
              const entry = index.get(Number(node.id.slice(5)));
              if (entry) {
                  entry.code = node;
              }
          }
      }
      return index;
  }

  /**
   * Copies one line of an indexed block into a snippet pane.
   *
   * @param {DocumentFragment} target the pane's fragment to fill
   * @param {Map<number, {gutter: Element, code: Element}>} index the block's lines
   * @param {number} number the line to copy
   */
  function copyLine(target, index, number) {
      const entry = index.get(number);
      if (!entry) {
          return;
      }
      target.appendChild(entry.gutter.cloneNode(true));
      const code = entry.code.cloneNode(true);
      // The ids belong to the block. A clone that keeps one would give the document
      // two of it and leave the link that jumps to the original landing on whichever
      // of the two the browser finds first.
      code.removeAttribute("id");
      target.appendChild(code);
      target.appendChild(document.createTextNode("\n"));
  }

  /**
   * Opens or closes one member's snippet, filling the pane from the page's source
   * block the first time the reader opens it.
   *
   * @param {Element} toggle the control that was clicked
   * @param {Element} block the page's source block, the one copy of the file
   */
  function toggleSnippet(toggle, block) {
      // The control trails the declaration, inside the signature; the pane goes
      // just below that signature, not inside it, so the signature bar keeps its
      // own frame and the code reads as what follows the declaration.
      const host = toggle.closest("div.memSig") || toggle;
      let pane = host.nextElementSibling;
      if (!pane || !pane.classList.contains("sourcePane")) {
          pane = document.createElement("div");
          // sourceContainer as well as sourcePane: the snippet is the same pane as
          // the full source, frame, gutter and colours included.
          pane.className = "sourcePane sourceContainer";
          host.insertAdjacentElement("afterend", pane);
      }
      if (toggle.getAttribute("aria-expanded") === "true") {
          toggle.setAttribute("aria-expanded", "false");
          pane.hidden = true;
          return;
      }
      if (!pane.hasChildNodes()) {
          // The gutter is sized from the block's own digit count, so a snippet of a
          // 16000-line class lines its numbers up with the full listing.
          pane.style.setProperty("--line-digits", block.style.getPropertyValue("--line-digits"));
          // Indexed once per page and kept on the block: a class with 400 members
          // does not walk 16000 lines again for each of them.
          const index = block.sourceLines || (block.sourceLines = indexLines(block));
          const pre = document.createElement("pre");
          for (let line = Number(toggle.dataset.sourceStart);
                  line <= Number(toggle.dataset.sourceEnd); line++) {
              copyLine(pre, index, line);
          }
          pane.appendChild(pre);
      }
      toggle.setAttribute("aria-expanded", "true");
      pane.hidden = false;
  }

  /**
   * Opens the class page's source section when the address points at it, so a badge
   * click or a shared link lands on the code rather than on a closed disclosure.
   */
  function revealSourceTarget() {
      if (location.hash !== "#class-source") {
          return;
      }
      const details = document.querySelector("details.sourceDetails");
      if (details) {
          details.open = true;
      }
  }

  /**
   * Makes the breadcrumb's source badge do what its title says.
   *
   * The badge is an anchor at the source section, so the browser jumps there and
   * leaves the disclosure closed - and once the address carries the fragment, a
   * later click changes nothing at all. Opening the disclosure and scrolling it
   * into view is what the reader asked for by clicking it.
   * @returns {void}
   */
  function followSourceBadge() {
      for (const badge of document.querySelectorAll("a.sourceLink")) {
          badge.addEventListener("click", (event) => {
              const details = document.querySelector("details.sourceDetails");
              if (!details) {
                  return;
              }
              event.preventDefault();
              details.open = true;
              details.scrollIntoView({behavior: "smooth", block: "start"});
              history.replaceState(null, "", badge.getAttribute("href"));
          });
      }
  }

  // The example blocks in the comments are on pages of every kind, so they are
  // coloured whether or not this build embedded any source.
  colourExamples();

  // The script is deferred, so the document is parsed by the time this runs. The
  // guard is for a page with no source block: without the block there is nothing to
  // colour and nothing for a snippet to be cut out of.
  const block = document.querySelector("section.sourceView div.sourceContainer");
  if (block) {
      highlightSource();
      for (const toggle of document.querySelectorAll("button.sourceToggle")) {
          toggle.addEventListener("click", () => toggleSnippet(toggle, block));
      }
      revealSourceTarget();
      followSourceBadge();
      window.addEventListener("hashchange", revealSourceTarget);
  }

})();
