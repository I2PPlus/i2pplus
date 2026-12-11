package org.bouncycastle.crypto;

import javax.security.auth.Destroyable;

/**
 * <p>Interface describing secret with encapsulation details.
 */
public interface SecretWithEncapsulation
    extends Destroyable
{
    /**
     * <p>Return the secret associated with the encapsulation.
     *
     * @return the secret the encapsulation is for.
     */
    byte[] getSecret();

    /**
     * <p>Return the data that carries the secret in its encapsulated form.
     *
     * @return the encapsulation of the secret.
     */
    byte[] getEncapsulation();
}
