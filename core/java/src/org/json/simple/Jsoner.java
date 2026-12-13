package org.json.simple;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.Set;
import java.util.Map;

/**
 * <p>Parses and writes JSON text. Every method is static and holds no state,
 * so the class is safe to call from several threads at once.
 *
 * <p>Parsing is strict about structure - an unexpected token aborts with a
 * {@link DeserializationException} naming its position - but it accepts the
 * three root forms RFC 4627 allows: an object, an array, or a single value.
 * Writing goes the other way, from Java objects to text, and refuses anything
 * that has no JSON representation rather than inventing one.
 *
 * @since 2.0.0
 */
public class Jsoner {
    /**
     * <p>What a parse may accept as its root value, and whether it may read
     * more than one value from the same stream.
     */
    private static enum DeserializationOptions {
        /** <p>Read several values laid end to end instead of stopping at the first. */
        ALLOW_CONCATENATED_JSON_VALUES,
        /** <p>Accept an array as the root value. */
        ALLOW_JSON_ARRAYS,
        /** <p>Accept a bare string, number, boolean or null as the root value. */
        ALLOW_JSON_DATA,
        /** <p>Accept an object as the root value. */
        ALLOW_JSON_OBJECTS;
    }

    /**
     * <p>How far the parser has got, one entry per open construct. The parser
     * consumes one token at a time and pushes the state back for whatever the
     * token opened, so nesting is tracked without recursion.
     */
    private static enum States {
        /** <p>A value is complete; stop unless more values are allowed. */
        DONE,
        /** <p>Nothing read yet. */
        INITIAL,
        /** <p>The state stack ran empty, so the token has no place in the document. */
        PARSED_ERROR,
        /** <p>Inside an array, expecting an element or a separator. */
        PARSING_ARRAY,
        /** <p>Inside an object, expecting the value that follows a key. */
        PARSING_ENTRY,
        /** <p>Inside an object, expecting a key or the closing brace. */
        PARSING_OBJECT;
    }

    /**
     * <p>Static methods only; there is nothing for an instance to hold.
     */
    private Jsoner() {
    }

    /**
     * <p>Reads one JSON value from a stream.
     *
     * @param readableDeserializable the text to parse
     * @return a {@link JsonObject}, {@link JsonArray}, String, Number, Boolean
     *         or null matching the document
     * @throws DeserializationException if the text is not well-formed JSON, or
     *                                  if it holds more than one value
     */
    public static Object deserialize(final Reader readableDeserializable) throws DeserializationException {
        return Jsoner.deserialize(readableDeserializable, EnumSet.of(DeserializationOptions.ALLOW_JSON_ARRAYS,
                                  DeserializationOptions.ALLOW_JSON_OBJECTS, DeserializationOptions.ALLOW_JSON_DATA)).get(0);
    }

