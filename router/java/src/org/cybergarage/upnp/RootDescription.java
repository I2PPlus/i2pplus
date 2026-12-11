package org.cybergarage.upnp;

/**
 * <p>Root description for UPnP devices.
 *
 *         Copyright (c) 2005
 */
public interface RootDescription {

    /**
     * <p>Name of the XML element wrapping a UPnP device description.
     */
    public final String ROOT_ELEMENT = "root";
    /**
     * <p>Namespace URI qualifying the root element.
     */
    public final String ROOT_ELEMENT_NAMESPACE = "urn:schemas-upnp-org:device-1-0";

    /**
     * <p>Name of the element carrying the specification version.
     */
    public final String SPECVERSION_ELEMENT = "specVersion";
    /**
     * <p>Name of the element holding the major version number.
     */
    public final String MAJOR_ELEMENT = "major";
    /**
     * <p>Name of the element holding the minor version number.
     */
    public final String MINOR_ELEMENT = "minor";
    /**
     * <p>Name of the element wrapping the device's service list.
     */
    public final String SERVICE_LIST_ELEMENT = "serviceList";
}
