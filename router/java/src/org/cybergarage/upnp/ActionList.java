/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.upnp;

import java.util.Vector;

/** <p>A list of UPnP actions. Extends Vector to provide action-specific functionality. */
public class ActionList extends Vector<Action> {
    ////////////////////////////////////////////////
    //	Constants
    ////////////////////////////////////////////////

    /** <p>The element name for action list in XML */
    public static final String ELEM_NAME = "actionList";

    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /** <p>Constructs a new ActionList. */
    public ActionList() {}

    ////////////////////////////////////////////////
    //	Methods
    ////////////////////////////////////////////////

    /**
     * <p>Gets the action at the specified index.
     *
     * @param n a position in this vector
     * @return the action at the specified index
     */
    public Action getAction(int n) {
        return get(n);
    }
}
