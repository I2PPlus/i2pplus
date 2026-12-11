/*
 * This file is part of SusDNS project for I2P
 * Created on Sep 02, 2005
 * Copyright (C) 2005 <susi23@mail.i2p>
 * License: GPL2 or later
 */

package i2p.susi.dns;

/**
 * <p>Bean providing SusDNS application version and URL information.
 */
public class VersionBean {
    /** <p>Version the JSON API reports when none is configured. */
    private static String version = "0.7";
    /** <p>Home page of the address book service. */
    private static String url = "http://susi.i2p/";

    /** <p>Constructor for bean instantiation. */
    public VersionBean() {
        super();
    }

    /**
     * <p>The SusDNS application version, shown on the DNS server pages.
     *
     * @return the SusDNS version string
     */
    public String getVersion() {return version;}

    /**
     * <p>The project's home page, shown on the DNS server pages.
     *
     * @return the SusDNS project URL
     */
    public String getUrl() {return url;}
}
