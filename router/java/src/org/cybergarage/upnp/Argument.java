/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.upnp;

import org.cybergarage.upnp.xml.ArgumentData;
import org.cybergarage.xml.Node;

/**
 * <p>Represents a UPnP argument for an action.
 * An argument has a name, direction (in/out), and an optional related state variable.
 */
public class Argument {
    ////////////////////////////////////////////////
    //	Constants
    ////////////////////////////////////////////////

    /** <p>Element name for argument */
    public static final String ELEM_NAME = "argument";

    /** <p>Direction constant for input arguments */
    public static final String IN = "in";

    /** <p>Direction constant for output arguments */
    public static final String OUT = "out";

    ////////////////////////////////////////////////
    //	Member
    ////////////////////////////////////////////////

    private Node argumentNode;
    /** <p>The node of the service this argument belongs to. */
    private Node serviceNode;

    /**
     * <p>Gets the argument node containing argument definition.
     *
     * @return the node holding this argument's definition
     */
    public Node getArgumentNode() {
        return argumentNode;
    }

    /**
     * <p>Gets the service node this argument belongs to.
     *
     * @return the node of the service this argument belongs to
     */
    private Node getServiceNode() {
        return serviceNode;
    }

    /**
     * <p>Gets the service this argument belongs to.
     *
     * @return service object
     */
    public Service getService() {
        return new Service(getServiceNode());
    }

    /**
     * <p>Sets the service this argument belongs to.
     *
     * @param s service to set
     */
    void setService(Service s) {
        s.getServiceNode();
    }

    /**
     * <p>Gets the action node this argument belongs to.
     *
     * @return action node, or null if not found
     */
    public Node getActionNode() {
        Node argumentLinstNode = getArgumentNode().getParentNode();
        if (argumentLinstNode == null) return null;
        Node actionNode = argumentLinstNode.getParentNode();
        if (actionNode == null) return null;
        if (Action.isActionNode(actionNode) == false) return null;
        return actionNode;
    }

    /**
     * <p>Gets the action this argument belongs to.
     *
     * @return action object
     */
    public Action getAction() {
        return new Action(getServiceNode(), getActionNode());
    }

    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /**
     * <p>Creates a new Argument with no associated service.
     */
    public Argument() {
        argumentNode = new Node(ELEM_NAME);
        serviceNode = null;
    }

    /**
     * <p>Creates a new Argument associated with the specified service node.
     *
     * @param servNode service node to associate
     */
    public Argument(Node servNode) {
        argumentNode = new Node(ELEM_NAME);
        serviceNode = servNode;
    }

    /**
     * <p>Creates a new Argument associated with the specified service node and argument node.
     *
     * @param servNode service node to associate
     * @param argNode argument node containing definition
     */
    public Argument(Node servNode, Node argNode) {
        serviceNode = servNode;
        argumentNode = argNode;
    }

    /**
     * <p>Creates a new Argument with the specified name and value.
     *
     * @param name argument name
     * @param value argument value
     */
    public Argument(String name, String value) {
        this();
        setName(name);
        setValue(value);
    }

    ////////////////////////////////////////////////
    //	isArgumentNode
    ////////////////////////////////////////////////

    /**
     * <p>Checks if the specified node is an argument node.
     *
     * @param node node to check
     * @return true if the node is an argument node, false otherwise
     */
    public static boolean isArgumentNode(Node node) {
        return Argument.ELEM_NAME.equals(node.getName());
    }

    ////////////////////////////////////////////////
    //	name
    ////////////////////////////////////////////////

    private static final String NAME = "name";

    /**
     * <p>Sets the name of this argument.
     *
     * @param value name to set
     */
    public void setName(String value) {
        getArgumentNode().setNode(NAME, value);
    }

    /**
     * <p>Gets the name of this argument.
     *
     * @return argument name
     */
    public String getName() {
        return getArgumentNode().getNodeValue(NAME);
    }

