/**
 * @file The documentation search box, shared by the navbar and the search page.
 *
 * Loaded as a classic script rather than a module, because it and the generated
 * index files reach each other through globals: the five {@code *SearchIndex}
 * arrays, {@code pathtoroot}, {@code indexFilesLoaded()} and
 * {@code updateSearchResults()}. A module would keep those names to itself.
 *
 * The strings are English only, matching the rest of the fork's assets.
 * @author dr|z3d
 * @license AGPL3 or later
 */
"use strict";

const messages = {
  enterTerm: "Enter a search term",
  noResult: "No results found",
  oneResult: "Found one result",
  manyResults: "Found {0} results",
  loading: "Loading search index...",
  searching: "Searching...",
  redirecting: "Redirecting to first result...",
};

const categories = {
  modules: "Modules",
  packages: "Packages",
  types: "Classes and Interfaces",
  members: "Members",
  searchTags: "Search Tags",
};

/* Element descriptors, indexed by IndexItem.Kind. The second entry, where present,
 * is the lower-case form used mid-sentence. */
const itemDesc = [
  ["Enum constant in {0}"],
  ["Variable in {0}"],
  ["Static variable in {0}"],
  ["Constructor for {0}"],
  ["Element in {0}"],
  ["Method in {0}"],
  ["Static method in {0}"],
  ["Record component of {0}"],
  ["Annotation Interface", "annotation interface"],
  ["Enum Class", "enum class"],
  ["Interface", "interface"],
  ["Record Class", "record class"],
  ["Class", "class"],
  ["Exception Class", "exception class"],
  ["Search tag in {0}"],
  ["System property in {0}"],
  ["Section in {0}"],
  ["External specification in {0}"],
  ["Summary Page"],
];

const pkgDesc = "Package";
const mdlDesc = "Module";
const pkgDescLower = "package";
const mdlDescLower = "module";
const inDesc = "{0} in {1}";

const NO_MATCH = {};
const MAX_RESULTS = 300;
const UNICODE_LETTER = 0;
const UNICODE_DIGIT = 1;
const UNICODE_OTHER = 2;

const checkUnnamed = (name, separator) =>
  (name === "<Unnamed>" || !name ? "" : name + separator);

const escapeHtml = (str) => str.replace(/</g, "&lt;").replace(/>/g, "&gt;");

/**
 * Wraps the matched character ranges of {@code str} in highlight spans, escaping
 * everything else.
 */
function getHighlightedText(str, boundaries, from, to) {
  let start = from;
  let text = "";
  for (let i = 0; i < boundaries.length; i += 2) {
    const b0 = boundaries[i];
    const b1 = boundaries[i + 1];
    if (b0 >= to || b1 <= from) continue;
    text += escapeHtml(str.slice(start, Math.max(start, b0)));
    text += "<span class='resultHighlight'>";
    text += escapeHtml(str.slice(Math.max(start, b0), Math.min(to, b1)));
    text += "</span>";
    start = Math.min(to, b1);
  }
  text += escapeHtml(str.slice(start, to));
  return text;
}

/** The module directory a result lives under, or "" for the unnamed module. */
function getURLPrefix(item, category) {
  const slash = "/";
  if (category === "modules") return item.l + slash;
  if (category === "packages" && item.m) return item.m + slash;
  if (category === "types" || category === "members") {
    if (item.m) return item.m + slash;
    const owner = packageSearchIndex.find((it) => it.m && item.p === it.l);
    if (owner) {
      item.m = owner.m;
      return owner.m + slash;
    }
  }
  return "";
}

/** The page a result links to, cached on the item after the first call. */
function getURL(item, category) {
  if (item.url) return item.url;
  let url = getURLPrefix(item, category);
  switch (category) {
    case "modules":
      url += "module-summary.html";
      break;
    case "packages":
      url = item.u || url + item.l.replace(/\./g, "/") + "/package-summary.html";
      break;
    case "types":
      url = item.u || url + checkUnnamed(item.p, "/").replace(/\./g, "/") + item.l + ".html";
      break;
    case "members":
      url += checkUnnamed(item.p, "/").replace(/\./g, "/") + item.c + ".html#";
      url += item.u || item.l;
      break;
    case "searchTags":
      url += item.u;
      break;
  }
  item.url = url;
  return url;
}

