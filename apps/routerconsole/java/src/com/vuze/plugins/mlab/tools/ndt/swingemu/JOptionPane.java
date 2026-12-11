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
 * <p>Emulation of javax.swing.JOptionPane for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of standard dialog boxes
 * to allow the NDT tool to run in headless environments. All dialog methods are
 * no-ops that silently discard messages, maintaining API compatibility without
 * requiring an actual graphical display system.</p>
 *
 * <p>This allows the NDT tool to display informational messages without interrupting
 * execution in server or headless environments.</p>
 *
 */
public class
JOptionPane
{
	/**
	 * <p>Constructor. The dialog methods below are all no-ops that discard their
	 * arguments, so an instance is only needed to sit behind a static call.
	 */
	public JOptionPane()
	{
	}

	/**
	 * <p>Option pane message type: an unadorned informational dialog.
	 */
	public static final int INFORMATION_MESSAGE = 0;

	/**
	 * <p>Show a message dialog (no-op).
	 *
	 * @param wha the parent component the dialog would be centred on; unused
	 * @param str the message text; unused
	 */
	public static void
	showMessageDialog(
		Object	wha,
		String	str )
	{
	}

	/**
	 * <p>Show a message dialog with title and type (no-op).
	 *
	 * @param wha the parent component the dialog would be centred on; unused
	 * @param str1 the message text; unused
	 * @param str2 the dialog title; unused
	 * @param a the message type, one of the constants declared here; unused
	 */
	public static void
	showMessageDialog(
		Object	wha,
		String	str1,
		String	str2,
		int		a )
	{
	}

}
