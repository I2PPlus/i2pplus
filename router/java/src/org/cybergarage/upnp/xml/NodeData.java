/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.xml;

import org.cybergarage.xml.*;

/**
 * <p>Base data container for UPnP XML node information.
 *
 * <p>This class provides a foundation for UPnP data structures that are associated with XML nodes.
 * It maintains a reference to the underlying XML node and provides basic data management
 * functionality.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>XML node association
 *   <li>Base data container functionality
 *   <li>Node lifecycle management
 *   <li>XML integration layer
 *   <li>Extensible data structure
 * </ul>
 *
 * <p>This class serves as the base class for more specific UPnP data containers like {@link DeviceData},
 * ServiceData, and ActionData, providing common XML node management functionality across the
 * framework.
 *
 * @since 1.0
 */
public class NodeData {
    /**
     * <p>Creates the container with no XML node attached.
     */
    public NodeData() {
        setNode(null);
    }

    ////////////////////////////////////////////////
    // Node
    ////////////////////////////////////////////////

    private Node node;

    /**
     * <p>Set the XML node.
     *
     * @param node the XML node to set
     */
    public void setNode(Node node) {
        this.node = node;
    }

    /**
     * <p>Get the XML node.
     *
     * @return the XML node
     */
    public Node getNode() {
        return node;
    }
}