    /**
     * <p>The parser: pulls tokens from the lexer and feeds them to a state
     * machine that builds the value stack as it goes.
     *
     * @param deserializable the text to parse
     * @param flags which root values and how many values the parse may accept
     * @return every value read, in document order
     * @throws DeserializationException on a token the grammar does not allow at
     *                                  that point, or one the flags forbid, with
     *                                  the offending token and its position
     */
    private static JsonArray deserialize(final Reader deserializable, final Set<DeserializationOptions> flags)
                                         throws DeserializationException {
        final Yylex lexer = new Yylex(deserializable);
        final LinkedList<States> stateStack = new LinkedList<>();
        final LinkedList<Object> valueStack = new LinkedList<>();
        /* How many root values the caller gets back; one more each time a
         * second document starts, so the stack knows when the outermost value
         * has closed */
        int rootValues = 1;
        stateStack.addLast(States.INITIAL);
        States state;
        Yytoken token;
        do {
            state = popNextState(stateStack);
            token = lexNextToken(lexer);
            switch (state) {
                /* A root value is complete. Keep going only if the caller asked
                 * for concatenated documents, and treat what follows as a fresh
                 * root value. */
                case DONE:
                    if (!flags.contains(DeserializationOptions.ALLOW_CONCATENATED_JSON_VALUES)
                            || token.getType() == Yytoken.Types.END) {
                        break;
                    }
                    rootValues++;
                    /* Fall through to the initial state. */
                /* Nothing has been read for this value yet, so the token opens it. */
                case INITIAL:
                    switch (token.getType()) {
                        /* A string, number, boolean or null. */
                        case DATUM:
                            if (!flags.contains(DeserializationOptions.ALLOW_JSON_DATA)) {
                                throw disallowed(lexer, token);
                            }
                            valueStack.addLast(token.getValue());
                            stateStack.addLast(States.DONE);
                            break;
                        /* An object. */
                        case LEFT_BRACE:
                            if (!flags.contains(DeserializationOptions.ALLOW_JSON_OBJECTS)) {
                                throw disallowed(lexer, token);
                            }
                            valueStack.addLast(new JsonObject());
                            stateStack.addLast(States.PARSING_OBJECT);
                            break;
                        /* An array. */
                        case LEFT_SQUARE:
                            if (!flags.contains(DeserializationOptions.ALLOW_JSON_ARRAYS)) {
                                throw disallowed(lexer, token);
                            }
                            valueStack.addLast(new JsonArray());
                            stateStack.addLast(States.PARSING_ARRAY);
                            break;
                        /* END or a separator with nothing open. */
                        default:
                            throw unexpected(lexer, token);
                    }
                    break;
                /* The state stack was empty, so this token has no construct to
                 * belong to. */
                case PARSED_ERROR:
                    throw unexpected(lexer, token);
                /* Inside an array, taking its elements. */
                case PARSING_ARRAY:
                    switch (token.getType()) {
                        /* The separator between elements. */
                        case COMMA:
                            stateStack.addLast(state);
                            break;
                        /* An element. */
                        case DATUM:
                            array(valueStack).add(token.getValue());
                            stateStack.addLast(state);
                            break;
                        /* An object as an element. */
                        case LEFT_BRACE:
                            JsonObject object = new JsonObject();
                            array(valueStack).add(object);
                            valueStack.addLast(object);
                            stateStack.addLast(state);
                            stateStack.addLast(States.PARSING_OBJECT);
                            break;
                        /* A nested array. */
                        case LEFT_SQUARE:
                            JsonArray nested = new JsonArray();
                            array(valueStack).add(nested);
                            valueStack.addLast(nested);
                            stateStack.addLast(state);
                            stateStack.addLast(States.PARSING_ARRAY);
                            break;
                        /* The array's closing bracket. */
                        case RIGHT_SQUARE:
                            if (valueStack.size() > rootValues) {
                                valueStack.removeLast();
                            } else {
                                stateStack.addLast(States.DONE);
                            }
                            break;
                        /* A colon, a closing brace, or END inside an array. */
                        default:
                            throw unexpected(lexer, token);
                    }
                    break;
                /* Inside an object, taking its keys. */
                case PARSING_OBJECT:
                    switch (token.getType()) {
                        /* The separator between members. */
                        case COMMA:
                            stateStack.addLast(state);
                            break;
                        /* A key. JSON keys are always strings, and the token has
                         * to be one. */
                        case DATUM:
                            if (!(token.getValue() instanceof String)) {
                                throw unexpected(lexer, token);
                            }
                            valueStack.addLast(token.getValue());
                            stateStack.addLast(state);
                            stateStack.addLast(States.PARSING_ENTRY);
                            break;
                        /* The object's closing brace. */
                        case RIGHT_BRACE:
                            if (valueStack.size() > rootValues) {
                                valueStack.removeLast();
                            } else {
                                stateStack.addLast(States.DONE);
                            }
                            break;
                        /* A value, a colon, or END where a key belongs. */
                        default:
                            throw unexpected(lexer, token);
                    }
                    break;
                /* Inside an object, taking the value that follows a key. */
                case PARSING_ENTRY:
                    switch (token.getType()) {
                        /* The separator between a key and its value. */
                        case COLON:
                            stateStack.addLast(state);
                            break;
                        /* The value. The key was pushed when it was read, so
                         * take it off before looking for the object below it. */
                        case DATUM:
                            String key = popKey(valueStack);
                            object(valueStack).put(key, token.getValue());
                            break;
                        /* An object as the value. */
                        case LEFT_BRACE:
                            String objKey = popKey(valueStack);
                            JsonObject member = new JsonObject();
                            object(valueStack).put(objKey, member);
                            valueStack.addLast(member);
                            stateStack.addLast(States.PARSING_OBJECT);
                            break;
                        /* An array as the value. */
                        case LEFT_SQUARE:
                            String arrKey = popKey(valueStack);
                            JsonArray nestedMember = new JsonArray();
                            object(valueStack).put(arrKey, nestedMember);
                            valueStack.addLast(nestedMember);
                            stateStack.addLast(States.PARSING_ARRAY);
                            break;
                        /* A comma, a closing brace, or END where a value belongs. */
                        default:
                            throw unexpected(lexer, token);
                    }
                    break;
                default:
                    break;
            }
            /* Keep reading until the outermost value is complete and the input
             * is exhausted. */
        } while (!(state == States.DONE && token.getType() == Yytoken.Types.END));
        return new JsonArray(valueStack);
    }

