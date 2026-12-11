package net.i2p.router.web.helpers;

import net.i2p.router.web.HelperBase;

/**
 * <p>Helper for ban configuration page rendering.
 * Displays current ban settings and thresholds.
 * @since 0.9.70
 */
public class ConfigBanHelper extends HelperBase {
    /**
     * <p>Construct a new ConfigBanHelper.
     */
    public ConfigBanHelper() {}

    /** <p>Offenses allowed inside the window before an offender is banned, as a count (default 3). */
    public static final String PROP_MAX_OFFENSES = "router.banlist.maxOffenses";
    /** <p>Window in milliseconds over which offenses accumulate toward a ban (default 15 minutes). */
    public static final String PROP_OFFENSE_WINDOW = "router.banlist.offenseWindow";
    /** <p>Milliseconds after startup during which offenses are not tracked (default 3 minutes). */
    public static final String PROP_STARTUP_GRACE = "router.banlist.startupGrace";
    /** <p>Milliseconds a bad packet offender stays banned (default 60 minutes). */
    public static final String PROP_BAD_PACKET_DURATION = "router.banlist.badPacketDuration";
    /** <p>Set to true to start banning IPs that send malformed packets; default false. */
    public static final String PROP_ENABLE_BAD_PACKET_BAN = "router.banlist.enableBadPacketBan";
    /** <p>Set to true to start banning peers abusing port hopping; default false. */
    public static final String PROP_ENABLE_PORT_HOPPING_BAN = "router.banlist.enablePortHoppingBan";
    /** <p>Set to false to stop loading the subscription blocklist; default true. */
    public static final String PROP_ENABLE_BLOCKLIST = "router.blocklist.enable";
    /** <p>Set to false to stop merging the Tor exit node list into the blocklist; default true. */
    public static final String PROP_ENABLE_TOR_BLOCKLIST = "router.blocklistTor.enable";
    /** <p>Set to true to filter out RouterInfos from the blocked country list; default false. */
    public static final String PROP_ENABLE_COUNTRY_BAN = "router.blocklistCountries.enable";
    /** <p>Set to true to ban XG routers, which take no transit; default false. */
    public static final String PROP_ENABLE_XG_BAN = "router.banlistXG";
    /** <p>Set to true to start banning unreachable low bandwidth routers; default false. */
    public static final String PROP_ENABLE_LU_BAN = "router.banlistLU";
    /** <p>Set to false to stop banning routers advertising more than five introducers on one address; default true. */
    public static final String PROP_ENABLE_INTRODUCER_BAN = "router.banlistIntroducers";
    /** <p>Set to false to stop banning RouterInfos publishing a version above every released version; default true. */
    public static final String PROP_ENABLE_INVALID_VERSION_BAN = "router.banlistInvalidVersion";
    /** <p>Set to false to stop banning RouterInfos with an invalid publication date; default true. */
    public static final String PROP_ENABLE_PUB_DATE_BAN = "router.banlistPubDate";
    /** <p>Set to false to stop banning routers publishing both the reachable and unreachable flags; default true. */
    public static final String PROP_ENABLE_RU_CAPS_BAN = "router.banlistRUCaps";
    /** <p>Set to true to refuse RouterInfos published in our own country; default false. */
    public static final String PROP_ENABLE_BLOCK_MY_COUNTRY = "i2np.blockMyCountry";
    /**
     * <p>Capability ban patterns separated by commas or whitespace; each one bans routers carrying
     * all of its characters, and a trailing '!' group exempts matches, as in "G!f". Empty bans
     * nothing.
     */
    public static final String PROP_CUSTOM_CAPABILITY_BANS = "router.banlistCapabilities";
    /** <p>Two letter country codes to refuse RouterInfos from, comma or space separated. */
    public static final String PROP_COUNTRY_CODES = "router.blockCountries";
    /** <p>Set to true to start banning floodfills that fail to respond; default false. */
    public static final String PROP_ENABLE_UNRESPONSIVE_FLOODFILL_BAN = "router.banlist.enableUnresponsiveFloodfillBan";
    /** <p>Set to false to stop banning routers publishing no version; default true. */
    public static final String PROP_ENABLE_NO_VERSION_BAN = "router.banlist.enableNoVersionBan";
    /** <p>Set to true to start banning peers demanding excess tunnels; default false. */
    public static final String PROP_ENABLE_EXCESSIVE_TUNNEL_REQUESTS_BAN = "router.banlist.enableExcessiveTunnelRequestsBan";
    /** <p>When false, peers seen only as transit next hops are exempt from policy bans. */
    public static final String PROP_BAN_NEXT_HOP = "router.banlist.banNextHop";

