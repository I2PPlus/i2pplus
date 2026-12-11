/*
 * Copyright (c) 2014, 2024, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

/**
 * <p>The fork of the standard doclet and the javadoc tool that this repository
 * builds its API documentation with. The fork is compiled and then patched onto
 * the host JDK's own <em>{@index javadoc javadoc tool}</em> module at run time,
 * so the service providers the JDK module declares - the system documentation
 * tool, the command-line tool and the tool provider - are never looked up here
 * and are not declared: the host's own implementations stand, and the classes
 * they named are not part of the fork. Doclint is declared because javadoc loads
 * it as a service when documentation checks are enabled.
 *
 * @spec javadoc/doc-comment-spec.html Documentation Comment Specification for the Standard Doclet
 *
 * @provides com.sun.tools.doclint.DocLint
 *
 * @moduleGraph
 * @since 9
 */
module jdk.javadoc {

    requires transitive java.compiler;
    requires transitive jdk.compiler;

    requires jdk.internal.md;
    requires jdk.internal.opt;

    exports jdk.javadoc.doclet;

    provides com.sun.tools.doclint.DocLint with
            jdk.javadoc.internal.doclint.DocLint;
}
