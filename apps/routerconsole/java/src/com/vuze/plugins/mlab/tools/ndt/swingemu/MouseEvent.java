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
 * <p>Emulation of java.awt.event.MouseEvent for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of a mouse event
 * to allow the NDT tool to run in headless environments. The event provides
 * no actual mouse event data or functionality.</p>
 *
 * <p>All operations are no-ops, maintaining API compatibility without requiring
 * an actual graphical display system or mouse input.</p>
 */
public class MouseEvent {

    /**
     * <p>Headless stand-in for an AWT mouse event; the stub holds no event data, so
     * an instance needs nothing beyond construction.
     */
    public MouseEvent() {}

}
