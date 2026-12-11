/**
 * @module type-tree
 * @description The sidebar's type-hierarchy tree.
 *
 * The type tree is not in the HTML: the doclet writes it as an index under tree/
 * and it is fetched here, the roots once and a package's children the first time
 * that package is opened. Inlining it would add the whole catalogue of types to
 * every page.
 *
 * Each branch is a {@code <details>} element, so opening and closing one is native
 * rather than scripted: it works with the keyboard, it is announced correctly, and
 * if the script fails to load, whatever was already expanded stays usable. Which
 * package and class branches the reader left open is kept in sessionStorage so it
 * survives a move between pages; which module section stands open is decided by the
 * page being read, and opening another closes it - the sections are a concertina.
 *
 * The sidebar markup is emitted twice - once in the navigation bar for narrow
 * screens and once beside the text column - so each copy gets its own view of the
 * tree while the index is fetched once and shared between them.
 * @author dr|z3d
 * @license AGPL3 or later
 */

/**
 * State shared by every tree view on the page: the parsed model (null until the
 * index arrives) and the list of views. The page bootstrap reads this to give a
 * late-built narrow-screen copy the model that was already fetched.
 */
export const treeState = { shared: null, views: [] };

/**
 * Builds a view for every tree container on the page, then fetches the index once
 * and paints them all from it.
 * @returns {Promise<void>} resolves once the tree has been painted, or immediately
 *     when the page carries no tree or the index cannot be loaded, so the caller can
 *     reveal the sidebar in every case rather than only on success.
 */
export function initTypeTree() {
  const containers = document.querySelectorAll(".typeTree");
  if (containers.length === 0) {
    return Promise.resolve();
  }
  treeState.shared = { model: null };
  treeState.views = [];
  containers.forEach((container) => {
    const view = setupTypeTree(container, treeState.shared);
    if (view) {
      treeState.views.push(view);
    }
  });
  if (treeState.views.length === 0) {
    return Promise.resolve();
  }
  return loadTreeIndex(treeState.views[0].indexUrl).then((data) => {
    treeState.shared.model = buildModel(data);
    markCurrentGroup(treeState.shared.model, treeState.views[0].current);
    treeState.views.forEach((view) => {
      view.paint();
      view.revealCurrent();
      // Only a page that arrives with a search already in the box needs the tree
      // repainted to the matches. Repainting on a null filter throws away the tree
      // that was just built - and the section opened in it.
      if (view.lastFilter) {
        view.applyFilter(view.lastFilter);
        view.revealCurrent();
      }
    });
  }).catch(() => {
    // Without the index there is no tree to show. The tree container is empty and
    // hidden by the markup that emitted it, so there is nothing to undo.
  });
}

/**
 * Re-centres every tree view on the page's own entry. The wide sidebar measures this
 * while it is still collapsed to zero width during the progressive reveal, so the
 * page bootstrap calls this again once the sidebar has slid open and the measurement
 * is taken at its real width.
 * @returns {void}
 */
export function revealCurrentViews() {
  treeState.views.forEach((view) => view.revealCurrent());
}

/**
 * A copy of the wide sidebar for the navigation bar. Ids are dropped from the copy:
 * it is a second rendering of the same sidebar, so keeping them would give two
 * elements the same id in one document, and the table tabs here are addressed by
 * id. Dropping them costs the copy nothing, because its buttons drive the table
 * from the handler in their markup rather than by looking themselves up.
 * @param {HTMLElement} sidebar the sidebar to copy.
 * @returns {HTMLElement} the id-less copy.
 */
export function cloneSidebar(sidebar) {
  const copy = sidebar.cloneNode(true);
  copy.querySelectorAll("[id]").forEach((node) => node.removeAttribute("id"));
  return copy;
}