/**
 * Builds the matcher for one query term. Each token becomes a capture pair (the
 * matched text and the gap after it) so findMatch can score how tightly the query
 * hugs the name.
 */
function createMatcher(term, camelCase) {
  if (camelCase && !isUpperCase(term)) return null;
  let pattern = "";
  const upperCase = [];
  term.trim().split(/\s+/).forEach((w, index, array) => {
    const tokens = w.split(/(?=[\p{Lu},.()<>?[\/])/u);
    tokens.forEach((s, i) => {
      /* ',' and '?' are the only delimiters commonly followed by a space in a
       * java signature, so allow an optional gap after them. */
      pattern += "(" + escapeUnicodeRegex(s).replace(/[,?]/g, "$&\\s*?") + ")";
      upperCase.push(false);
      if (i === tokens.length - 1 && index < array.length - 1) {
        /* A space between terms matches any run of delimiters. */
        pattern += "(.*?)";
        upperCase.push(isUpperCase(s[0]));
      } else {
        if (!camelCase && isUpperCase(s) && s.length === 1) {
          pattern += "()";
        } else {
          pattern += "([\\p{L}\\p{Nd}\\p{Sc}<>?[\\]]*?)";
        }
        upperCase.push(isUpperCase(s[0]));
      }
    });
  });
  const re = new RegExp(pattern, camelCase ? "gu" : "gui");
  re.upperCase = upperCase;
  return re;
}

/* Unicode regular expressions do not allow certain characters to be escaped. */
const escapeUnicodeRegex = (pattern) => pattern.replace(/[\[\]{}()*+?.\\^$|\s]/g, "\\$&");

/**
 * Scores one candidate name against a matcher, returning the match with its
 * highlight boundaries and a score, or NO_MATCH.
 */
function findMatch(matcher, input, startOfName, endOfName, prefixLength) {
  let from = startOfName;
  matcher.lastIndex = from;
  let match = matcher.exec(input);
  /* Expand the search area back through package separators until a match lands on
   * the name, or we run out of string. */
  while (!match || match.index + match[0].length < startOfName || endOfName < match.index) {
    if (from === 0) return NO_MATCH;
    from = input.lastIndexOf(".", from - 2) + 1;
    matcher.lastIndex = from;
    match = matcher.exec(input);
  }
  const boundaries = [];
  const matchEnd = match.index + match[0].length;
  let score = 5;
  let start = match.index;
  let prevEnd = -1;
  for (let i = 1; i < match.length; i += 2) {
    const charType = getCharType(input[start]);
    /* Capturing groups come in pairs: matched text, then the gap after it. */
    boundaries.push(start, start + match[i].length);
    const prevChar = input[start - 1] || "";
    const nextChar = input[start + 1] || "";
    if (start !== 0 && start !== startOfName) {
      if (charType === UNICODE_DIGIT && getCharType(prevChar) === UNICODE_DIGIT) {
        return NO_MATCH; /* A numeric token must match at its first digit. */
      } else if (charType === UNICODE_LETTER && getCharType(prevChar) === UNICODE_LETTER) {
        if (!isUpperCase(input[start]) || (!isLowerCase(prevChar) && !isLowerCase(nextChar))) {
          /* Not returning NO_MATCH below is what lets an upper-case query match. */
          if (!matcher.upperCase[i] || start !== prevEnd) {
            return NO_MATCH;
          } else if (!isUpperCase(input[start])) {
            score -= 1.0;
          }
        }
      }
    }
    prevEnd = start + match[i].length;
    start += match[i].length + match[i + 1].length;
    if (match[i + 1]) score -= rateDistance(match[i + 1]);
  }
  if (startOfName < match.index) {
    score -= rateDistance(input.substring(startOfName, match.index));
  }
  const matchIncludesContaining = match.index < startOfName;
  if (matchEnd < endOfName && input[matchEnd - 1] !== ".") {
    const factor = matchIncludesContaining ? 0.1 : 0.8;
    score -= rateDistance(input.substring(matchEnd, endOfName)) * factor;
  }
  if (prefixLength < match.index && prefixLength < startOfName) {
    const factor = matchIncludesContaining ? 0.8 : 0.4;
    score -= rateDistance(input.substring(prefixLength, Math.min(match.index, startOfName))) * factor;
  }
  if (prefixLength > 0) {
    score -= rateDistance(input.substring(0, prefixLength)) * 0.2;
  }
  if (matchEnd === prefixLength) score -= 0.1; /* Constructors rank a little lower. */
  return score > 0 ? { input, score, boundaries } : NO_MATCH;
}

const isLetter = (s) => /\p{L}/u.test(s);
const isUpperCase = (s) => /\p{Lu}/u.test(s);
const isLowerCase = (s) => /\p{Ll}/u.test(s);
const isDigit = (s) => /\p{Nd}/u.test(s);
const getCharType = (s) => (isLetter(s) ? UNICODE_LETTER : isDigit(s) ? UNICODE_DIGIT : UNICODE_OTHER);

/* Distance penalty: more word boundaries and camel-case humps means a looser match. */
const rateDistance = (str) =>
  (!str ? 0
    : (str.split(/\b|(?<=[\p{Ll}_])\p{Lu}/u).length * 0.1 + (isUpperCase(str[0]) ? 0.08 : 0)));

/**
 * Runs the query against every index and hands the merged, ranked results to
 * {@code response}. If the indexes have not all arrived yet, it re-arms itself via
 * {@code updateSearchResults} so the search re-runs once they load.
 */
function doSearch(request, response) {
  const term = request.term.trim();
  const maxResults = request.maxResults || MAX_RESULTS;
  const matcher = {
    plainMatcher: createMatcher(term, false),
    camelCaseMatcher: createMatcher(term, true),
  };
  const indexLoaded = indexFilesLoaded();

  const getPrefix = (item, category) => {
    switch (category) {
      case "packages":
        return checkUnnamed(item.m, "/");
      case "types":
      case "members":
        return checkUnnamed(item.p, ".");
      default:
        return "";
    }
  };

  const getClassPrefix = (item, category) =>
    (category === "members" && (!item.k || (item.k < 8 && item.k !== "3")) ? item.c + "." : "");

  const searchIndex = (indexArray, category) => {
    const matches = [];
    if (!indexArray) {
      if (!indexLoaded) matches.push({ l: messages.loading, category });
      return matches;
    }
    indexArray.forEach((item) => {
      const prefix = getPrefix(item, category);
      const classPrefix = getClassPrefix(item, category);
      let simpleName = classPrefix + item.l;
      if (item.d) simpleName += " - " + item.d;
      const qualName = prefix + simpleName;
      const startOfName = classPrefix.length + prefix.length;
      const endOfName = category === "members" && qualName.indexOf("(", startOfName) > -1
        ? qualName.indexOf("(", startOfName)
        : qualName.length;
      let m = findMatch(matcher.plainMatcher, qualName, startOfName, endOfName, prefix.length);
      if (m === NO_MATCH && matcher.camelCaseMatcher) {
        m = findMatch(matcher.camelCaseMatcher, qualName, startOfName, endOfName, prefix.length);
      }
      if (m !== NO_MATCH) {
        m.indexItem = item;
        m.name = simpleName;
        m.category = category;
        if (m.boundaries[0] < prefix.length) {
          m.name = qualName;
        } else {
          m.boundaries = m.boundaries.map((b) => b - prefix.length);
        }
        matches.push(m);
      }
    });
    return matches.sort((e1, e2) =>
      e2.score - e1.score || (category !== "members" ? e1.name.localeCompare(e2.name) : 0),
    ).slice(0, maxResults);
  };

  const result = searchIndex(moduleSearchIndex, "modules")
    .concat(searchIndex(packageSearchIndex, "packages"))
    .concat(searchIndex(typeSearchIndex, "types"))
    .concat(searchIndex(memberSearchIndex, "members"))
    .concat(searchIndex(tagSearchIndex, "searchTags"));

  updateSearchResults = indexLoaded ? () => {} : () => doSearch(request, response);
  response(result);
}

const getResultLabel = (item) =>
  (item.l ? item.l : getHighlightedText(item.name, item.boundaries, 0, item.name.length));

/** The "Method in Foo" style second line under a result. */
function getResultDescription(item) {
  if (!item.indexItem) return "";
  switch (item.category) {
    case "members": {
      const typeName = checkUnnamed(item.indexItem.p, ".") + item.indexItem.c;
      const typeDesc = getEnclosingTypeDesc(item.indexItem);
      const kind = itemDesc[item.indexItem.k || 5][0];
      return kind.replace("{0}", typeDesc + " " + typeName);
    }
    case "types": {
      const pkgName = checkUnnamed(item.indexItem.p, "");
      const kind = itemDesc[item.indexItem.k || 12][0];
      if (!pkgName) {
        /* The "All Classes" summary page and the unnamed package. */
        return item.indexItem.k === "18" ? kind : kind + " " + item.indexItem.l;
      }
      return getEnclosingDescription(kind, pkgDescLower, pkgName);
    }
    case "packages": {
      if (item.indexItem.k === "18") return itemDesc[item.indexItem.k][0]; /* "All Packages" */
      if (!item.indexItem.m) return pkgDesc + " " + item.indexItem.l;
      return getEnclosingDescription(pkgDesc, mdlDescLower, item.indexItem.m);
    }
    case "modules":
      return mdlDesc + " " + item.indexItem.l;
    case "searchTags": {
      const holder = item.indexItem.h;
      const kind = itemDesc[item.indexItem.k || 14][0];
      return holder ? kind.replace("{0}", holder) : kind;
    }
  }
  return "";
}

const getEnclosingDescription = (elem, desc, label) =>
  inDesc.replace("{0}", elem).replace("{1}", desc + " " + label);

/** The kind word ("class", "interface", ...) of the type a member belongs to. */
function getEnclosingTypeDesc(item) {
  if (!item.typeDesc) {
    const it = typeSearchIndex.find((t) => t.l === item.c && t.p === item.p && t.m === item.m);
    if (it) item.typeDesc = itemDesc[it.k || 12][1];
  }
  return item.typeDesc || "";
}

window.addEventListener("load", () => {
  const empty = (el) => { if (el) el.replaceChildren(); };
  const setContent = (el, text) => { if (el) el.textContent = text; };

  const input = document.querySelector("#searchInput, #searchPageInput");
  const reset = document.querySelector("#searchReset, #searchPageReset");
  const resultSection = document.querySelector("#searchResultsSection");
  const resultContainer = document.querySelector("#searchResultsContainer");
  const redirectBox = document.querySelector("#searchPageDetails");

  let overlay = null;
  let selectedLink = null;
  let searchTerm = "";
  let activeTab = "";
  let fixedTab = false;
  let visibleTabs = [];
  let redirect = false;
  let timeout;

  const MIN_TABBED_RESULTS = 10;

  function renderResults(result) {
    empty(resultContainer);

    if (!result.length) {
      const p = document.createElement("p");
      p.textContent = messages.noResult;
      resultContainer.appendChild(p);
      return;
    }

    const r = { types: [], members: [], packages: [], modules: [], searchTags: [] };
    for (const item of result) r[item.category].push(item);

    if (!activeTab || r[activeTab].length === 0) {
      activeTab = Object.keys(r).find((category) => r[category].length > 0) || "";
    }

    if (redirect && activeTab) {
      const firstItem = r[activeTab][0];
      window.location = pathtoroot + getURL(firstItem.indexItem, firstItem.category);
      input.value = "";
      return;
    }

    if (searchTerm.endsWith(".") && result.length > MIN_TABBED_RESULTS) {
      if (activeTab === "types" && r.members.length > r.types.length) {
        activeTab = "members";
      } else if (activeTab === "packages" && r.types.length > r.packages.length) {
        activeTab = "types";
      }
    }

    const categoryCount = Object.keys(r).reduce((prev, curr) => prev + (r[curr].length > 0 ? 1 : 0), 0);
    visibleTabs = [];

    let tableTabs = document.createElement("div");
    tableTabs.className = "tableTabs";
    const resultTable = document.createElement("div");
    resultTable.className = "resultTable";

    for (const key in r) {
      if (!Object.hasOwn(r, key) || !r[key].length) continue;
      const count = r[key].length >= 1000 ? "1000+" : String(r[key].length);

      if (result.length > MIN_TABBED_RESULTS && categoryCount > 1) {
        const btn = document.createElement("button");
        btn.id = `result-tab-${key}`;
        btn.tabIndex = -1;
        btn.classList.add("pageSearchHeader");

        const labelSpan = document.createElement("span");
        setContent(labelSpan, categories[key]);
        const countSpan = document.createElement("span");
        countSpan.style.fontWeight = "normal";
        countSpan.textContent = ` (${count})`;
        labelSpan.appendChild(countSpan);
        btn.appendChild(labelSpan);

        btn.addEventListener("click", () => {
          fixedTab = true;
          renderResult(key, btn);
        });
        tableTabs.appendChild(btn);
        visibleTabs.push(key);
      } else {
        const header = document.createElement("span");
        header.className = "pageSearchHeader";
        header.appendChild(document.createTextNode(categories[key]));
        const countSpan = document.createElement("span");
        countSpan.style.fontWeight = "normal";
        countSpan.textContent = ` (${count})`;
        header.appendChild(countSpan);
        tableTabs.appendChild(header);

        (categoryCount > 1 ? resultTable : resultContainer).appendChild(tableTabs);
        renderItems(r[key], resultTable);

        tableTabs = document.createElement("div");
        tableTabs.className = "tableTabs";
      }
    }

    if (activeTab && result.length > MIN_TABBED_RESULTS && categoryCount > 1) {
      resultContainer.appendChild(tableTabs);
      const activeBtn = document.querySelector(`button#result-tab-${activeTab}`);
      if (activeBtn) {
        activeBtn.classList.add("activeTableTab");
        activeBtn.tabIndex = 0;
      }
      renderItems(r[activeTab], resultTable);
    }

    resultContainer.appendChild(resultTable);

    function renderResult(category, button) {
      activeTab = category;
      resultContainer.querySelectorAll("div.resultTable").forEach((el) => el.remove());
      resultContainer.appendChild(renderItems(r[activeTab]));

      const siblings = Array.from(button.parentElement?.children ?? []).filter((n) => n !== button);
      siblings.forEach((sib) => {
        sib.classList?.remove("activeTableTab");
        if (sib instanceof HTMLElement) sib.tabIndex = -1;
      });
      button.classList.add("activeTableTab");
      button.tabIndex = 0;
      setSearchUrl();
    }
  }

  const selectTab = (category) => {
    const btn = document.querySelector(`button#result-tab-${category}`);
    if (!btn) return;
    btn.focus();
    btn.dispatchEvent(new MouseEvent("click"));
  };

  const setSelected = (link) => {
    if (selectedLink) {
      selectedLink.classList.remove("selected");
      selectedLink.blur();
    }
    if (link) {
      link.classList.add("selected");
      link.focus({ focusVisible: true });
      link.scrollIntoView({ block: "nearest" });
    }
    selectedLink = link;
  };

  const renderItems = (items, table) => {
    let el = table;
    if (!el) {
      el = document.createElement("div");
      el.className = "resultTable";
    }
    items.forEach((item) => renderItem(item, el));
    return el;
  };

  const renderItem = (item, table) => {
    const link = document.createElement("a");
    link.href = pathtoroot + getURL(item.indexItem, item.category);
    link.tabIndex = 0;
    link.className = "searchResultLink";
    link.addEventListener("focus", () => {
      if (!link.classList.contains("selected")) setSelected(link);
    });
    link.addEventListener("blur", () => {
      if (link.classList.contains("selected")) setSelected(null);
    });
    link.addEventListener("click", closeSearch);

    const labelSpan = document.createElement("span");
    labelSpan.className = "searchResultLabel";
    labelSpan.innerHTML = getResultLabel(item);

    const descSpan = document.createElement("span");
    descSpan.className = "searchResultDesc";
    descSpan.innerHTML = getResultDescription(item);

    link.appendChild(labelSpan);
    link.appendChild(descSpan);
    table.appendChild(link);
  };

  const scheduleSearch = () => {
    if (timeout) clearTimeout(timeout);
    timeout = setTimeout(search, 200);
  };

  function search() {
    setSearchUrl();
    const term = (searchTerm = input.value.trim());
    if (term === "") {
      clearResult();
    } else {
      doSearch({ term, maxResults: 1200 }, renderResults);
    }
  }

  function setSearchUrl() {
    const query = input.value.trim();
    if (input.id === "searchInput") {
      /* The navbar box mirrors its query onto the search-page link, so opening the
       * page carries the search over. */
      const link = document.getElementById("searchPageLink");
      let href = pathtoroot + "search.html?q=" + encodeURI(query);
      if (activeTab && fixedTab) href += "&c=" + activeTab;
      link.href = href;
    } else {
      let url = document.location.pathname;
      if (query) {
        url += "?q=" + encodeURI(query);
        if (activeTab && fixedTab) url += "&c=" + activeTab;
      }
      history.replaceState({ query }, "", url);
    }
  }

  function clearResult() {
    activeTab = "";
    fixedTab = false;
    empty(resultContainer);
    reset.style.visibility = input.value ? "visible" : "hidden";
    setSearchUrl();
  }

  function openSearch() {
    resultSection.style.display = "block";
    if (input.id !== "searchInput" || overlay) return;

    /* The navbar box is lifted into a full-width overlay over the page. */
    overlay = document.createElement("div");
    overlay.className = "overlay";
    document.querySelector("header")?.appendChild(overlay);
    overlay.addEventListener("click", closeSearch);
    overlay.style.display = "block";
    document.body.style.setProperty("overflow-y", "hidden");

    const inputDiv = document.getElementById("searchInputContainer");
    inputDiv.appendChild(input);
    inputDiv.appendChild(reset);
    input.focus();

    if (input.value) {
      input.select();
      search();
    }
  }

  function closeSearch() {
    clearResult();
    resultSection.style.display = "none";
    if (overlay) {
      const inputDiv = document.querySelector("div.subNav div.navListSearch");
      inputDiv.appendChild(input);
      inputDiv.appendChild(reset);
      overlay.remove();
      overlay = null;
      document.body.style.removeProperty("overflow-y");
    }
  }

  input.addEventListener("input", () => {
    redirect = false;
    if (redirectBox) redirectBox.checked = false;
    reset.style.visibility = input.value ? "visible" : "hidden";
    scheduleSearch();
  });

  input.addEventListener("focus", openSearch);
  input.addEventListener("mouseup", (e) => e.preventDefault());

  window.addEventListener("hashchange", closeSearch);

  document.addEventListener("keydown", (e) => {
    if (e.ctrlKey || e.altKey || e.metaKey || resultSection.style.display !== "block") return;

    if (e.key === "Escape") {
      if (input.value) {
        input.value = "";
        input.focus();
        clearResult();
      } else {
        closeSearch();
        input.blur();
      }
      e.preventDefault();
      return;
    }

    if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
      if (activeTab && visibleTabs.length > 1 && e.target !== input) {
        const tab = visibleTabs.indexOf(activeTab);
        const newTab = e.key === "ArrowLeft"
          ? Math.max(0, tab - 1)
          : Math.min(visibleTabs.length - 1, tab + 1);
        if (newTab !== tab) selectTab(visibleTabs[newTab]);
        e.preventDefault();
      }
    } else if (e.key === "ArrowUp" || e.key === "ArrowDown") {
      const links = Array.from(document.querySelectorAll("div.resultTable > a.searchResultLink"));
      const current = links.indexOf(selectedLink);
      if (e.key === "ArrowUp" || (e.key === "Tab" && e.shiftKey)) {
        if (current > 0) {
          setSelected(links[current - 1]);
        } else {
          setSelected(null);
          input.focus();
        }
      } else if (e.key === "ArrowDown" && current < links.length - 1) {
        setSelected(links[current + 1]);
      }
      e.preventDefault();
    } else if (e.target !== input && (e.key.length === 1 || e.key === "Backspace")) {
      /* Any printable key jumps back to the box so typing is never lost. */
      setSelected(null);
      input.focus();
      e.preventDefault();
    }
  });

  reset.addEventListener("click", () => {
    input.value = "";
    input.focus();
    clearResult();
  });

  /* Enable the controls: they ship disabled so a reader without script never sees
   * a box that does nothing. */
  input.disabled = false;
  input.setAttribute("autocapitalize", "off");
  reset.disabled = false;
  if (redirectBox) {
    redirectBox.disabled = false;
    redirectBox.checked = redirect;
    redirectBox.addEventListener("change", () => {
      redirect = redirectBox.checked;
      if (redirect && input.value) search();
    });
  }

  const urlParams = new URLSearchParams(window.location.search);
  if (urlParams.has("q")) {
    input.value = urlParams.get("q");
    reset.style.visibility = input.value ? "visible" : "hidden";
  }
  if (urlParams.has("c")) {
    activeTab = urlParams.get("c");
    fixedTab = true;
  }
  // The search page carries no control for this setting, so the parameter is the
  // only way to ask for it - which is what a link from elsewhere can do.
  if (urlParams.get("r")) {
    redirect = true;
    if (redirectBox) redirectBox.checked = true;
  }
  if (input.value) search();
  if (input.id === "searchPageInput") {
    input.select();
    input.focus();
  }
});