    ////////////////////////////////////////////////
    //	direction
    ////////////////////////////////////////////////

    private static final String DIRECTION = "direction";

    /**
     * <p>Sets the direction of this argument (in or out).
     *
     * @param value direction to set
     */
    public void setDirection(String value) {
        getArgumentNode().setNode(DIRECTION, value);
    }

    /**
     * <p>Gets the direction of this argument.
     *
     * @return direction string ("in" or "out")
     */
    public String getDirection() {
        return getArgumentNode().getNodeValue(DIRECTION);
    }

    /**
     * <p>Checks if this argument is an input argument.
     *
     * @return true if direction is "in", false otherwise
     */
    public boolean isInDirection() {
        String dir = getDirection();
        if (dir == null) return false;
        return dir.equalsIgnoreCase(IN);
    }

    /**
     * <p>Checks if this argument is an output argument.
     *
     * @return true if direction is "out", false otherwise
     */
    public boolean isOutDirection() {
        return !isInDirection();
    }

    ////////////////////////////////////////////////
    //	relatedStateVariable
    ////////////////////////////////////////////////

    private static final String RELATED_STATE_VARIABLE = "relatedStateVariable";

    /**
     * <p>Sets the name of the related state variable for this argument.
     *
     * @param value state variable name to set
     */
    public void setRelatedStateVariableName(String value) {
        getArgumentNode().setNode(RELATED_STATE_VARIABLE, value);
    }

    /**
     * <p>Gets the name of the related state variable for this argument.
     *
     * @return related state variable name
     */
    public String getRelatedStateVariableName() {
        return getArgumentNode().getNodeValue(RELATED_STATE_VARIABLE);
    }

    /**
     * <p>Gets the related state variable for this argument.
     *
     * @return state variable object, or null if not found
     */
    public StateVariable getRelatedStateVariable() {
        Service service = getService();
        if (service == null) return null;
        String relatedStatVarName = getRelatedStateVariableName();
        return service.getStateVariable(relatedStatVarName);
    }

    ////////////////////////////////////////////////
    //	UserData
    ////////////////////////////////////////////////

    /**
     * <p>Gets the argument data associated with this argument.
     *
     * @return argument data object
     */
    private ArgumentData getArgumentData() {
        Node node = getArgumentNode();
        ArgumentData userData = (ArgumentData) node.getUserData();
        if (userData == null) {
            userData = new ArgumentData();
            node.setUserData(userData);
            userData.setNode(node);
        }
        return userData;
    }

    ////////////////////////////////////////////////
    //	value
    ////////////////////////////////////////////////

    /**
     * <p>Sets the string value of this argument.
     *
     * @param value value to set
     */
    public void setValue(String value) {
        getArgumentData().setValue(value);
    }

    /**
     * <p>Sets the integer value of this argument.
     *
     * @param value integer value to set
     */
    public void setValue(int value) {
        setValue(Integer.toString(value));
    }

    /**
     * <p>Gets the string value of this argument.
     *
     * @return argument value as string
     */
    public String getValue() {
        return getArgumentData().getValue();
    }

    /**
     * <p>Gets the integer value of this argument.
     *
     * @return argument value as integer, or 0 if parsing fails
     */
    public int getIntegerValue() {
        String value = getValue();
        try {
            return Integer.parseInt(value);
        } catch (Exception e) { /* ignored */ }
        return 0;
    }

    ////////////////////////////////////////////////
    //	userData
    ////////////////////////////////////////////////

    /** <p>User-defined data associated with this argument */
    private Object userData = null;

    /**
     * <p>Sets user-defined data for this argument.
     *
     * @param data data to set
     */
    public void setUserData(Object data) {
        userData = data;
    }

    /**
     * <p>Gets the user-defined data associated with this argument.
     *
     * @return user data object
     */
    public Object getUserData() {
        return userData;
    }
}