    /**
     * <p>Get the maximum number of offenses before a peer is banned.
     *
     * @return the max offenses setting value
     */
    public String getMaxOffenses() {
        return String.valueOf(_context.getProperty(PROP_MAX_OFFENSES, 3));
    }

    /**
     * <p>Get the offense window in minutes.
     *
     * @return the offense window in minutes
     */
    public String getOffenseWindow() {
        long ms = _context.getProperty(PROP_OFFENSE_WINDOW, 15*60*1000);
        return String.valueOf(ms / 60000);
    }

    /**
     * <p>Get the startup grace period in minutes.
     *
     * @return the startup grace in minutes
     */
    public String getStartupGrace() {
        long ms = _context.getProperty(PROP_STARTUP_GRACE, 3*60*1000);
        return String.valueOf(ms / 60000);
    }

    /**
     * <p>Get the bad packet ban duration in minutes.
     *
     * @return the bad packet ban duration in minutes
     */
    public String getBadPacketDuration() {
        long ms = _context.getProperty(PROP_BAD_PACKET_DURATION, 60*60*1000);
        return String.valueOf(ms / 60000);
    }

    /**
     * <p>Get the checked status of the bad packet ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getBadPacketBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_BAD_PACKET_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the port hopping ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getPortHoppingBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_PORT_HOPPING_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the blocklist option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getBlocklistChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_BLOCKLIST, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the Tor blocklist option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getTorBlocklistChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_TOR_BLOCKLIST, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the country ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getCountryBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_COUNTRY_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the XG ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getXgBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_XG_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the LU ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getLuBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_LU_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the introducer-cap ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getIntroducerBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_INTRODUCER_BAN, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the fabricated RouterInfo version ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getInvalidVersionBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_INVALID_VERSION_BAN, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the invalid publication date ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getPubDateBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_PUB_DATE_BAN, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the contradictory reachability caps ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getRuCapsBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_RU_CAPS_BAN, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the block my country option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getBlockMyCountryChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_BLOCK_MY_COUNTRY, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the custom capability ban patterns.
     *
     * @return the custom capability bans string
     */
    public String getCustomCapabilityBans() {
        return _context.getProperty(PROP_CUSTOM_CAPABILITY_BANS, "");
    }

    /**
     * <p>Get the custom country codes for ban filtering.
     *
     * @return the custom country codes string
     */
    public String getCustomCountryCodes() {
        return _context.getProperty(PROP_COUNTRY_CODES, "");
    }

    /**
     * <p>Get the checked status of the unresponsive floodfill ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getUnresponsiveFloodfillBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_UNRESPONSIVE_FLOODFILL_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the no version ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getNoVersionBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_NO_VERSION_BAN, "true"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the excessive tunnel requests ban option.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getExcessiveTunnelRequestsBanChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_ENABLE_EXCESSIVE_TUNNEL_REQUESTS_BAN, "false"));
        return enabled ? "checked" : "";
    }

    /**
     * <p>Get the checked status of the next-hop ban option.
     * <p>
     * When enabled (default), peers resolved from the network that we are
     * not directly connected to - transit next hops as well as client
     * tunnel endpoints - are subject to policy bans like any other peer.
     * When disabled, such peers are exempt from policy bans unless we are
     * directly connected to them.
     *
     * @return "checked" if enabled, empty string otherwise
     */
    public String getBanNextHopChecked() {
        boolean enabled = "true".equals(_context.getProperty(PROP_BAN_NEXT_HOP, "true"));
        return enabled ? "checked" : "";
    }
}

