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
 * <p>Emulation of java.awt.Toolkit for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of the system toolkit
 * to allow the NDT tool to run in headless environments. The toolkit provides
 * clipboard access but no actual system integration.</p>
 *
 * <p>All operations return stub implementations, maintaining API compatibility
 * without requiring an actual graphical display system.</p>
 *
 */
	public class Toolkit {

	/**
	 * <p>Headless stub; every call builds a fresh empty Clipboard, so an instance
	 * holds nothing between calls.
	 */
	public Toolkit()
	{
	}

	/**
	 * <p>Return the system clipboard.
	 *
	 * @return a fresh empty Clipboard stub, as headless mode has none to share
	 */
	public Clipboard
	getSystemClipboard()
	{
		return( new Clipboard());
	}
}