/**
 * Marks the one section the page being read belongs to, so that section can open
 * itself instead of leaving the reader to hunt for where they are.
 *
 * Exactly one section is marked. Marking every section that shares a name prefix with
 * the page marked two - net.i2p.installer belongs to the installer module, but the
 * core module's net.i2p is also a name prefix of it - and the tree nests packages only
 * inside their own section, so the second match renders nothing there. Two open
 * sections also fight: each one's toggle handler closes the others, so both ended up
 * shut and the reader saw a row of collapsed headings with their own entry hidden in
 * one of them.
 *
 * The section to mark is the one holding the deepest package the page sits in, which
 * is the same rule the tree itself nests by.
 * @param {object} model the built tree model.
 * @param {string|null} current the fully qualified name of the type or package on the
 *     page, or null when the page documents neither.
 * @returns {void}
 */
function markCurrentGroup(model, current) {
  const groups = model.groups || [];
  groups.forEach((group) => {
    group.holdsCurrent = false;
  });
  let best = null;
  let bestDepth = -1;
  if (current) {
    groups.forEach((group) => {
      // A package the page sits in: net.i2p.data for net.i2p.data.Base64.Builder. The
      // longest such package is the one the entry is actually rendered under.
      const depth = group.packages.reduce((deep, name) =>
        (current === name || current.startsWith(`${name}.`)) ? Math.max(deep, name.length) : deep, -1);
      if (depth > bestDepth) {
        best = group;
        bestDepth = depth;
      }
    });
  }
  // A page that documents no single type - an index, the search page, the tree page -
  // belongs to no section at all. Leaving every section shut would show a sidebar of
  // empty headings, which reads as a sidebar that failed to load, so the first section
  // with something in it is opened to show there is something there.
  if (best === null) {
    best = groups.find((group) => group.roots.length > 0) || groups[0];
  }
  if (best) {
    best.holdsCurrent = true;
  }
}

/**
 * Loads the tree index with a script tag rather than fetch.
 *
 * fetch refuses to read across origins, and a page opened with the file: scheme is
 * treated as its own opaque origin, so fetch always fails there and the tree is
 * silently empty for anyone who opens the documentation off disk. A classic script
 * is loaded from a sibling path without that check, which is why the index is
 * emitted as an assignment to a global instead of as JSON.
 *
 * The global is cleared before the script runs so a second call cannot pass on a
 * previous index, and the tag is discarded once it has run rather than left in the
 * document.
 * @param {string} url the index script's URL.
 * @returns {Promise<object>} the parsed index data.
 */
function loadTreeIndex(url) {
  return new Promise((resolve, reject) => {
    const previous = window.javadocTypeTree;
    try {
      delete window.javadocTypeTree;
    } catch (e) {
      window.javadocTypeTree = undefined;
    }
    const tag = document.createElement("script");
    tag.src = url;
    tag.onload = () => {
      const data = window.javadocTypeTree;
      tag.remove();
      if (data === undefined) {
        if (previous === undefined) {
          reject(new Error("no tree index"));
        } else {
          resolve(previous);
        }
        return;
      }
      resolve(data);
    };
    tag.onerror = () => {
      tag.remove();
      reject(new Error("tree index failed to load"));
    };
    document.head.appendChild(tag);
  });
}

/**
 * Builds the tree model from the index.
 *
 * The index gives every package, and under each package its types as a name, a
 * kind and the names nested inside it. Everything else follows: a package's
 * children are the packages whose names end with it and the types listed under it,
 * and a type's page is its package path joined to the chain of enclosing names -
 * Base64.Builder lives at net/i2p/data/Base64.Builder.html. Deriving those here is
 * what keeps the index small, and it is what lets the filter see every node,
 * expanded or not.
 * @param {object} data the parsed index.
 * @returns {object} the model: children, label, kind and url maps plus the roots.
 */
