package com.southernstorm.noise.protocol;

/**
 * <p>Information about all supported handshake patterns.
 */
class Pattern {

    /** <p>Private constructor prevents instantiation */
    private Pattern() {}

    /** <p>Token code: S */
    public static final short S = 1;
    /** <p>Token code: E */
    public static final short E = 2;
    /** <p>Token code: EE */
    public static final short EE = 3;
    /** <p>Token code: ES */
    public static final short ES = 4;
    /** <p>Token code: SE */
    public static final short SE = 5;
    /** <p>Token code: SS */
    public static final short SS = 6;
    /** <p>Token code: F */
    public static final short F = 7;
    /** <p>Token code: FF */
    public static final short FF = 8;
    /** <p>Token code: FLIP_DIR */
    public static final short FLIP_DIR = 255;

    /** <p>Flag bit: local static */
    public static final short FLAG_LOCAL_STATIC = 0x0001;
    /** <p>Flag bit: local ephemeral */
    public static final short FLAG_LOCAL_EPHEMERAL = 0x0002;
    /** <p>Flag bit: local required */
    public static final short FLAG_LOCAL_REQUIRED = 0x0004;
    /** <p>Flag bit: local ephemeral required */
    public static final short FLAG_LOCAL_EPHEM_REQ = 0x0008;
    /** <p>Flag bit: local hybrid */
    public static final short FLAG_LOCAL_HYBRID = 0x0010;
    /** <p>Flag bit: local hybrid required */
    public static final short FLAG_LOCAL_HYBRID_REQ = 0x0020;
    /** <p>Flag bit: remote static */
    public static final short FLAG_REMOTE_STATIC = 0x0100;
    /** <p>Flag bit: remote ephemeral */
    public static final short FLAG_REMOTE_EPHEMERAL = 0x0200;
    /** <p>Flag bit: remote required */
    public static final short FLAG_REMOTE_REQUIRED = 0x0400;
    /** <p>Flag bit: remote ephemeral required */
    public static final short FLAG_REMOTE_EPHEM_REQ = 0x0800;
    /** <p>Flag bit: remote hybrid */
    public static final short FLAG_REMOTE_HYBRID = 0x1000;
    /** <p>Flag bit: remote hybrid required */
    public static final short FLAG_REMOTE_HYBRID_REQ = 0x2000;

    /** <p>Token sequence of the Noise N handshake pattern. */
    private static final short[] noise_pattern_N = {
        FLAG_LOCAL_EPHEMERAL |
        FLAG_REMOTE_STATIC |
        FLAG_REMOTE_REQUIRED,

        E,
        ES
    };

    /** <p>Token sequence of the Noise XK handshake pattern. */
    private static final short[] noise_pattern_XK = {
        FLAG_LOCAL_STATIC |
        FLAG_LOCAL_EPHEMERAL |
        FLAG_REMOTE_STATIC |
        FLAG_REMOTE_EPHEMERAL |
        FLAG_REMOTE_REQUIRED,

        E,
        ES,
        FLIP_DIR,
        E,
        EE,
        FLIP_DIR,
        S,
        SE
    };

    /** <p>Token sequence of the Noise IK handshake pattern. */
    private static final short[] noise_pattern_IK = {
        FLAG_LOCAL_STATIC |
        FLAG_LOCAL_EPHEMERAL |
        FLAG_REMOTE_STATIC |
        FLAG_REMOTE_EPHEMERAL |
        FLAG_REMOTE_REQUIRED,

        E,
        ES,
        S,
        SS,
        FLIP_DIR,
        E,
        EE,
        SE
    };

    /**
     * <p>The flags of the IKhfs handshake pattern.
     *
     * @since 0.9.67
     */
    private static final short[] noise_pattern_IKhfs = {
        FLAG_LOCAL_STATIC |
        FLAG_LOCAL_EPHEMERAL |
        FLAG_LOCAL_HYBRID |
        FLAG_REMOTE_STATIC |
        FLAG_REMOTE_EPHEMERAL |
        FLAG_REMOTE_HYBRID |
        FLAG_REMOTE_REQUIRED,

        E,
        ES,
        F,
        S,
        SS,
        FLIP_DIR,
        E,
        EE,
        F,
        FF,
        SE
    };

    /**
     * <p>The flags of the XKhfs handshake pattern.
     *
     * @since 0.9.69
     */
    private static final short[] noise_pattern_XKhfs = {
        FLAG_LOCAL_STATIC |
        FLAG_LOCAL_EPHEMERAL |
        FLAG_LOCAL_HYBRID |
        FLAG_REMOTE_STATIC |
        FLAG_REMOTE_EPHEMERAL |
        FLAG_REMOTE_HYBRID |
        FLAG_REMOTE_REQUIRED,

        E,
        ES,
        F,
        FLIP_DIR,
        E,
        EE,
        F,
        FF,
        FLIP_DIR,
        S,
        SE
    };

    /**
     * <p>Look up the description information for a pattern.
     *
     * @param name The name of the pattern.
     * @return The pattern description or null.
     */
    public static short[] lookup(String name)
    {
        if (name.equals("N"))
            return noise_pattern_N;
        else if (name.equals("XK"))
            return noise_pattern_XK;
        else if (name.equals("IK"))
            return noise_pattern_IK;
        else if (name.equals("IKhfs"))
            return noise_pattern_IKhfs;
        else if (name.equals("XKhfs"))
            return noise_pattern_XKhfs;
        return null;
    }

    /**
     * <p>Reverses the local and remote flags for a pattern.
     *
     * @param flags The flags, assuming that the initiator is "local".
     * @return The reversed flags, with the responder now being "local".
     */
    public static short reverseFlags(short flags)
    {
        return (short)(((flags >> 8) & 0x00FF) | ((flags << 8) & 0xFF00));
    }
}
