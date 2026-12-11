package net.i2p.update;

/**
 * <p>Transport mechanism for getting something.
 *
 * @since 0.9.4
 */
public enum UpdateMethod {
    /** <p>Dummy: internal use only. */
    METHOD_DUMMY,
    /** <p>HTTP via .i2p or outproxy. */
    HTTP,
    /** <p>Direct HTTP via clearnet. */
    HTTP_CLEARNET,
    /** <p>Direct HTTPS via clearnet. */
    HTTPS_CLEARNET,
    /** <p>BitTorrent protocol. */
    TORRENT,
    /** <p>Gnutella protocol. */
    GNUTELLA,
    /** <p>IMule protocol. */
    IMULE,
    /** <p>Tahoe-LAFS protocol. */
    TAHOE_LAFS,
    /** <p>Debian package manager. */
    DEBIAN,
    /** <p>Local file. */
    FILE
}
