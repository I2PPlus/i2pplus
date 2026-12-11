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
 * <p>Emulation of java.awt.Panel for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of a panel container
 * to allow the NDT tool to run in headless environments. The panel can contain
 * other components but provides no actual layout or rendering functionality.</p>
 *
 * <p>All operations are no-ops, maintaining API compatibility without requiring
 * an actual graphical display system.</p>
 *
 */
public class
Panel
	extends Component
{
	/** <p>Create a new Panel emulation. */
	public Panel() {}

	/** <p>Validate the panel (no-op in emulation). */
	public void
	validate()
	{
	}

	/**
	 * <p>Remove a component from the panel (no-op in emulation).
	 * @param c the component to remove
	 */
	public void
	remove(
		Component	c )
	{
	}
}
