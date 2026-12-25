package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import net.i2p.data.Certificate;
import net.i2p.data.PublicKey;
import net.i2p.data.i2np.DeliveryInstructions;
import net.i2p.data.router.RouterInfo;

/**
 * <p>Configuration and content for a garlic message containing one or more cloves.
 * <p>
 * This is the top-level container for a GarlicMessage's cloves, their delivery
 * instructions, and the recipient's encryption key. Individual clove payloads
 * are represented by {@link PayloadGarlicConfig}.
 * <p>
 * Despite the name, instances of this class hold the actual clove references,
 * not just configuration metadata.
 */
class GarlicConfig {
    /** <p>The router the clove is for. */
    private RouterInfo _recipient;
    /** <p>Key to encrypt the clove to. */
    private PublicKey _recipientPublicKey;
    /** <p>Certificate to include, if any. */
    private final Certificate _cert;
    /** <p>Id of the clove being configured. */
    private final long _id;
    /** <p>Time past which the clove is invalid. */
    private final long _expiration;
    /** <p>Nested cloves, for garlic within garlic. */
    private final List<GarlicConfig> _cloveConfigs;
    /** <p>How the recipient should deliver the clove. */
    private final DeliveryInstructions _instructions;

    /**
     * <p>Creates a new GarlicConfig.
     *
     * @param cert the certificate, as carried into {@link #getCertificate()}
     * @param id the unique ID
     * @param expiration the expiration time
     * @param di the delivery instructions
     */
    public GarlicConfig(Certificate cert, long id, long expiration, DeliveryInstructions di) {
        this(new ArrayList<>(4), cert, id, expiration, di);
    }

    /**
     * <p>Creates a new GarlicConfig with existing clove configs.
     *
     * @param cloveConfigs the list of clove configs
     * @param cert the certificate, as carried into getCertificate()
     * @param id the unique ID
     * @param expiration the expiration time
     * @param di the delivery instructions
     */
    protected GarlicConfig(List<GarlicConfig> cloveConfigs, Certificate cert, long id,
                           long expiration, DeliveryInstructions di) {
        _cert = cert;
    _id = id;
    _expiration = expiration;
        _cloveConfigs = cloveConfigs;
        _instructions = di;
    }

    /**
     * <p>Router to receive and process this clove.
     * It opens the delivery instructions and decides what to do: process it
     * locally as an I2NPMessage, or forward that I2NPMessage to a router, a
     * Destination, or a tunnel.
     * <p>
     * Used only if recipient public key is not set.
     *
     * @param info the recipient router info
     */
    public void setRecipient(RouterInfo info) { _recipient = info; }
    /**
     * <p>The router that should receive and process this clove.
     *
     * @return the recipient or null
     */
    public RouterInfo getRecipient() { return _recipient; }

    /**
     * <p>Public key of the router to receive and process this clove.  This is useful
     * for garlic routed messages encrypted to the router at the end of a tunnel,
     * as their RouterIdentity is not known, but a PublicKey they handle is exposed
     * via the LeaseSet.
     *
     * @param recipientPublicKey the recipient's public key
     */
    public void setRecipientPublicKey(PublicKey recipientPublicKey) { _recipientPublicKey = recipientPublicKey; }
    /**
     * <p>The public key of the router that should receive and process this clove.
     *
     * @return the public key or null
     */
    public PublicKey getRecipientPublicKey() { return _recipientPublicKey; }

    /**
     * <p>Certificate for the {@link #getRecipient()} to pay for their processing.
     *
     * @return the certificate passed to the constructor, possibly null
     */
    public Certificate getCertificate() { return _cert; }

    /**
     * <p>Unique ID of the clove.
     *
     * @return the unique ID
     */
    public long getId() { return _id; }

    /**
     * <p>Expiration of the clove, after which it should be dropped.
     *
     * @return the expiration time
     */
    public long getExpiration() { return _expiration; }

    /**
     * <p>Specify how the I2NPMessage in the clove should be handled.
     *
     * @return the delivery instructions
     */
    public DeliveryInstructions getDeliveryInstructions() { return _instructions; }

    /**
     * <p>Add a clove to the current message - if any cloves are added, an I2NP message
     * cannot be specified via setPayload.  This means that the resulting GarlicClove
     * represented by this GarlicConfig must be a GarlicMessage itself.
     *
     * @param config the clove config to add
     */
    public void addClove(GarlicConfig config) {
    if (config != null) {
        _cloveConfigs.add(config);
    }
    }

    /**
     * <p>The number of nested clove configs in this config.
     *
     * @return the clove count
     */
    public int getCloveCount() { return _cloveConfigs.size(); }

    /**
     * <p>The nested clove config at the given position.
     *
     * @param index the 0-based position in the clove list
     * @return the clove config
     */
    public GarlicConfig getClove(int index) { return _cloveConfigs.get(index); }

    /**
     * <p>Clears all clove configs.
     */
    public void clearCloves() { _cloveConfigs.clear(); }

    /**
     * <p>The sub-data included in the {@link #toString()} output.
     *
     * @return sub-data string
     */
    protected String getSubData() { return ""; }

    /** <p>Line separator for the tag dump. */
    private static final String NL = System.getProperty("line.separator");

    @Override
    public String toString() {
    StringBuilder buf = new StringBuilder();
    buf.append("<garlicConfig>").append(NL);
    buf.append("<certificate>").append(getCertificate()).append("</certificate>").append(NL);
    buf.append("<instructions>").append(getDeliveryInstructions()).append("</instructions>").append(NL);
    buf.append("<expiration>").append(new Date(getExpiration())).append("</expiration>").append(NL);
    buf.append("<garlicId>").append(getId()).append("</garlicId>").append(NL);
    buf.append("<recipient>").append(getRecipient()).append("</recipient>").append(NL);
    buf.append("<recipientPublicKey>").append(getRecipientPublicKey()).append("</recipientPublicKey>").append(NL);
    buf.append(getSubData());
    buf.append("<subcloves>").append(NL);
    for (int i = 0; i < getCloveCount(); i++)
        buf.append("<clove>").append(getClove(i)).append("</clove>").append(NL);
    buf.append("</subcloves>").append(NL);
    buf.append("</garlicConfig>").append(NL);
    return buf.toString();
    }
}
