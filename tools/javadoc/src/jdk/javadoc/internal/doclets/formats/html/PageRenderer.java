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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jdk.javadoc.internal.doclets.formats.html.markup.HtmlDocument;
import jdk.javadoc.internal.doclets.toolkit.util.DocFile;
import jdk.javadoc.internal.doclets.toolkit.util.DocFileIOException;
import jdk.javadoc.internal.doclets.toolkit.util.DocPath;

/**
 * <p>Writes finished pages to disk, on several threads when the machine has cores to
 * spare for them.
 *
 * <p>Only the writing is handed over, never the building. Building a page is what
 * reads the program being documented, and javac - the library that answers those
 * reads - keeps its per-compilation state in plain fields that serve one caller
 * at a time: one "class currently being read" slot in {@code ClassFinder}, and one
 * stack of diagnostic handlers in {@code Log} that every {@code {@link ...}}
 * resolution pushes and pops. Two threads building pages therefore trip javac's own
 * guards, and the fix is not a lock around {@code Elements}, because the symbol
 * loading is also triggered by reading a {@code TypeMirror} directly.
 *
 * <p>Writing a page touches none of that. By the time a page reaches here its
 * content tree is complete, its file name has been resolved against the output
 * directory, and what remains is turning a tree of markup into characters and
 * sending them down a stream of its own. That is a large part of a run - on the
 * I2P+ documentation set, rendering and writing a page is about a third of the
 * whole generation, and more when the pages carry their source - and it parallelizes
 * without sharing anything but the file system.
 *
 * <p>The queue is bounded, and a full queue makes the thread that built a page write
 * that page itself. That is the backpressure: pages waiting to be written are pages
 * whose whole content tree is still in memory, so an unbounded queue would let a
 * large doc set hold every page at once while a handful of threads caught up.
 */
class PageRenderer {

    /**
     * <p>Sets how many pages are written at once. {@code 0} and {@code 1} both keep
     * every write on the thread that built the page, which is how the single-threaded
     * shape of the doclet is reproduced for comparison.
     */
    private static final String THREADS_PROPERTY = "jdk.javadoc.doclet.renderThreads";

    /**
     * <p>The default number of writing threads. It is deliberately below the core
     * count: page building stays on one thread and needs cores of its own. Measured
     * on the I2P+ documentation set (private members and embedded source, so the
     * heaviest shape), eight threads recover most of the available time, sixteen is
     * the fastest, and twenty-four is slower than sixteen.
     */
    private static final int DEFAULT_THREADS = 16;

    /**
     * <p>How many pages may wait for a writing thread before the thread that built one
     * writes it. Each waiting page holds its complete content tree in memory.
     */
    private static final int QUEUE_CAPACITY = 64;

    /** <p>The configuration whose output directory the pages are written under. */
    private final HtmlConfiguration configuration;

    /**
     * <p>The threads doing the writing, or null when pages are written by the thread
     * that built them.
     */
    private final ThreadPoolExecutor pool;

    /**
     * <p>Every page handed to the pool, in the order it was handed. Touched only by the
     * thread that submits, which is also the thread that waits, so it needs no lock;
     * a task that runs inline because the queue was full still completes its future.
     */
    private final List<Future<?>> pending = new ArrayList<>();

    /**
     * <p>The first write that failed. A worker has no caller to throw at, so failures
     * are collected and reported by {@link #drain()} once the run is otherwise done.
     */
    private DocFileIOException failure;

    /**
     * <p>Creates the renderer for one documentation run.
     *
     * @param configuration the configuration holding the output directory
     */
    PageRenderer(HtmlConfiguration configuration) {
        this.configuration = configuration;
        int threads = Integer.getInteger(THREADS_PROPERTY, DEFAULT_THREADS);
        pool = threads > 1
                ? new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                        new ThreadPoolExecutor.CallerRunsPolicy())
                : null;
    }

    /**
     * <p>Hands a finished page to be written, or writes it here when there is no pool.
     *
     * @param path the file to write, relative to the output directory
     * @param document the page, ready to render
     */
    void render(DocPath path, HtmlDocument document) {
        // The file name is resolved here, on the building thread: it is a lookup
        // against the output directory and costs nothing, and it keeps the pool's
        // tasks free of the configuration.
        DocFile file = DocFile.createFileForOutput(configuration, path);
        if (pool == null) {
            write(file, document);
            return;
        }
        pending.add(pool.submit(() -> {
            write(file, document);
            return null;
        }));
    }

    /**
     * <p>Writes one page and records the first failure rather than throwing it.
     *
     * @param file the file to write
     * @param document the page, ready to render
     */
    private void write(DocFile file, HtmlDocument document) {
        try {
            document.write(file);
        } catch (DocFileIOException e) {
            synchronized (this) {
                if (failure == null) {
                    failure = e;
                }
            }
        }
    }

    /**
     * <p>Waits for every page handed over and then reports the first write that failed.
     * Call this once the doclet has handed over its last page: nothing after it may
     * read the output directory.
     *
     * @throws DocFileIOException the first failed write, if there was one
     */
    void drain() throws DocFileIOException {
        for (Future<?> write : pending) {
            try {
                write.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException e) {
                // write() collects its own failures, so anything reaching here is a
                // bug in the renderer rather than a problem with the documentation.
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
            }
        }
        pending.clear();
        if (pool != null) {
            pool.shutdown();
        }
        if (failure != null) {
            throw failure;
        }
    }
}
