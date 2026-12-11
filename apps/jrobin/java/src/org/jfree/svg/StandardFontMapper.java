package org.jfree.svg;

import java.awt.Font;
import java.util.HashMap;
import java.util.Map;
import org.jfree.svg.util.Args;

/**
 * <p>A default implementation of the {@link FontMapper} interface. This implementation will map the
 * Java logical fonts to equivalent SVG generic fonts. You can add your own mappings if you need to.
 *
 * @since 1.5
 */
public class StandardFontMapper implements FontMapper {

    /** <p>Storage for the alternates. */
    private final Map<String, String> alternates;

    /** <p>Creates a new instance with mappings for the Java logical fonts. */
    public StandardFontMapper() {
        this.alternates = new HashMap<>();
        this.alternates.put(Font.DIALOG, "sans-serif");
        this.alternates.put(Font.DIALOG_INPUT, "monospace");
        this.alternates.put(Font.SANS_SERIF, "sans-serif");
        this.alternates.put(Font.SERIF, "serif");
        this.alternates.put(Font.MONOSPACED, "monospace");
    }

    /**
     * <p>Returns the mapped (alternate) font family name.
     *
     * @param family the font family ({@code null} not permitted).
     * @return The alternate font family name (possibly {@code null}).
     */
    public String get(String family) {
        Args.nullNotPermitted(family, "family");
        return this.alternates.get(family);
    }

    /**
     * <p>
     * Adds a font family mapping (if the specified alternate is {@code null} it has the effect of
     * clearing any existing mapping).
     *
     * @param family the font family name ({@code null} not permitted).
     * @param alternate the alternate ({@code null} permitted).
     */
    public void put(String family, String alternate) {
        Args.nullNotPermitted(family, "family");
        this.alternates.put(family, alternate);
    }

    /**
     * <p>
     * Maps the specified font family name to an alternative, or else returns the same family name.
     *
     * @param family the font family name ({@code null} not permitted).
     * @return The same font family name or an alternative (never {@code null}).
     */
    @Override
    public String mapFont(String family) {
        Args.nullNotPermitted(family, "family");
        String alternate = this.alternates.get(family);
        if (alternate != null) {
            return alternate;
        }
        return family;
    }
}
