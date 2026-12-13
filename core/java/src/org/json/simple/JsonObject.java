package org.json.simple;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * <p>A JSON object: a map of string keys to the values a document holds. Built
 * by {@link Jsoner} while parsing, and by hand when composing a document. Keys
 * are strings because that is the one thing JSON's grammar requires of a key.
 *
 * <p>Values are not checked as they go in. The map serializes to a JSON object
 * only if {@link Jsoner} can write every value, so an unsupported value
 * surfaces at {@link #toJson()} rather than at insertion.
 *
 * @see Jsoner
 * @since 2.0.0
 */
public class JsonObject extends HashMap<String, Object> {
    /**
     * <p>The serialization version this class is compatible with. It needs no
     * change when the only edits are comments, javadocs, new fields, or a field
     * moving between static or transient and their opposites; every other
     * change to the serialized form requires a new value.
     */
    private static final long serialVersionUID = 2L;

    /**
     * <p>Makes an empty object.
     */
    public JsonObject() {
        super();
    }

    /**
     * <p>Makes an object holding the given mappings. Values are taken as they
     * are, so a value the writer cannot serialize leaves the object
     * unserializable rather than being converted on the way in.
     *
     * @param map the mappings to start with
     */
    public JsonObject(final Map<String, ?> map) {
        super(map);
    }

    /**
     * <p>The whole object as JSON text, in one string.
     *
     * @return the map formatted as a JSON object, never null
     */
    public String toJson() {
        final StringWriter writable = new StringWriter();
        try {
            this.toJson(writable);
        } catch (final IOException caught) {
            /* StringWriter does not throw. */
        }
        return writable.toString();
    }

    /**
     * <p>Writes the map as a JSON object, entry by entry: key, colon, value,
     * each serialized through {@link Jsoner#serialize(Object, Writer)}. Entry
     * order is the map's own, which JSON permits but a reader may not expect
     * from a hash map.
     *
     * @param writable where the JSON text is sent
     * @throws IOException if the writer fails part-way through the object
     */
    public void toJson(final Writer writable) throws IOException {
        boolean isFirstEntry = true;
        final Iterator<Map.Entry<String, Object>> entries = this.entrySet().iterator();
        writable.write('{');
        while (entries.hasNext()) {
            if (isFirstEntry) {
                isFirstEntry = false;
            } else {
                writable.write(',');
            }
            final Map.Entry<String, Object> entry = entries.next();
            Jsoner.serialize(entry.getKey(), writable);
            writable.write(':');
            Jsoner.serialize(entry.getValue(), writable);
        }
        writable.write('}');
    }
}
