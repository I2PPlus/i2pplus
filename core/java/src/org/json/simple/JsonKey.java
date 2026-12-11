package org.json.simple;

/**
 * <p>Should be implemented by Enums so that keys are easily maintained.
  */
public interface JsonKey {
/**
 * <p>The json-simple library uses a String for its keys.
 * @return a String representing the JsonKey. */
    public String getKey();

/**
 * <p>A reasonable value for the key; such as a valid default, error value, or null.
 * @return an Object representing a reasonable general case value for the key. */
    public Object getValue();
}