    /**
     * <p>The array at the top of the value stack, the one a new element goes
     * into.
     *
     * @param valueStack the open values, innermost last
     * @return the innermost open array
     */
    private static JsonArray array(final LinkedList<Object> valueStack) {
        return (JsonArray) valueStack.getLast();
    }

    /**
     * <p>The object at the top of the value stack, the one a new member goes
     * into.
     *
     * @param valueStack the open values, innermost last
     * @return the innermost open object
     */
    private static JsonObject object(final LinkedList<Object> valueStack) {
        return (JsonObject) valueStack.getLast();
    }

    /**
     * <p>Takes the key a pending member was waiting for off the value stack.
     *
     * @param valueStack the open values, the key last
     * @return the key the next value belongs to
     */
    private static String popKey(final LinkedList<Object> valueStack) {
        return (String) valueStack.removeLast();
    }

    /**
     * <p>Reports a token the grammar allows but the caller's flags forbid.
     *
     * @param lexer the scanner, for the position of the token
     * @param token the token that was not accepted
     * @return the exception to throw, carrying the token
     */
    private static DeserializationException disallowed(final Yylex lexer, final Yytoken token) {
        return new DeserializationException(lexer.getPosition(),
                DeserializationException.Problems.DISALLOWED_TOKEN, token);
    }

    /**
     * <p>Reports a token the grammar does not allow where it appeared.
     *
     * @param lexer the scanner, for the position of the token
     * @param token the token that was out of place
     * @return the exception to throw, carrying the token
     */
    private static DeserializationException unexpected(final Yylex lexer, final Yytoken token) {
        return new DeserializationException(lexer.getPosition(),
                DeserializationException.Problems.UNEXPECTED_TOKEN, token);
    }

    /**
     * <p>Reads one JSON value from a string.
     *
     * @param deserializable the text to parse
     * @return a {@link JsonObject}, {@link JsonArray}, String, Number, Boolean
     *         or null matching the document, or null for a null argument
     * @throws DeserializationException if the text is not well-formed JSON
     * @see Jsoner#deserialize(Reader)
     */
    public static Object deserialize(final String deserializable) throws DeserializationException {
        Object returnable;
        StringReader readableDeserializable = null;
        try {
            readableDeserializable = new StringReader(deserializable);
            returnable = Jsoner.deserialize(readableDeserializable);
        } catch (final NullPointerException caught) {
            /* A null argument reaches StringReader's constructor, and a null
             * document is best reported as a null value. */
            returnable = null;
        } finally {
            if (readableDeserializable != null) {
                readableDeserializable.close();
            }
        }
        return returnable;
    }

    /**
     * <p>Reads one JSON object from a string, for a caller that would rather
     * have a default than an exception when the document is missing or malformed.
     *
     * @param deserializable the text to parse
     * @param defaultValue what to return when the text is not a JSON object
     * @return the object the text holds, or defaultValue
     * @see Jsoner#deserialize(Reader)
     */
    public static JsonObject deserialize(final String deserializable, final JsonObject defaultValue) {
        StringReader readable = null;
        JsonObject returnable;
        try {
            readable = new StringReader(deserializable);
            returnable = (JsonObject) Jsoner.deserialize(readable, EnumSet.of(DeserializationOptions.ALLOW_JSON_OBJECTS)).get(0);
        } catch (NullPointerException | DeserializationException caught) {
            returnable = defaultValue;
        } finally {
            if (readable != null) {
                readable.close();
            }
        }
        return returnable;
    }

