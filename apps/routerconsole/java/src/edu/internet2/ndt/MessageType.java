package edu.internet2.ndt;

/** <p>The NDT control message type constants. */
public class MessageType {
    /** <p>Not instantiable in practice; only constants are used. */
    public MessageType() {}

    /** <p>Communication failure. */
    public static final byte COMM_FAILURE = 0;
    /** <p>Server queue. */
    public static final byte SRV_QUEUE = 1;
    /** <p>Login message. */
    public static final byte MSG_LOGIN = 2;
    /** <p>Test prepare. */
    public static final byte TEST_PREPARE = 3;
    /** <p>Test start. */
    public static final byte TEST_START = 4;
    /** <p>Test message. */
    public static final byte TEST_MSG = 5;
    /** <p>Test finalize. */
    public static final byte TEST_FINALIZE = 6;
    /** <p>Error message. */
    public static final byte MSG_ERROR = 7;
    /** <p>Results message. */
    public static final byte MSG_RESULTS = 8;
    /** <p>Logout message. */
    public static final byte MSG_LOGOUT = 9;
    /** <p>Waiting message. */
    public static final byte MSG_WAITING = 10;
    /** <p>Extended login message. */
    public static final byte MSG_EXTENDED_LOGIN = 11;
}
