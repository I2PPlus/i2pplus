/*
 * Copyright (c) 2026, I2P+ developers. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details.
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

package jdk.javadoc.internal.doclets.formats.html;

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlStyles;
import jdk.javadoc.internal.html.Content;
import jdk.javadoc.internal.html.HtmlAttr;
import jdk.javadoc.internal.html.HtmlStyle;
import jdk.javadoc.internal.html.HtmlTree;
import jdk.javadoc.internal.html.Text;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <p>The type tree the sidebar shows: every documented package grouped into the
 * I2P sections, and under each package its types and their nested types.
 *
 * <p>The model is built once from the configuration and rendered two ways.
 * {@link TreeIndexWriter} renders it to {@code assets/js/tree.js} for the
 * interactive sidebar; {@link TableOfContents} renders it to a
 * {@code <noscript>} block so the navigation still works when script is off,
 * using native {@code <details>} for the expand and collapse. Both renderings
 * come from this one model so the two can never disagree about what exists.
 *
 * <p>Every list the model holds is already in the order it is shown, so neither
 * rendering nor the page script has to sort anything: packages within a section
 * and types within a package or a nested type all read alphabetically. They are
 * ordered by the name the tree actually prints - the last segment of a package,
 * the simple name of a type - and not by the qualified name, because a reader
 * scanning the sidebar sees {@code zxing} and not {@code com.google.zxing}.
 */
final class TypeTreeModel {

    /** <p>The name recorded for the unnamed package, which has no qualified name. */
    private static final String UNNAMED = "";

    /** <p>The section holding I2P code that lives outside the known modules. */
    private static final String OTHER = "other";

    /** <p>The section holding code I2P bundles rather than writes. */
    private static final String BUNDLED = "bundled";

    /**
     * <p>The sections in display order, and the label each is shown under. The
     * order is the order the code stacks up in: a router needs a core, and an
     * application needs a router, so reading down the list is reading outwards
     * from the foundation.
     */
    private static final List<Map.Entry<String, String>> MODULES = List.of(
            Map.entry("core", "I2P Core"),
            Map.entry("router", "I2P Router"),
            Map.entry("apps", "I2P Applications"),
            Map.entry("installer", "I2P Installer"));

    /** <p>The source directories of the applications, all of which belong to {@code apps}. */
    private static final List<String> MODULE_DIRS = List.of(
            "apps/addressbook/java/src",
            "apps/desktopgui/src",
            "apps/i2pcontrol/java",
            "apps/i2psnark/java/src",
            "apps/i2ptunnel/java/src",
            "apps/imagegen/identicon/core/src/main/java",
            "apps/imagegen/imagegen/webapp/src/main/java",
            "apps/imagegen/zxing/core/src/main/java",
            "apps/imagegen/zxing/javase/src/main/java",
            "apps/jetty/java/src",
            "apps/jrobin/java/src",
            "apps/ministreaming/java/src",
            "apps/routerconsole/java/src",
            "apps/sam/java/src",
            "apps/streaming/java/src",
            "apps/susidns/src/java/src",
            "apps/susimail/src/src",
            "apps/systray/java/src");

    /**
     * <p>Orders packages the way the tree shows them: by the last segment of the
     * name, which is the only part the tree prints, case-insensitively. The
     * qualified name breaks the tie, both to keep the order stable and to keep
     * distinct packages that share a last segment apart in the sets this orders
     * - {@code net.i2p.util} and {@code net.i2p.apache.http.util} are both
     * shown as {@code util}.
     */
    private static final Comparator<String> DISPLAY_ORDER =
            Comparator.comparing(TypeTreeModel::simpleName, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder());

    /**
     * <p>A labelled section of the tree, holding its packages in display order.
     *
     * @param key      the section's identifier, used by the page script to
     *                 remember whether the section was left open
     * @param label    the heading shown above the section
     * @param packages the section's packages, ordered as {@link #DISPLAY_ORDER}
     */
    record Group(String key, String label, SortedSet<String> packages) { }

