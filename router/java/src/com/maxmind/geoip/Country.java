package com.maxmind.geoip;

/**
 * <p>Represents a country.
 *
 */
public class Country {

    /** <p>Two-letter country code. */
    private String code;
    /** <p>Country name in English. */
    private String name;

    /**
     * <p>Creates a new Country.
     *
     * @param code
     *               the country code.
     * @param name
     *               the country name.
     */
    public Country(String code, String name) {
        this.code = code;
        this.name = name;
    }

    /**
     * <p>Returns the ISO two-letter country code of this country.
     *
     * @return the country code.
     */
    public String getCode() {
        return code;
    }

    /**
     * <p>Returns the name of this country.
     *
     * @return the country name.
     */
    public String getName() {
        return name;
    }
}
