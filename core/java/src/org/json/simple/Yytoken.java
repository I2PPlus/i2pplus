/* Copyright 2016 Clifton Labs
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License. */
package org.json.simple;

/** <p>Represents structural entities in JSON.
 * @since 2.0.0 */
class Yytoken {
    /** <p>Represents the different kinds of tokens. */
    enum Types {
        /** <p>Tokens of this type will always have a value of ":" */
        COLON,
        /** <p>Tokens of this type will always have a value of "," */
        COMMA,
        /** <p>Tokens of this type will always have a value that is a boolean, null, number, or string. */
        DATUM,
        /** <p>Tokens of this type will always have a value of "" */
        END,
        /** <p>Tokens of this type will always have a value of "{" */
        LEFT_BRACE,
        /** <p>Tokens of this type will always have a value of "[" */
        LEFT_SQUARE,
        /** <p>Tokens of this type will always have a value of "}" */
        RIGHT_BRACE,
        /** <p>Tokens of this type will always have a value of "]" */
        RIGHT_SQUARE;
    }

    /**
     * <p>Kind of token: an object or array delimiter, a separator,
     * or a value
     */
    private final Types type;
    /** <p>The value carried by a value token. */
    private final Object value;

        /**
         * <p>Types.DATUM.
         * @see Types
         *
         * @param type represents the kind of token the instantiated token will be.
         * @param value represents the value the token is associated with, will be ignored unless type is equal to
         */
    Yytoken(final Types type, final Object value) {
        /* Sanity check. Make sure the value is ignored for the proper value unless it is a datum token. */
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
     * <p>The kind of token this is, as parsed from the JSON stream.
     *
     * @see Types
     *
     * @return which of the Types the token is.
     */
    Types getType() {
        return this.type;
    }

    /**
     * <p>The payload this token carries; only DATUM tokens have a meaningful value.
     *
     * @see Types
     *
     * @return what the token is.
     */
    Object getValue() {
        return this.value;
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder();
        sb.append(this.type.toString()).append("(").append(this.value).append(")");
        return sb.toString();
    }
}
