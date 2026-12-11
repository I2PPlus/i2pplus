package net.i2p.update;

/**
 * <p>What to update.
 *
 * @since 0.9.4
 */
public enum UpdateType {
    /** <p>Dummy: internal use only. */
    TYPE_DUMMY,
    /** <p>News and announcements. */
    NEWS,
    /** <p>Signed router updates. */
    ROUTER_SIGNED,
    /** <p>Unsigned router updates. */
    ROUTER_UNSIGNED,
    /** <p>Plugin updates. */
    PLUGIN,
    /** <p>GeoIP database updates. */
    GEOIP,
    /** <p>Blocklist updates. */
    BLOCKLIST,
    /** <p>Unused reseed data updates. */
    RESEED,
    /** <p>Unused homepage updates. */
    HOMEPAGE,
    /** <p>Unused addressbook updates. */
    ADDRESSBOOK,
    /** <p>Signed router updates in SU3 format @since 0.9.9. */
    ROUTER_SIGNED_SU3,
    /** <p>News updates in SU3 format @since 0.9.15. */
    NEWS_SU3,
    /** <p>Development router updates in SU3 format @since 0.9.17. */
    ROUTER_DEV_SU3,
    /** <p>API updates @since 0.9.53. */
    API
}
