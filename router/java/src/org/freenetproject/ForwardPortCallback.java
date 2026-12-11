package org.freenetproject;

import java.util.Map;

/**
 * <p>Callback called by port forwarding plugins to indicate success or failure.
 */
public interface ForwardPortCallback {

	/**
	 * <p>Called to indicate status on one or more forwarded ports.
	 *
	 * @param statuses the port status map
	 */
	public void portForwardStatus(Map<ForwardPort,ForwardPortStatus> statuses);

}
