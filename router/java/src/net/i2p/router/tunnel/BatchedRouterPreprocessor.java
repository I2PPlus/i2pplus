package net.i2p.router.tunnel;

import java.util.List;
import java.util.Properties;
import net.i2p.router.RouterContext;
import net.i2p.util.SystemVersion;

/**
 * <p>Honor the 'batchFrequency' tunnel pool setting or the '{@code router.batchFrequency}'
 * router config setting, and track fragmentation.
 */
class BatchedRouterPreprocessor extends BatchedPreprocessor {
    /** <p>The tunnel the batch is built for. */
    private final TunnelCreatorConfig _config;
    /** <p>The hop config for inbound gateways. */
    protected final HopConfig _hopConfig;
    /** <p>Delay before the first batch is sent, in ms. */
    private final long _sendDelay;

    /**
     * <p>How frequently should we flush non-full messages, in milliseconds
     * This goes in I2CP custom options for the pool.
     * Only applies to OBGWs.
     */
    public static final String PROP_BATCH_FREQUENCY = "batchFrequency";
    /** <p>This goes in router advanced config. */
    public static final String PROP_ROUTER_BATCH_FREQUENCY = "router.batchFrequency";
    /** <p>For client OBGWs only (our data). */
    public static final int OB_CLIENT_BATCH_FREQ = SystemVersion.isSlow() ? 37 : 25;
    /** <p>For exploratory OBGWs only (our tunnel tests and build messages). */
    public static final int OB_EXPL_BATCH_FREQ = SystemVersion.isSlow() ? 100 : 75;
    /** <p>For IBGWs for efficiency (not our data). */
    public static final int DEFAULT_BATCH_FREQUENCY = SystemVersion.isSlow() ? 75 : 50;

    /**
     * <p>Create a preprocessor for outbound gateway tunnels.
     *
     * @param ctx the router context
     * @param cfg the tunnel creator config
     */
    public BatchedRouterPreprocessor(RouterContext ctx, TunnelCreatorConfig cfg) {
        super(ctx, getName(cfg));
        _config = cfg;
        _hopConfig = null;
        _sendDelay = initialSendDelay();
    }

    /**
     * <p>Create a preprocessor for inbound gateway tunnels.
     *
     * @param ctx the router context
     * @param cfg the hop config
     */
    public BatchedRouterPreprocessor(RouterContext ctx, HopConfig cfg) {
        super(ctx, getName(cfg));
        _config = null;
        _hopConfig = cfg;
        _sendDelay = initialSendDelay();
    }

    /**
     * <p>Names a hop for the log. The role leads and the tunnel id follows, so the
     * pair never reads as one of the bracketed hash forms the console parses.
     * Package-visible so the presentation is testable.
     *
     * @param cfg the hop's configuration
     * @return the name to show
     */
    static String getName(HopConfig cfg) {
        if (cfg == null) return "Inbound gateway unknown";
        long id = cfg.getReceiveTunnelId();
        if (id != 0)
            return "Inbound gateway " + id;
        id = cfg.getSendTunnelId();
        if (id != 0)
            return "Inbound gateway " + id;
        else
            return "Inbound gateway unknown";
    }

    /**
     * <p>Names a tunnel for the log, in the same role-then-id form.
     *
     * @param cfg the tunnel's configuration
     * @return the name to show
     */
    static String getName(TunnelCreatorConfig cfg) {
        if (cfg == null) return "Outbound tunnel unknown";
        long id = cfg.getConfig(0).getReceiveTunnelId();
        if (id != 0)
            return "Outbound tunnel " + id;
        id = cfg.getConfig(0).getSendTunnelId();
        if (id != 0)
            return "Outbound tunnel " + id;
        else
            return "Outbound tunnel unknown";
    }

    /**
     * <p>How long we should wait before flushing a batch.
     *
     * @return the send delay, in ms
     * @since 0.9.72+
     */
    @Override
    protected long getSendDelay() { return _sendDelay; }

    /**
     * <p>Chooses the delay before the first batch is sent, extending the
     * batching time for exploratory OBGWs: they carry many small tunnel test
     * messages and build messages that don't fit perfectly, and those are not
     * as delay-sensitive. Config changes are not picked up after the
     * preprocessor is created, but a preprocessor's lifetime is only 10
     * minutes, so just wait.
     *
     * @return the delay, in ms
     */
    private long initialSendDelay() {
        if (_config != null) {
            Properties opts = _config.getOptions();
            if (opts != null) {
                String freq = opts.getProperty(PROP_BATCH_FREQUENCY);
                if (freq != null) {
                    try {
                        return Integer.parseInt(freq);
                    } catch (NumberFormatException nfe) { /* ignored */ }
                }
            }
        }

        int def;
        if (_config != null) {
            if (_config.getDestination() != null)
                def = OB_CLIENT_BATCH_FREQ;
            else
                def = OB_EXPL_BATCH_FREQ;
        } else {
            def = DEFAULT_BATCH_FREQUENCY;
        }
        return _context.getProperty(PROP_ROUTER_BATCH_FREQUENCY, def);
    }

    @Override
    protected void notePreprocessing(long messageId, int numFragments, int totalLength, List<Long> messageIds, String msg) {
        if (_config != null)
            _context.messageHistory().fragmentMessage(messageId, numFragments, totalLength, messageIds, _config, msg);
        else
            _context.messageHistory().fragmentMessage(messageId, numFragments, totalLength, messageIds, _hopConfig, msg);
    }

}