    /**
     * <p>One type in the tree: its simple name, its kind, and any nested types,
     * those in display order.
     *
     * @param label  the simple name shown in the tree
     * @param kind   what the type is, for the entry's style
     * @param nested the documented types declared inside this one
     */
    record TypeNode(String label, String kind, List<TypeNode> nested) { }

    private final List<Group> groups;
    private final Map<String, List<TypeNode>> types;

    /**
     * <p>The packages whose tree label is more than their simple name, keyed by
     * qualified name. Every other package is labelled with its simple name and is
     * deliberately absent from here.
     */
    private final Map<String, String> labels;

    private TypeTreeModel(List<Group> groups, Map<String, List<TypeNode>> types) {
        this.groups = groups;
        this.types = types;
        Map<String, String> all = new LinkedHashMap<>();
        for (Group group : groups) {
            all.putAll(displayLabels(group.packages()));
        }
        this.labels = Map.copyOf(all);
    }

    List<Group> groups() {
        return groups;
    }

    Map<String, List<TypeNode>> types() {
        return types;
    }

    /**
     * <p>The packages whose tree label is more than their simple name. The
     * interactive tree reads this from the index rather than working it out again,
     * so the script and the {@code <noscript>} tree cannot label a package
     * differently.
     *
     * @return qualified name to label, for the disambiguated packages only
     */
    Map<String, String> labels() {
        return labels;
    }

    /**
     * <p>The label a package is shown under in the tree.
     *
     * @param pkg the qualified package name
     * @return the disambiguated label, or the simple name when nothing in the same
     *         section shares it
     */
    String label(String pkg) {
        return labels.getOrDefault(pkg, simpleName(pkg));
    }