    /**
     * <p>Escapes the characters that would otherwise change how a string reads
     * as JSON: quotes, backslashes, the recognised escapes, and every control
     * character, which becomes a backslash-u escape sequence.
     *
     * @param escapable the text as it should read, unescaped
     * @return the text as it must appear between the quotes of a JSON string
     */
    @SuppressWarnings("ComparisonOutOfRange")
    public static String escape(final String escapable) {
        final StringBuilder builder = new StringBuilder();
        final int characters = escapable.length();
        for (int i = 0; i < characters; i++) {
            final char character = escapable.charAt(i);
            switch (character) {
                case '"': builder.append("\\\"");
                    break;
                case '\\': builder.append("\\\\");
                    break;
                case '\b': builder.append("\\b");
                    break;
                case '\f': builder.append("\\f");
                    break;
                case '\n': builder.append("\\n");
                    break;
                case '\r': builder.append("\\r");
                    break;
                case '\t': builder.append("\\t");
                    break;
                case '/': builder.append("\\/");
                    break;
                default: /* The many characters that get replaced are benign to software but could be mistaken by people
                     * reading it for a JSON relevant character. */
                    if (((character >= '\u0000') && (character <= '\u001F')) || ((character >= '\u007F') && (character <= '\u009F')) || ((character >= '\u2000') && (character <= '\u20FF'))) {
                        final String characterHexCode = Integer.toHexString(character);
                        builder.append("\\u");
                        for (int k = 0; k < (4 - characterHexCode.length()); k++) {
                            builder.append("0");
                        }
                        builder.append(characterHexCode.toUpperCase());
                    } else {
                        /* Character didn't need escaping. */
                        builder.append(character);
                    }
            }
        }
        return builder.toString();
    }

    /**
     * <p>Reads the next token, turning the lexer's end of input into an END
     * token so the parser has one value to test for.
     *
     * @param lexer the scanner reading the document
     * @return the next token, never null
     * @throws DeserializationException if the reader fails or the input matches
     *                                  no rule, with the position and the
     *                                  offending text
     */
    private static Yytoken lexNextToken(final Yylex lexer) throws DeserializationException {
        Yytoken returnable;
        /* Parse through the next token. */
        try {
            returnable = lexer.yylex();
        } catch (final IOException caught) {
            throw new DeserializationException(-1, DeserializationException.Problems.UNEXPECTED_EXCEPTION, caught);
        }
        if (returnable == null) {
            /* If there isn't another token, it must be the end. */
            returnable = new Yytoken(Yytoken.Types.END, null);
        }
        return returnable;
    }

    /**
     * <p>Tells the parser which construct it is inside.
     *
     * @param stateStack the open constructs, innermost last
     * @return the state to handle the next token in, or PARSED_ERROR when the
     *         stack is empty and the token has no place in the document
     */
    private static States popNextState(final LinkedList<States> stateStack) {
        if (stateStack.size() > 0) {
            return stateStack.removeLast();
        } else {
            return States.PARSED_ERROR;
        }
    }

    /**
     * <p>Writes one value as JSON text, in one string.
     *
     * @param jsonSerializable the value to write
     * @return the JSON text, never null
     * @throws IllegalArgumentException if the value has no JSON representation
     * @see Jsoner#serialize(Object, Writer)
     */
    public static String serialize(final Object jsonSerializable) {
        final StringWriter writableDestination = new StringWriter();
        try {
            Jsoner.serialize(jsonSerializable, writableDestination);
        } catch (final IOException caught) {
            /* StringWriter does not throw. */
        }
        return writableDestination.toString();
    }

