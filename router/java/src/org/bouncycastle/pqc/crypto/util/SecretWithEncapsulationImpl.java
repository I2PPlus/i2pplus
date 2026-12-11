package org.bouncycastle.pqc.crypto.util;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.security.auth.DestroyFailedException;
import org.bouncycastle.crypto.SecretWithEncapsulation;
import org.bouncycastle.util.Util;

/**
 * <p>Implementation of SecretWithEncapsulation for post-quantum cryptography.
 * Provides secure storage and destruction of encapsulated secrets and session keys.
 */
public class SecretWithEncapsulationImpl
    implements SecretWithEncapsulation
{
    /** <p>Set once the key material has been wiped. */
    private final AtomicBoolean hasBeenDestroyed = new AtomicBoolean(false);

    /** <p>The shared secret that was established. */
    private final byte[] sessionKey;
    /** <p>The encapsulated key sent to the other side. */
    private final byte[] cipher_text;

    /**
     * <p>Stores the shared key and the encapsulated key.
     * @param sessionKey the shared key agreed by the KEM, zeroed by {@link #destroy()} and copied on every read
     * @param cipher_text the encapsulated key produced by the encapsulator, zeroed by destroy() and copied on every read
     */
    public SecretWithEncapsulationImpl(byte[] sessionKey, byte[] cipher_text)
    {
        this.sessionKey = sessionKey;
        this.cipher_text = cipher_text;
    }

    /**
     * <p>Returns a copy of the KEM session key.
     * @return a copy of the KEM session key
     * @throws IllegalStateException if the secret has already been destroyed
     */
    public byte[] getSecret()
    {
        byte[] clone = Util.clone(sessionKey);

        checkDestroyed();

        return clone;
    }

    /**
     * <p>Returns a copy of the encapsulated key.
     * @return a copy of the encapsulated key
     * @throws IllegalStateException if the secret has already been destroyed
     */
    public byte[] getEncapsulation()
    {
        byte[] clone = Util.clone(cipher_text);

        checkDestroyed();

        return clone;
    }

    /**
     * <p>Zeroes the session key and encapsulated key.
     */
    public void destroy()
        throws DestroyFailedException
    {
        if (!hasBeenDestroyed.getAndSet(true))
        {
            Arrays.fill(sessionKey, (byte) 0);
            Arrays.fill(cipher_text, (byte) 0);
        }
    }

    /**
     * <p>Reports whether destroy() has already run.
     * @return true if the secret has been destroyed
     */
    public boolean isDestroyed()
    {
        return hasBeenDestroyed.get();
    }

    /**
     * <p>Throws if the secret has already been destroyed.
     */
    void checkDestroyed()
    {
        if (isDestroyed())
        {
            throw new IllegalStateException("data has been destroyed");
        }
    }
}
