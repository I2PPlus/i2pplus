package com.maxmind.geoip;

/**
 * <p>Represents a I2P region.
 */

public class Region {
	/**
	 * <p>Every field is left null; the geoip reader fills in whichever of the country
	 * and region codes the record carries.
	 */
	public Region() {}

	/**
	 * <p>Two-letter ISO country code, empty when the address is out of range.
	 */
	public String countryCode;
	/**
	 * <p>Country name looked up alongside the country code.
	 */
	public String countryName;
	/**
	 * <p>Two-letter state or province code, empty outside the US and Canada.
	 */
    /** <p>Region or state code. */
    public String region;
}
