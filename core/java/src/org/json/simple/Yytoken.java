package org.json.simple;

/**
 * <p>One token of the JSON grammar as the scanner recognizes it: a structural
 * delimiter, a separator, or a literal value. The parser consumes a stream of
 * these to build the document's structure.
 *
 * @since 2.0.0
 */
class Yytoken {
    /**
     * <p>The grammar elements a token can be. Every kind but
     * {@link #DATUM} carries its own text as its value.
     */
    enum Types {
        /** <p>The <code>:</code> between an object's key and its value. */
        COLON,
        /** <p>The <code>,</code> between object members or array elements. */
        COMMA,
        /** <p>A literal - a string, number, boolean or null - carrying the parsed value. */
        DATUM,
        /** <p>End of input. */
        END,
        /** <p>The <code>{</code> opening an object. */
        LEFT_BRACE,
        /** <p>The <code>[</code> opening an array. */
        LEFT_SQUARE,
        /** <p>The <code>}</code> closing an object. */
        RIGHT_BRACE,
        /** <p>The <code>]</code> closing an array. */
        RIGHT_SQUARE;
    }

    /**
     * <p>Which grammar element this token is.
     */
    private final Types type;
    /**
     * <p>The token's text for a structural token, the parsed literal for a
     * {@link Types#DATUM}.
     */
    private final Object value;

    /**
     * <p>Makes one token. The value is used only for a {@link Types#DATUM};
     * every other kind carries its own delimiter text, so a value passed with
     * one is ignored.
     *
     * @param type the grammar element the token is
     * @param value the literal for a datum token, ignored otherwise
     * @see Types
     */
    Yytoken(final Types type, final Object value) {
        /* Every type but DATUM carries its own delimiter text. */
        switch (type) {
            case COLON: this.value = ":";
                break;
            case COMMA: this.value = ",";
                break;
            case END: this.value = "";
                break;
            case LEFT_BRACE: this.value = "{";
                break;
            case LEFT_SQUARE: this.value = "[";
                break;
            case RIGHT_BRACE: this.value = "}";
                break;
            case RIGHT_SQUARE: this.value = "]";
                break;
            default: this.value = value;
                break;
        }
        this.type = type;
    }

    /**
     * <p>Which grammar element was read.
     *
     * @return the token's type, never null
     * @see Types
     */
    Types getType() {
        return this.type;
    }

    /**
     * <p>What the token carries: the delimiter's text for a structural token,
     * the parsed string, number, Boolean or null for a datum.
     *
     * @return the token's value
     * @see Types
     */
    Object getValue() {
        return this.value;
    }

    /**
     * <p>Renders the token as its type name with its value in parentheses, for
     * debug output only - not JSON.
     *
     * @return the token described, never null
     */
    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        sb.append(this.type.toString()).append("(").append(this.value).append(")");
        return sb.toString();
    }
}
