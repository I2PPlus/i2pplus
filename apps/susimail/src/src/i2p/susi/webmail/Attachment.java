// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <p>Represents an email attachment with metadata and file data.
 * @since 0.9.33
 */
public class Attachment {
    /**
     * <p>Unique per-process id, used as the attachment id in the compose UI.
     * @since 0.9.71+
     */
    private static final AtomicInteger _nextId = new AtomicInteger(1);
    /**
     * <p>The id of this attachment, unique per process.
     * @since 0.9.71+
     */
    public final int id = _nextId.getAndIncrement();
    /**
     * <p>Suggested file name for the attachment.
     */
    private final String fileName;
    /**
     * <p>MIME content type of the attachment.
     */
    private final String contentType;
    /**
     * <p>MIME transfer encoding of the attachment.
     */
    private final String transferEncoding;
    /**
     * <p>The file containing the attachment data.
     */
    private final File data;

    /**
     * <p>Reference a file to be attached to an email.
     *
     * @param name the file name
     * @param type the content type
     * @param encoding the transfer encoding, non-null
     * @param data the file containing the attachment data
     */
    Attachment(String name, String type, String encoding, File data) {
        fileName = name;
        contentType = type;
        transferEncoding = encoding;
        this.data = data;
    }

    /**
     * <p>The attachment's suggested file name.
     *
     * @return the file name, may be null
     */
    public String getFileName() {return fileName;}

    /**
     * <p>The MIME transfer encoding of the attachment data.
     *
     * @return the transfer encoding, non-null
     */
    public String getTransferEncoding() {return transferEncoding;}

    /**
     * <p>The MIME content type of the attachment.
     *
     * @return the content type, or null if the part had no Content-Type header
     */
    public String getContentType() {return contentType;}

    /**
     * <p>Returns an input stream for reading the attachment data.
     *
     * @return an input stream for reading the attachment data
     * @throws IOException if the file cannot be opened for reading
     */
    public InputStream getData() throws IOException {return new FileInputStream(data);}

    /**
     * <p>Returns the absolute path to the data file.
     *
     * @return absolute path to the data file
     * @since 0.9.35
     */
    public String getPath() {return data.getAbsolutePath();}

    /**
     * <p>The unencoded size.
     *
     * @return the unencoded size
     * @since 0.9.33
     */
    public long getSize() {return data.length();}

    /**
     * <p>Delete the data file.
     * @since 0.9.33
     */
    public void deleteData() {data.delete();}

    /**
     * <p>Returns a hash code based on the file name and data file.
     * @return the hash code
     * @since 0.9.38
     */
    @Override
    public int hashCode() {return fileName.hashCode() ^ data.hashCode();}

    /**
     * <p>Compares this attachment to another for equality.
     * @param o the object to compare with
     * @return true if the attachments are equal
     * @since 0.9.38
     */
    @Override
    public boolean equals (Object o) {
        if (o == null || !(o instanceof Attachment)) {return false;}
        Attachment a = (Attachment) o;
        return fileName.equals(a.fileName) && data.equals(a.data);
    }

}
