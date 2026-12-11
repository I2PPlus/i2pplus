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
 * <p>Emulation of javax.swing.JTextPane for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of a styled text component
 * to allow the NDT tool to run in headless environments. The text pane supports
 * document operations but provides no actual text rendering or styling functionality.</p>
 *
 * <p>It contains a StyledDocument that can capture text content, but all visual
 * operations are no-ops, maintaining API compatibility without requiring an actual
 * graphical display system.</p>
 *
 */
public class
JTextPane
	extends Component
{
	/**
	 * <p>Constructor. The pane starts with an empty styled document, which is the
	 * only thing the headless stub actually keeps.
	 */
	public JTextPane()
	{
	}

	/** <p>Style document backing the pane's text. */
	private StyledDocument sd = new StyledDocument();

	/**
	 * <p>Insert a component (no-op).
	 * @param comp the component that would be inserted, discarded in this headless build
	 */
	public void
	insertComponent(
		Component	comp )
	{
	}

	/**
	 * <p>Return the styled document.
	 * @return the single document made at construction, never null
	 */
	public StyledDocument
	getStyledDocument()
	{
		return( sd );
	}

	/**
	 * <p>The selection start (no-op).
	 * @param i the character offset that would start the selection, ignored here
	 */
	public void
	setSelectionStart(
		int	i )
	{
	}

	/**
	 * <p>The selection end (no-op).
	 * @param i the character offset that would end the selection, ignored here
	 */
	public void
	setSelectionEnd(
		int	i )
	{
	}
}