function buildModel(data) {
  const model = {
    children: new Map(),
    label: new Map(),
    kind: new Map(),
    url: new Map(),
    roots: []
  };

  const packagePath = (name) => (name === "" ? "" : name.split(".").join("/"));

  // A package is labelled with its simple name, which is what the tree prints. The
  // index carries a label for the ones that need more than that - the tree holds
  // three packages called `util` and two called `router`, and a bare `util` says
  // nothing where the reader is choosing between them - and the doclet works the
  // qualifier out so this script and the <noscript> tree can never name the same
  // package differently.
  const labels = data.labels || {};
  const packageLabel = (name) => (Object.hasOwn(labels, name) ? labels[name]
    : name === "" ? "Default package" : name.slice(name.lastIndexOf(".") + 1));

  // The index arrives grouped - core, router, applications, then the code I2P
  // bundles - because "where does this live" is the first question a reader has,
  // and the package name alone does not answer it. Every package is still
  // registered in one flat model; the grouping only decides which set of sections
  // the tree renders and in what order.
  const groups = (data.groups && data.groups.length)
    ? data.groups
    : [{ k: "all", l: "All packages", p: data.packages || [] }];
  model.groups = groups.map((g) => ({ label: g.l, packages: g.p || [], roots: [] }));
  const allPackages = model.groups.flatMap((g) => g.packages);

  allPackages.forEach((name) => {
    model.children.set(name, []);
    model.label.set(name, packageLabel(name));
    model.kind.set(name, "package");
    model.url.set(name, `${packagePath(name)}/package-summary.html`);
  });

  // A package hangs from the longest documented package that is its prefix, but
  // only within its own group: net.i2p.addressbook is an application and would
  // otherwise be pulled up under the router's net.i2p, where the reader would not
  // expect to find it.
  allPackages.forEach((name) => {
    const group = model.groups.find((g) => g.packages.includes(name));
    if (name === "") {
      model.roots.push(name);
      group.roots.push(name);
      return;
    }
    let parent = null;
    for (let i = name.lastIndexOf("."); i > 0; i = name.lastIndexOf(".", i - 1)) {
      if (model.children.has(name.slice(0, i)) && group.packages.includes(name.slice(0, i))) {
        parent = name.slice(0, i);
        break;
      }
    }
    if (parent === null) {
      model.roots.push(name);
      group.roots.push(name);
    } else {
      model.children.get(parent).push(name);
    }
  });

  Object.keys(data.types || {}).forEach((pkg) => {
    if (!model.children.has(pkg)) {
      model.children.set(pkg, []);
      model.label.set(pkg, packageLabel(pkg));
      model.kind.set(pkg, "package");
      model.url.set(pkg, `${packagePath(pkg)}/package-summary.html`);
      model.roots.push(pkg);
    }
    data.types[pkg].forEach((entry) => {
      const id = pkg === "" ? entry.l : `${pkg}.${entry.l}`;
      addTypeNode(model, id, pkg, entry, entry.l);
      model.children.get(pkg).push(id);
    });
  });

  return model;

  function addTypeNode(model, id, pkg, entry, namePath) {
    model.label.set(id, entry.l);
    model.kind.set(id, entry.t);
    model.children.set(id, []);
    model.url.set(id, `${packagePath(pkg)}/${namePath}.html`);
    // A nested entry is itself a {l, t, n} object, not a bare name: use its label for
    // the id and the path, pass the object through so its kind and any deeper nesting
    // survive, and recurse. Treating it as a string yielded ids like
    // "Outer.[object Object]", which matched no page, linked nowhere, and never took
    // the treeCurrent mark.
    (entry.n || []).forEach((nested) => {
      const childId = `${id}.${nested.l}`;
      addTypeNode(model, childId, pkg, nested, `${namePath}.${nested.l}`);
      model.children.get(id).push(childId);
    });
  }
}

/**
 * Builds one view of the tree inside a container, sharing the given model.
 * @param {HTMLElement} container the .typeTree element.
 * @param {object} shared the shared state ({ model }).
 * @returns {object|null} the view (paint/revealCurrent/applyFilter), or null when
 *   the container has no list to fill.
 */
