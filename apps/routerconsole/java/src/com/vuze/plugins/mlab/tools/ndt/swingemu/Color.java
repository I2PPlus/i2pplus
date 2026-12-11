/*
 * Created on May 20, 2010
 * Created by Paul Gardner
 *
 * Copyright 2010 Vuze, Inc.  All rights reserved.
 *
 * Licensed under the GPLv2 or later.
 */

package com.vuze.plugins.mlab.tools.ndt.swingemu;

/**
 * <p>Emulation of java.awt.Color for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of color constants
 * to allow the NDT tool to run in headless environments. The class provides
 * color constants but no actual color functionality.</p>
 *
 * <p>All operations are no-ops or return null values, maintaining API compatibility
 * without requiring an actual graphical display system.</p>
 *
 */
public class Color {
    /** <p>Blue color constant */
    public static final Color BLUE = null;

    /** <p>Constructs a new Color. */
    public Color() {}
}