    /**
     * <p>Writes one value as JSON text. Numbers, booleans, strings, null,
     * {@link JsonObject}, {@link JsonArray}, and any Map, Collection, array or
     * primitive array are JSON; a Double or Float that is infinite or NaN is
     * written as null because JSON has no way to say it.
     *
     * @param jsonSerializable the value to write
     * @param writableDestination where the JSON text is sent
     * @throws IOException if the writer fails part-way through the value
     * @throws IllegalArgumentException if the value has no JSON representation,
     *                                  naming its class and value so the caller
     *                                  can find what to convert
     */
    public static void serialize(final Object jsonSerializable, final Writer writableDestination) throws IOException {
        if (jsonSerializable == null) {
            /* JSON spells a missing value as the word null. */
            writableDestination.write("null");
        } else if (jsonSerializable instanceof String) {
            /* Make sure the string is properly escaped. */
            writableDestination.write('"');
            writableDestination.write(Jsoner.escape((String) jsonSerializable));
            writableDestination.write('"');
        } else if (jsonSerializable instanceof Character) {
            /* A bare character has no JSON form of its own; write it as the
             * single character of text it is, unquoted. */
            writableDestination.write(Jsoner.escape(jsonSerializable.toString()));
        } else if (jsonSerializable instanceof Double) {
            if (((Double) jsonSerializable).isInfinite() || ((Double) jsonSerializable).isNaN()) {
                /* Infinite and not a number are not supported by the JSON specification, so null is used instead. */
                writableDestination.write("null");
            } else {
                writableDestination.write(jsonSerializable.toString());
            }
        } else if (jsonSerializable instanceof Float) {
            if (((Float) jsonSerializable).isInfinite() || ((Float) jsonSerializable).isNaN()) {
                /* Infinite and not a number are not supported by the JSON specification, so null is used instead. */
                writableDestination.write("null");
            } else {
                writableDestination.write(jsonSerializable.toString());
            }
        } else if (jsonSerializable instanceof Number) {
            writableDestination.write(jsonSerializable.toString());
        } else if (jsonSerializable instanceof Boolean) {
            writableDestination.write(jsonSerializable.toString());
        } else if (jsonSerializable instanceof Map) {
            /* Writes the map in JSON object format. */
            boolean isFirstEntry = true;
            @SuppressWarnings("rawtypes")
            final Iterator entries = ((Map) jsonSerializable).entrySet().iterator();
            writableDestination.write('{');
            while (entries.hasNext()) {
                if (isFirstEntry) {
                    isFirstEntry = false;
                } else {
                    writableDestination.write(',');
                }
                @SuppressWarnings("rawtypes")
                final Map.Entry entry = (Map.Entry) entries.next();
                Jsoner.serialize(entry.getKey(), writableDestination);
                writableDestination.write(':');
                Jsoner.serialize(entry.getValue(), writableDestination);
            }
            writableDestination.write('}');
        } else if (jsonSerializable instanceof Collection) {
            /* Writes the collection in JSON array format. */
            boolean isFirstElement = true;
            @SuppressWarnings("rawtypes")
            final Iterator elements = ((Collection) jsonSerializable).iterator();
            writableDestination.write('[');
            while (elements.hasNext()) {
                if (isFirstElement) {
                    isFirstElement = false;
                } else {
                    writableDestination.write(',');
                }
                Jsoner.serialize(elements.next(), writableDestination);
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof byte[]) {
            /* Writes the array in JSON array format. */
            final byte[] writableArray = (byte[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof short[]) {
            /* Writes the array in JSON array format. */
            final short[] writableArray = (short[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof int[]) {
            /* Writes the array in JSON array format. */
            final int[] writableArray = (int[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof long[]) {
            /* Writes the array in JSON array format. */
            final long[] writableArray = (long[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof float[]) {
            /* Writes the array in JSON array format. */
            final float[] writableArray = (float[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof double[]) {
            /* Writes the array in JSON array format. */
            final double[] writableArray = (double[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof boolean[]) {
            /* Writes the array in JSON array format. */
            final boolean[] writableArray = (boolean[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(',');
                }
            }
            writableDestination.write(']');
        } else if (jsonSerializable instanceof char[]) {
            /* Writes the array in JSON array format. */
            final char[] writableArray = (char[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write("[\"");
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write("\",\"");
                }
            }
            writableDestination.write("\"]");
        } else if (jsonSerializable instanceof Object[]) {
            /* Writes the array in JSON array format. */
            final Object[] writableArray = (Object[]) jsonSerializable;
            final int numberOfElements = writableArray.length;
            writableDestination.write('[');
            for (int i = 0; i < numberOfElements; i++) {
                if (i == (numberOfElements - 1)) {
                    Jsoner.serialize(writableArray[i], writableDestination);
                } else {
                    Jsoner.serialize(writableArray[i], writableDestination);
                    writableDestination.write(",");
                }
            }
            writableDestination.write(']');
        } else {
            /* Nothing here can write the value as JSON. */
            throw new IllegalArgumentException("Encountered a: " + jsonSerializable.getClass().getName() +
                    " as: " + jsonSerializable.toString() +
                    "  that isn't JSON serializable.\n  Try:\n" +
                    "    1) Convert it to a boolean, null, number, String, JsonObject or JsonArray value before serializing it.\n" +
                    "    2) If you cannot edit the source of the object, wrap it in a class that produces one of those.");
        }
    }
}

