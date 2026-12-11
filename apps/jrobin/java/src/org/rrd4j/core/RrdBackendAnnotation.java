package org.rrd4j.core;

import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * <p>Description of a {@link RrdBackendFactory}
 *
 */
@Documented
@Retention(RUNTIME)
@Target(TYPE)
public @interface RrdBackendAnnotation {
    /** <p>Default caching allowed flag. */
    boolean DEFAULT_CACHING_ALLOWED = true;

    /**
     * <p>Backend name.
     *
     * @return the backend name
     */
    String name();

    /**
     * <p>Whether caching is allowed.
     *
     * @return true if caching is allowed
     */
    boolean cachingAllowed() default DEFAULT_CACHING_ALLOWED;

    /**
     * <p>URI scheme.
     *
     * @return the URI scheme
     */
    String scheme() default "";

    /**
     * <p>Whether to validate the RRD header.
     *
     * @return true if header validation is required
     */
    boolean shouldValidateHeader();
}
