/*
 * Created on May 20, 2010
 * Created by Paul Gardner
 *
 * Copyright 2010 Vuze, Inc.  All rights reserved.
 *
 * Licensed under the GPLv2 or later.
 */

package com.vuze.plugins.mlab.tools.ndt.swingemu;

import java.net.URL;

/**
 * <p>Emulation of javax.swing.JApplet for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of an applet container
 * to allow the NDT tool to run in headless environments. The applet extends JFrame
 * functionality but provides no actual applet context or browser integration.</p>
 *
 * <p>All operations are no-ops that return null values, maintaining API compatibility
 * without requiring an actual graphical display system or browser environment.</p>
 *
 */
public class JApplet extends JFrame{

	/**
	 * <p>Constructor. Every method below is a stub returning null or doing nothing,
	 * so a bare instance is already a complete headless applet.
	 */
	public JApplet()
	{
	}

    /**
     * <p>Code base.
     * @return the code base
     */
    public URL
    getCodeBase()
    {
        return( null );
    }

    /**
     * <p>Applet context.
     * @return the applet context
     */
    public AppletContext
    getAppletContext()
    {
        return( null );
    }

    /**
     * <p>Parameter value for the given name.
     * @param name parameter name
     * @return the parameter value
     */
    public String
    getParameter(
        String  name )
    {
        return( null );
    }

    /**
     * <p>Status text.
     * @param str the status text, which this stub discards
     */
    public void
    showStatus(
        String      str )
    {
    }

    /** <p>Start the applet. */
    public void
    start()
    {

    }
}
