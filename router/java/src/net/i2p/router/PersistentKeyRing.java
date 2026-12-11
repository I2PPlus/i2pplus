package net.i2p.router;


import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.util.KeyRing;

/**
 * <p>ConcurrentHashMap with backing in the {@code router.config} file.
 * {@code router.keyring.key}.{base64 hash, with = replaced with $}={base64 session key}
 * Caution - not all HashMap methods are overridden.
 */
public class PersistentKeyRing extends KeyRing {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;
    /** <p>The context whose properties hold the keys. */
    private final transient RouterContext _ctx;
    /** <p>Start of each stored key's property name. */
    private static final String PROP_PFX = "router.keyring.key.";

    /**
     * <p>Retains the context and loads any keys already persisted in the router config.
     *
     * @param ctx the router context, retained so keys can reach {@code router.config}
     */
    public PersistentKeyRing(RouterContext ctx) {
        super();
        _ctx = ctx;
        addFromProperties();
    }

    /**
     * <p>Store a session key, persisting it to the router config.
     *
     * @param h the destination hash
     * @param sk the session key
     * @return the previous key, or null
     */
    @Override
    public SessionKey put(Hash h, SessionKey sk) {
        SessionKey old = super.put(h, sk);
        if (!sk.equals(old)) {
            _ctx.router().saveConfig(PROP_PFX + h.toBase64().replace("=", "$"),
                                           sk.toBase64());
        }
        return old;
    }

    /**
     * <p>Remove a session key, clearing it from the router config.
     *
     * @param o the destination hash or key
     * @return the previous key, or null
     */
    @Override
    public SessionKey remove(Object o) {
        SessionKey rv = super.remove(o);
        if (rv != null && o instanceof Hash) {
            Hash h = (Hash) o;
            _ctx.router().saveConfig(PROP_PFX + h.toBase64().replace("=", "$"), null);
        }
        return rv;
    }

    /** <p>Loads the keys saved in the router's properties. */
    private void addFromProperties() {
        for (String prop : _ctx.getPropertyNames()) {
            if (!prop.startsWith(PROP_PFX))
                continue;
            String key = _ctx.getProperty(prop);
            if (key == null || key.length() != 44)
                continue;
            String hb = prop.substring(PROP_PFX.length());
            hb = hb.replace("$", "=");
            Hash dest = new Hash();
            SessionKey sk = new SessionKey();
            try {
                dest.fromBase64(hb);
                sk.fromBase64(key);
                super.put(dest, sk);
            } catch (DataFormatException dfe) { /* ignored */ }
        }
    }
}
