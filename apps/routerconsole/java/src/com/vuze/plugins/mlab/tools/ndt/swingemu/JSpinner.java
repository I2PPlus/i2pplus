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
 * <p>Emulation of javax.swing.JSpinner for the NDT (Network Diagnostic Tool) plugin.
 *
 * <p>This class provides a minimal stub implementation of a spinner component
 * to allow the NDT tool to run in headless environments. The spinner maintains
 * a number model and can return values but provides no actual UI functionality.</p>
 *
 * <p>All operations except value retrieval are no-ops, maintaining API compatibility
 * without requiring an actual graphical display system.</p>
 *
 */
public class
JSpinner
	extends Component
{
	/**
	 * <p>Constructor. A bare instance holds a number model with no bounds and no UI,
	 * which is what the headless NDT tool relies on.
	 */
	public JSpinner()
	{
	}

	/** <p>Holds the spinner's value, range and step. */
	private SpinnerNumberModel		model;

	/**
	 * <p>Get the spinner value.
	 *
	 * @return the current value
	 */
	public int
	getValue()
	{
		if ( model == null ){

			return( 0 );
		}

		return( model.getValue());
	}

	/**
	 * <p>Set the spinner model.
	 *
	 * @param _model the spinner number model
	 */
	public void
	setModel(
		SpinnerNumberModel	_model )
	{
		model = _model;
	}
}
