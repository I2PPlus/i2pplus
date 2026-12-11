package com.docuverse.identicon;

/**
 * <p>A cache of rendered identicon images, supplied reflectively by the imagegen
 * servlets via their {@code cache} init-param; implementations need a public
 * no-arg constructor.
 */

public interface IdenticonCache {
	/**
	 * <p>Retrieves cached image data for the given key.
	 *
	 * @param key the cache key
	 * @return the image data, or null if not cached
	 */
	public byte[] get(String key);

	/**
	 * <p>Adds image data to the cache.
	 *
	 * @param key the cache key
	 * @param imageData the image data to cache
	 */
	public void add(String key, byte[] imageData);

	/**
	 * <p>Removes cached image data for the given key.
	 *
	 * @param key the cache key
	 */
	public void remove(String key);

	/**
	 * <p>Removes all entries from the cache.
	 */
	public void removeAll();
}
