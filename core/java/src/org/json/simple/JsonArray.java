package org.json.simple;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;

/**
 * <p>A JSON array: an ordered list of the values a document holds. Built by
 * {@link Jsoner} while parsing, and by hand when composing a document.
 *
 * <p>Elements are not checked as they go in. The list serializes to a JSON
 * array only if {@link Jsoner} can write every element, so an unsupported value
 * surfaces at {@link #toJson()} rather than at insertion.
 *
 * @see Jsoner
 * @since 2.0.0
 */
public class JsonArray extends ArrayList<Object> {
    /**
     * <p>The serialization version this class is compatible with. It needs no
     * change when the only edits are comments, javadocs, new fields, or a field
     * moving between static or transient and their opposites; every other
     * change to the serialized form requires a new value.
     */
    private static final long serialVersionUID = 1L;

    /**
     * <p>Makes an empty array.
     */
    public JsonArray() {
        super();
    }

    /**
     * <p>Makes an array holding the given elements, in order.
     *
     * @param collection the elements to start with
     */
    public JsonArray(final Collection<?> collection) {
        super(collection);
    }

    /**
     * <p>The whole array as JSON text, in one string.
     *
     * @return the array formatted as a JSON array, never null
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
     * <p>Writes the array as a JSON array, each element serialized through
     * {@link Jsoner#serialize(Object, Writer)}.
     *
     * @param writable where the JSON text is sent
     * @throws IOException if the writer fails part-way through the array
     */
    public void toJson(final Writer writable) throws IOException {
        boolean isFirstElement = true;
        final Iterator<Object> elements = this.iterator();
        writable.write('[');
        while (elements.hasNext()) {
            if (isFirstElement) {
                isFirstElement = false;
            } else {
                writable.write(',');
            }
            Jsoner.serialize(elements.next(), writable);
        }
        writable.write(']');
    }
}