export function setupTypeTree(container, shared) {
  const list = container.querySelector("ol");
  if (!list) {
    return null;
  }

  const indexUrl = container.getAttribute("data-tree");
  const current = container.getAttribute("data-current");

  // Every URL in the model is written from the documentation root, because that is
  // how the index is built. An href is read relative to the page it sits on, so on
  // anything other than the root page those URLs would resolve under the current
  // package and every link would 404. The page carries the path back to the root
  // for exactly this.
  const toRoot = container.getAttribute("data-root") || "";
  const rootPrefix = toRoot === "" ? "" : `${toRoot}/`;

  // The filter currently in force, or null when the box is empty. Held here because
  // the model arrives after the page is first shown.
  let activeFilter = null;
  let lastFilter = null;

  function paint() {
    const model = shared.model;
    if (!model) {
      return;
    }
    list.replaceChildren();
    (model.groups || []).forEach((group) => {
      if (group.roots.length === 0) {
        return;
      }
      list.appendChild(buildGroup(model, group));
    });
    if (activeFilter) {
      renderFiltered(model, activeFilter);
    }
  }

  // The shared shell of a section: a foldable <details> headed by the group label
  // and wrapping an empty <ol> the caller fills. The ordinary and the filtered view
  // build the same shell and differ only in what they put inside it.
  function groupShell(group, open) {
    const li = document.createElement("li");
    li.className = "treeGroup";
    const details = document.createElement("details");
    details.open = open;
    const summary = document.createElement("summary");
    summary.textContent = group.label;
    details.appendChild(summary);
    const sub = document.createElement("ol");
    details.appendChild(sub);
    li.appendChild(details);
    return { li, details, sub };
  }

  // One collapsible section of the tree: a heading the reader can fold away,
  // wrapping that module's packages. Exactly one section is open - the one holding
  // the page being read, which markCurrentGroup has already picked - so the reader
  // lands inside their own package instead of under a row of collapsed headings.
  // Opening another section by hand closes this one: the tree is a concertina.
  function buildGroup(model, group) {
    const { li, details, sub } = groupShell(group, group.holdsCurrent);
    group.roots.forEach((id) => {
      sub.appendChild(buildItem(model, id));
    });
    details.addEventListener("toggle", () => {
      // A repaint replaces this list and leaves the handlers it discarded behind on
      // detached nodes. Their queued toggle still runs, and its list is the live one,
      // so an unguarded handler reaches across and shuts the section the new paint had
      // just opened for the page being read.
      if (!details.isConnected) {
        return;
      }
      if (details.open) {
        list.querySelectorAll(":scope > li.treeGroup > details[open]").forEach((other) => {
          if (other !== details) {
            other.open = false;
          }
        });
      }
    });
    return li;
  }

  // keepSet is null for the ordinary view, where a branch renders all of its
  // children and remembers whether it was left open. During a search it is the set
  // of nodes worth showing, and a branch renders only those - otherwise a package
  // that happens to have been expanded earlier would pour all of its types back
  // into the filtered list.
  function buildItem(model, id, keepSet) {
    const li = document.createElement("li");
    li.className = `treeItem tree${model.kind.get(id).replace(/^./, (c) => c.toUpperCase())}`;
    li.setAttribute("data-id", id);
    if (id === current) {
      li.classList.add("treeCurrent");
    }
    const kids = childrenOf(model, id).filter((child) => !keepSet || keepSet.has(child));
    const label = model.label.get(id);
    if (keepSet && !matchesFilter(label)) {
      li.classList.add("treeContext");
    }
    const link = document.createElement("a");
    link.href = rootPrefix + model.url.get(id);
    link.textContent = label;
    link.tabIndex = keepSet && !matchesFilter(label) ? -1 : 0;
    if (kids.length === 0) {
      li.appendChild(link);
      return li;
    }
    const details = document.createElement("details");
    const summary = document.createElement("summary");
    summary.appendChild(link);
    details.appendChild(summary);
    const sub = document.createElement("ol");
    details.appendChild(sub);
    li.appendChild(details);
    details.addEventListener("toggle", () => {
      if (keepSet) {
        return;
      }
      if (details.open && sub.childElementCount === 0) {
        childrenOf(model, id).forEach((child) => sub.appendChild(buildItem(model, child, null)));
      }
    });
    // A branch being searched is always open, so every kept descendant shows. With no
    // search running, only the branches the page being read sits inside are opened -
    // nothing the reader expanded on an earlier page is reopened here, so the tree
    // shows one path: the page's own.
    if (keepSet || isAncestorOfCurrent(id) || id === current) {
      details.open = true;
      kids.forEach((child) => sub.appendChild(buildItem(model, child, keepSet)));
    }
    return li;
  }

  function matchesFilter(label) {
    return activeFilter ? activeFilter.test(label) : true;
  }

  function childrenOf(model, id) {
    return model.children.get(id) || [];
  }

  // A node is open if the current page lives inside it, so the reader lands on their
  // own type rather than having to expand the path by hand, and the page's own node
  // opens too - a package shows its types, a class shows the types nested in it. This
  // holds for an enclosing class as much as an enclosing package: a nested type's page
  // can only be marked and centred if its parent class is open enough to render its
  // entry.
  function isAncestorOfCurrent(id) {
    return current && current !== id && current.startsWith(`${id}.`);
  }

  // Bring the page's own entry into view, centred in the scrollable tree rather than
  // merely nudged to an edge, so the reader lands on their type with the branches
  // above and below it still in sight.
  function revealCurrent() {
    if (!current) {
      return;
    }
    const item = list.querySelector(`li[data-id="${CSS.escape(current)}"]`);
    if (!item) {
      return;
    }
    const tree = container.getBoundingClientRect();
    const entry = item.getBoundingClientRect();
    container.scrollTop += (entry.top + entry.height / 2) - (tree.top + container.clientHeight / 2);
  }

  // Filtering.
  //
  // The search runs over the model, not the rendered tree, so it covers every
  // package whether or not it has ever been opened - which was the point of loading
  // the whole index. A branch is kept when it matches or when anything below it
  // matches, so a match is never hidden behind its package, and branches kept only
  // to reach a match are dimmed.
  function applyFilter(filter) {
    activeFilter = filter;
    lastFilter = filter;
    if (!shared.model) {
      return;
    }
    renderFiltered(shared.model, filter);
  }

  function renderFiltered(model, filter) {
    // filter is null until a search box exists: applyFilter is called once per view
    // straight after the first paint, with whatever the last filter was, which on a
    // page without one is nothing at all.
    const active = filter && filter.source;
    if (!active) {
      paint();
      return;
    }
    // A node is worth showing when it matches, or when something below it does.
    // Worked out bottom-up over the whole model, so a match in a package nobody has
    // opened is found, and the packages on the way to it are rendered open around
    // it.
    const kept = new Set();
    const memo = new Map();
    const isKept = (id) => {
      const known = memo.get(id);
      if (known !== undefined) {
        return known;
      }
      const self = filter.test(model.label.get(id));
      // map, not some: some would stop at the first child that is kept, and the
      // siblings after it would never be visited - so a package with several
      // matches would show only the first one. The memo makes the repeated calls
      // free.
      const keep = self || childrenOf(model, id).map(isKept).some(Boolean);
      memo.set(id, keep);
      if (keep) {
        kept.add(id);
      }
      return keep;
    };
    model.roots.forEach(isKept);

    // Filtering searches every package, so a section with nothing left in it is
    // dropped rather than left standing as an empty heading.
    list.replaceChildren();
    (model.groups || []).forEach((group) => {
      const roots = group.roots.filter((root) => kept.has(root));
      if (roots.length === 0) {
        return;
      }
      const { li, sub } = groupShell(group, true);
      roots.forEach((root) => {
        sub.appendChild(buildItem(model, root, kept));
      });
      list.appendChild(li);
    });
  }

  return { indexUrl, current, paint, revealCurrent, applyFilter, lastFilter };
}