    /**
     * <p>Works out which packages cannot be labelled by simple name alone, and what
     * label each needs. The tree prints only the last segment of a package name,
     * and a label is read beside its siblings rather than beside every package in
     * the section: {@code net.i2p.util} and {@code net.i2p.apache.http.util} both
     * hang under {@code net.i2p} and read as the same word twice, while
     * {@code org.bouncycastle.util} and {@code org.minidns.util} sit under
     * different parents and are never seen together.
     *
     * @param packages the section's packages
     * @return qualified name to label, for the packages that need more than their
     *         simple name; empty when no two siblings share a name
     */
    private static Map<String, String> displayLabels(Set<String> packages) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (List<String> siblings : byTreeParent(packages).values()) {
            Map<String, List<String>> bySimpleName = new LinkedHashMap<>();
            for (String pkg : siblings) {
                bySimpleName.computeIfAbsent(simpleName(pkg), k -> new ArrayList<>()).add(pkg);
            }
            for (List<String> sameName : bySimpleName.values()) {
                if (sameName.size() < 2) {
                    continue;
                }
                String shared = sharedPrefix(sameName);
                for (String pkg : sameName) {
                    String qualifier = qualifier(pkg, shared);
                    if (!qualifier.isEmpty()) {
                        labels.put(pkg, simpleName(pkg) + " (" + qualifier + ")");
                    }
                }
            }
        }
        return labels;
    }

    /**
     * <p>Groups a section's packages by the package each one hangs under in the tree,
     * which is the set of entries a reader sees side by side.
     *
     * @param packages the section's packages
     * @return tree parent to its children, in the order the packages were given
     */
    private static Map<String, List<String>> byTreeParent(Set<String> packages) {
        Map<String, List<String>> byParent = new LinkedHashMap<>();
        for (String pkg : packages) {
            byParent.computeIfAbsent(treeParent(pkg, packages), k -> new ArrayList<>()).add(pkg);
        }
        return byParent;
    }

    /**
     * <p>The package a package hangs under: the longest other package of the section
     * that is a prefix of its name, or the empty string when it sits at the top of
     * the section. The page script nests the same way, so both renderings agree
     * about which packages a reader compares.
     *
     * @param pkg      the qualified package name
     * @param packages every package of the section
     * @return the parent's qualified name, or the empty string at the top level
     */
    private static String treeParent(String pkg, Set<String> packages) {
        for (int dot = pkg.lastIndexOf('.'); dot > 0; dot = pkg.lastIndexOf('.', dot - 1)) {
            String prefix = pkg.substring(0, dot);
            if (packages.contains(prefix)) {
                return prefix;
            }
        }
        return "";
    }

    /**
     * <p>The longest run of whole leading segments every one of these names starts
     * with, ending with a dot, or the empty string when they part company in their
     * first segment. It is cut at a segment boundary so a qualifier never starts
     * in the middle of a word.
     *
     * @param names the qualified names that share a last segment
     * @return the shared leading segments, including the trailing dot
     */
    private static String sharedPrefix(List<String> names) {
        String first = names.get(0);
        int end = first.length();
        for (String name : names) {
            int i = 0;
            while (i < end && i < name.length() && name.charAt(i) == first.charAt(i)) {
                i++;
            }
            end = i;
        }
        // Keep only a run that ends at a segment boundary: either just past a dot,
        // or up to a dot, so the qualifier that follows starts on a whole segment.
        while (end > 0 && first.charAt(end - 1) != '.'
                && (end >= first.length() || first.charAt(end) != '.')) {
            end--;
        }
        return end == 0 ? "" : first.substring(0, end);
    }

    /**
     * <p>The leading segments that tell one package of a same-named set apart from the
     * rest, dropping the prefix the whole set shares. {@code net.i2p.data.router}
     * beside {@code net.i2p.router} is shown as {@code router (data)}, while
     * {@code net.i2p.router} needs no qualifier at all.
     *
     * @param pkg    the qualified package name
     * @param shared the leading segments every colliding name starts with
     * @return the distinguishing segments, dot-separated and without the package's
     *         own simple name; empty when the simple name already identifies it
     */
    private static String qualifier(String pkg, String shared) {
        String name = simpleName(pkg);
        int from = shared.length();
        int to = pkg.length() - name.length() - 1;
        return to > from ? pkg.substring(from, to) : "";
    }

    /**
     * <p>Builds the tree model from the configuration: the documented packages and
     * the documented top-level types, each with its documented nested types.
     *
     * @param configuration the doclet configuration
     * @return the model, empty if nothing was documented
     */
    static TypeTreeModel build(HtmlConfiguration configuration) {
        SortedSet<String> packages = new TreeSet<>();
        Map<String, List<TypeNode>> types = new TreeMap<>();

        for (PackageElement pkg : configuration.packages) {
            if (!isDeprecated(configuration, pkg)) {
                packages.add(pkg.getQualifiedName().toString());
            }
        }

        for (TypeElement type : includedTypes(configuration)) {
            PackageElement pkg = configuration.utils.containingPackage(type);
            if (pkg != null && !pkg.isUnnamed() && isDeprecated(configuration, pkg)) {
                continue;
            }
            String owner = pkg == null || pkg.isUnnamed() ? UNNAMED
                    : pkg.getQualifiedName().toString();
            packages.add(owner);
            types.computeIfAbsent(owner, k -> new ArrayList<>()).add(nodeFor(configuration, type));
        }

        return new TypeTreeModel(groups(packages, configuration.getAppPackages(),
                configuration.getBundledPackages()), types);
    }

    /**
     * <p>Renders one type as a tree node, with its documented nested types as
     * children.
     *
     * @param configuration the doclet configuration
     * @param type          the type to render
     * @return the node
     */
    private static TypeNode nodeFor(HtmlConfiguration configuration, TypeElement type) {
        List<TypeNode> nested = new ArrayList<>();
        for (Element enclosed : type.getEnclosedElements()) {
            // Only a nested type that is itself documented gets a page, and only
            // a documented one may be listed: a private or package-private class
            // is not written out, so a link to it would resolve to nothing.
            if ((enclosed.getKind().isClass() || enclosed.getKind().isInterface())
                    && hasPage(configuration, (TypeElement) enclosed)) {
                nested.add(new TypeNode(enclosed.getSimpleName().toString(),
                        typeKind((TypeElement) enclosed), List.of()));
            }
        }
        // Enclosed elements come back in declaration order, which is how the
        // source happens to be written and no help to a reader looking one up.
        // The tree prints the simple name, so that is what it orders by - the
        // same order the package's own list of types uses.
        nested.sort(Comparator.comparing(TypeNode::label, String.CASE_INSENSITIVE_ORDER));
        return new TypeNode(type.getSimpleName().toString(), typeKind(type), nested);
    }

    /**
     * <p>Returns whether a page is generated for a type. Visibility is the test
     * that matters: the doclet writes a page for a type that is public or
     * linkable, and nothing for one that is private or package-private.
     *
     * @param configuration the doclet configuration
     * @param type          the type
     * @return {@code true} if the type has a page of its own
     */
    private static boolean hasPage(HtmlConfiguration configuration, TypeElement type) {
        return !isDeprecated(configuration, type)
                && configuration.utils.isVisible(type)
                && configuration.isGeneratedDoc(type);
    }

    /**
     * <p>Splits the documented packages into the sections the tree shows. Order is
     * the order the code stacks up; membership is by I2P's own namespace first
     * and only then by source directory, because bundled code shares those
     * directories. Packages configured with {@code --app-package} count as I2P's
     * own even under a foreign namespace, and packages configured with
     * {@code --bundled-package} count as bundled even under I2P's own namespace.
     *
     * @param packages        every documented package
     * @param appPackages     foreign-namespace packages configured as applications
     * @param bundledPackages I2P-namespace packages configured as bundled code
     * @return the groups, in display order, each holding its packages in the
     *         order the tree shows them
     */
    private static List<Group> groups(SortedSet<String> packages, Set<String> appPackages,
                                      Set<String> bundledPackages) {
        Map<String, SortedSet<String>> byModule = new LinkedHashMap<>();
        SortedSet<String> bundled = new TreeSet<>(DISPLAY_ORDER);
        for (String name : packages) {
            // An explicit --bundled-package wins over the namespace heuristic:
            // the whole point of the option is to override that heuristic.
            if (isBundledPackage(name, bundledPackages)
                    || (!isI2pNamespace(name) && !isAppPackage(name, appPackages))) {
                bundled.add(name);
                continue;
            }
            byModule.computeIfAbsent(moduleOf(name), k -> new TreeSet<>(DISPLAY_ORDER)).add(name);
        }

        List<Group> groups = new ArrayList<>();
        for (Map.Entry<String, String> module : MODULES) {
            SortedSet<String> members = byModule.get(module.getKey());
            if (members != null && !members.isEmpty()) {
                groups.add(new Group(module.getKey(), module.getValue(), members));
            }
        }
        SortedSet<String> unplaced = byModule.get(OTHER);
        if (unplaced != null && !unplaced.isEmpty()) {
            groups.add(new Group(OTHER, "I2P Other", unplaced));
        }
        if (!bundled.isEmpty()) {
            groups.add(new Group(BUNDLED, "Third-party", bundled));
        }
        return groups;
    }

    private static boolean isI2pNamespace(String name) {
        return name.equals(UNNAMED) || name.startsWith("net.i2p") || name.startsWith("i2p.susi");
    }

    /**
     * <p>Returns whether a package was configured as a first-party application via
     * {@code --app-package}, even though its namespace is not I2P's own. Such a
     * package is I2P's code and belongs with the applications, not third-party.
     *
     * @param name        the package name
     * @param appPackages the configured application package prefixes
     * @return {@code true} if the package is a configured application
     */
    private static boolean isAppPackage(String name, Set<String> appPackages) {
        return appPackages.stream().anyMatch(name::startsWith);
    }

    /**
     * <p>Returns whether a package was configured as bundled code via
     * {@code --bundled-package}, even though it sits in I2P's own namespace.
     * I2P's Jetty integration is the case this exists for: it is glue written
     * for a server I2P bundles rather than code the router itself is built on,
     * so a reader looking for it expects it beside the server, not under the
     * applications.
     *
     * @param name            the package name
     * @param bundledPackages the configured bundled package prefixes
     * @return {@code true} if the package is configured as bundled
     */
    private static boolean isBundledPackage(String name, Set<String> bundledPackages) {
        return bundledPackages.stream().anyMatch(name::startsWith);
    }

    private static String moduleOf(String name) {
        String relative = name.replace('.', '/');
        for (Map.Entry<String, String> module : MODULES) {
            for (String dir : moduleDirs(module.getKey())) {
                if (Files.isDirectory(Path.of(dir, relative))) {
                    return module.getKey();
                }
            }
        }
        return OTHER;
    }

    private static List<String> moduleDirs(String key) {
        String base = "core/java/src";
        return switch (key) {
            case "core" -> List.of(base);
            case "router" -> List.of("router/java/src");
            case "apps" -> MODULE_DIRS.stream()
                    .filter(d -> Files.isDirectory(Path.of(d)))
                    .toList();
            case "installer" -> List.of("installer/java/src");
            default -> List.of();
        };
    }

    /**
     * <p>Returns the types to place at the top of their package: the documented
     * types, minus hidden ones and the ones the doclet is not generating pages
     * for. A type declared inside another type is excluded, since it is emitted
     * as a child of its enclosing type instead.
     *
     * @param configuration the doclet configuration
     * @return the documented types, ordered by simple name, which is the name
     *         the tree prints and so the order its lists are shown in
     */
    private static SortedSet<TypeElement> includedTypes(HtmlConfiguration configuration) {
        SortedSet<TypeElement> types =
                new TreeSet<>(configuration.utils.comparators.allClassesComparator());
        for (TypeElement type : configuration.getIncludedTypeElements()) {
            if (!configuration.utils.isCoreClass(type) || !hasPage(configuration, type)
                    || type.getEnclosingElement() instanceof TypeElement) {
                continue;
            }
            types.add(type);
        }
        return types;
    }

    private static boolean isDeprecated(HtmlConfiguration configuration, Element element) {
        return configuration.utils.isDeprecated(element);
    }

    private static String typeKind(TypeElement type) {
        ElementKind kind = type.getKind();
        if (kind == ElementKind.INTERFACE) {
            return "interface";
        }
        if (kind == ElementKind.ENUM) {
            return "enum";
        }
        if (kind == ElementKind.ANNOTATION_TYPE) {
            return "annotation";
        }
        if (kind == ElementKind.RECORD) {
            return "record";
        }
        return "class";
    }

    /** <p>The classes the tree uses; the interactive tree adds these at run time. */
    private static final HtmlStyle TREE_ITEM = () -> "treeItem";
    private static final HtmlStyle TREE_GROUP = () -> "treeGroup";
    private static final HtmlStyle TREE_PACKAGE = () -> "treePackage";

    /**
     * <p>Renders the model as the nested {@code <details>} tree used by the shared
     * {@code tree-noscript.html} page that the sidebar's {@code <noscript>}
     * iframe loads. Expand and collapse are native, so the navigation works with
     * script disabled. Links carry {@code target="_top"} so a click replaces the
     * whole window rather than navigating inside the iframe.
     *
     * @param pathToRoot the path from the tree page to the documentation root
     * @return the tree content, or {@code null} when nothing was documented
     */
    Content toHtmlContent(DocPath pathToRoot) {
        if (groups.isEmpty()) {
            return null;
        }
        var list = HtmlTree.OL(HtmlStyles.treeList);
        for (Group group : groups) {
            var details = HtmlTree.DETAILS();
            details.add(HtmlTree.SUMMARY(Text.of(group.label())));
            var pkgList = HtmlTree.OL();
            for (String pkg : group.packages()) {
                pkgList.add(packageItem(pkg, pathToRoot));
            }
            details.add(pkgList);
            list.add(HtmlTree.LI(TREE_GROUP, details));
        }
        return list;
    }

    /**
     * <p>Builds one package entry: a collapsible node whose summary links to the
     * package page and whose children are that package's types.
     *
     * @param pkg        the qualified package name
     * @param pathToRoot the path from the current page to the documentation root
     * @return the list item
     */
    private Content packageItem(String pkg, DocPath pathToRoot) {
        var details = HtmlTree.DETAILS();
        details.add(HtmlTree.SUMMARY(
                HtmlTree.A(packageHref(pkg, pathToRoot).getPath(), Text.of(label(pkg)))
                        .put(HtmlAttr.TARGET, "_top")));
        var typeList = HtmlTree.OL();
        for (TypeNode type : types.getOrDefault(pkg, List.of())) {
            typeList.add(typeItem(type, pkg, "", pathToRoot));
        }
        details.add(typeList);
        return HtmlTree.LI(TREE_ITEM, details).addStyle(TREE_PACKAGE);
    }

    /**
     * <p>Builds one type entry, with its nested types as children. The page path is
     * the package joined to the chain of enclosing simple names, which is how
     * the doclet names a nested type's page.
     *
     * @param type       the type node
     * @param pkg        the qualified package name
     * @param enclosing  the dotted chain of enclosing simple names, empty at the top
     * @param pathToRoot the path from the current page to the documentation root
     * @return the list item
     */
    private Content typeItem(TypeNode type, String pkg, String enclosing, DocPath pathToRoot) {
        String qualified = enclosing.isEmpty() ? type.label() : enclosing + "." + type.label();
        var link = HtmlTree.A(typeHref(pkg, qualified, pathToRoot).getPath(), Text.of(type.label()))
                .put(HtmlAttr.TARGET, "_top");
        if (type.nested().isEmpty()) {
            return HtmlTree.LI(TREE_ITEM, link).addStyle(kindStyle(type.kind()));
        }
        var details = HtmlTree.DETAILS();
        details.add(HtmlTree.SUMMARY(link));
        var nestedList = HtmlTree.OL();
        for (TypeNode child : type.nested()) {
            nestedList.add(typeItem(child, pkg, qualified, pathToRoot));
        }
        details.add(nestedList);
        return HtmlTree.LI(TREE_ITEM, details).addStyle(kindStyle(type.kind()));
    }

    private static DocPath packageHref(String pkg, DocPath pathToRoot) {
        DocPath dir = pkg.isEmpty() ? DocPath.empty : DocPath.create(pkg.replace('.', '/'));
        return pathToRoot.resolve(dir).resolve("package-summary.html");
    }

    private static DocPath typeHref(String pkg, String qualified, DocPath pathToRoot) {
        DocPath dir = pkg.isEmpty() ? DocPath.empty : DocPath.create(pkg.replace('.', '/'));
        return pathToRoot.resolve(dir).resolve(qualified + ".html");
    }

    private static String simpleName(String pkg) {
        int dot = pkg.lastIndexOf('.');
        return dot < 0 ? pkg : pkg.substring(dot + 1);
    }

    private static HtmlStyle kindStyle(String kind) {
        String name = switch (kind) {
            case "interface" -> "treeInterface";
            case "enum" -> "treeEnum";
            case "annotation" -> "treeAnnotation";
            case "record" -> "treeRecord";
            default -> "treeClass";
        };
        return () -> name;
    }
}
