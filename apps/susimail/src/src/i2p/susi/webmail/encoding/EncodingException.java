// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail.encoding;

import java.io.IOException;

/**
 * <p>Converted from Exception to IOException in 0.9.33.
 */
public class EncodingException extends IOException {
    /**
     * <p>Comment for <code>serialVersionUID</code>.
     */
    private static final long serialVersionUID = 1L;

    /**
     * <p>Create an EncodingException with a message.
     *
     * @param msg the detail message
     * @since 0.9.33
     */
    public EncodingException( String msg )
    {
        super( msg );
    }

    /**
     * <p>Create an EncodingException with a message and cause.
     *
     * @param msg the detail message
     * @param cause the exception that triggered the encoding failure
     * @since 0.9.33
     */
    public EncodingException(String msg, Exception cause)
    {
        super(msg, cause);
    }

}
