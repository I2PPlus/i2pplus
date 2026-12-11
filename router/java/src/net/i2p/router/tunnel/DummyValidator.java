package net.i2p.router.tunnel;

/**
 * <p>IV validator that accepts all initialization vectors without validation.
 * Used for testing or scenarios where IV validation is not required.
 * Implements IVValidator interface with permissive validation behavior.
 */
class DummyValidator implements IVValidator {
    /** <p>The single instance, shared by all callers. */
    private static final DummyValidator _instance = new DummyValidator();
    /**
     * <p>The shared DummyValidator instance.
     *
     * @return the shared stateless instance
     */
    public static DummyValidator getInstance() { return _instance; }
    /** <p>Utility class, not intended for instantiation. */
    private DummyValidator() {}

    /**
     * <p>Accepts all initialization vectors as valid.
     */
    public boolean receiveIV(byte[] ivData, int ivOffset, byte[] payload, int payloadOffset) { return true; }

}
