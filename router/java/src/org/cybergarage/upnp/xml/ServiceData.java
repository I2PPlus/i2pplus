/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.xml;

import org.cybergarage.upnp.event.*;
import org.cybergarage.util.*;
import org.cybergarage.xml.*;

/**
 * <p>Data container for UPnP service information and metadata.
 *
 * <p>This class extends NodeData to represent service definitions from UPnP device descriptions. It
 * encapsulates metadata about services including action listeners, subscribers, and service
 * configuration.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>Action listener management
 *   <li>Subscriber list handling
 *   <li>Service configuration data
 *   <li>XML node data inheritance
 *   <li>Event notification support
 * </ul>
 *
 * <p>This class is used by UPnP services to manage their metadata, listener registrations, and
 * subscriber information, enabling proper service operation and event notification functionality.
 *
 * @since 1.0
 */
public class ServiceData extends NodeData {
    /**
     * <p>Creates an empty service data record.
     */
    public ServiceData() {}

    ////////////////////////////////////////////////
    // controlActionListenerList
    ////////////////////////////////////////////////

    private ListenerList controlActionListenerList = new ListenerList();

    /**
     * <p>Returns the control action listener list.
     *
     * @return the listeners registered to receive this service's control actions
     */
    public ListenerList getControlActionListenerList() {
        return controlActionListenerList;
    }

    ////////////////////////////////////////////////
    // scpdNode
    ////////////////////////////////////////////////

    private Node scpdNode = null;

    /**
     * <p>Returns the service control protocol description node.
     *
     * @return the parsed service control protocol description node, null if none was set
     */
    public Node getSCPDNode() {
        return scpdNode;
    }

    /**
     * <p>Records the service control protocol description.
     *
     * @param node the parsed service control protocol description to hold
     */
    public void setSCPDNode(Node node) {
        scpdNode = node;
    }

    ////////////////////////////////////////////////
    // SubscriberList
    ////////////////////////////////////////////////

    private SubscriberList subscriberList = new SubscriberList();

    /**
     * <p>Returns the subscribers registered for this service.
     *
     * @return the subscribers currently registered for this service
     */
    public SubscriberList getSubscriberList() {
        return subscriberList;
    }

    ////////////////////////////////////////////////
    // SID
    ////////////////////////////////////////////////

    private String descriptionURL = "";

    /**
     * <p>Returns the URL of the device description document.
     *
     * @return the URL of the device description document this service came from
     */
    public String getDescriptionURL() {
        return descriptionURL;
    }

    /**
     * <p>Records the URL of the device description document.
     *
     * @param descriptionURL the URL of the device description document this service came from
     */
    public void setDescriptionURL(String descriptionURL) {
        this.descriptionURL = descriptionURL;
    }

    ////////////////////////////////////////////////
    // SID
    ////////////////////////////////////////////////

    private String sid = "";

    /**
     * <p>Returns the subscription identifier for this service.
     *
     * @return the subscription identifier issued for this service
     */
    public String getSID() {
        return sid;
    }

    /**
     * <p>Records the subscription identifier for this service.
     *
     * @param id the subscription identifier issued for this service
     */
    public void setSID(String id) {
        sid = id;
    }

    ////////////////////////////////////////////////
    // Timeout
    ////////////////////////////////////////////////

    private long timeout = 0;

    /**
     * <p>Returns the requested subscription duration.
     *
     * @return the subscription duration in seconds, 0 when the subscription was never leased
     */
    public long getTimeout() {
        return timeout;
    }

    /**
     * <p>Records the requested subscription duration.
     *
     * @param value the subscription duration in seconds requested at lease time
     */
    public void setTimeout(long value) {
        timeout = value;
    }
}
