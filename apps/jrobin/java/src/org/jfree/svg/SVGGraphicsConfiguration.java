package org.jfree.svg;

import java.awt.AWTException;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.ImageCapabilities;
import java.awt.Rectangle;
import java.awt.Transparency;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.DirectColorModel;
import java.awt.image.VolatileImage;
import java.awt.image.WritableRaster;

/** <p>A graphics configuration for the {@link SVGGraphics2D} class. */
public class SVGGraphicsConfiguration extends GraphicsConfiguration {

    /** <p>The device this configuration belongs to. */
    private GraphicsDevice device;

    /** <p>Width of the SVG canvas, in pixels. */
    private final int width;
    /** <p>Height of the SVG canvas, in pixels. */
    private final int height;

    /**
     * <p>Creates a new instance.
     *
     * @param width the width of the bounds.
     * @param height the height of the bounds.
     */
    public SVGGraphicsConfiguration(int width, int height) {
        super();
        this.width = width;
        this.height = height;
    }

    /**
     * <p>Returns the graphics device that this configuration is associated with.
     *
     * @return The graphics device (never {@code null}).
     */
    @Override
    public GraphicsDevice getDevice() {
        if (this.device == null) {
            this.device = new SVGGraphicsDevice("JFreeSVG-GraphicsDevice", this);
        }
        return this.device;
    }

    /**
     * <p>Returns the color model for this configuration.
     *
     * @return The color model.
     */
    @Override
    public ColorModel getColorModel() {
        return getColorModel(Transparency.TRANSLUCENT);
    }

    /**
     * <p>Returns the color model for the specified transparency type, or {@code null}.
     *
     * @param transparency the transparency type.
     * @return A color model (possibly {@code null}).
     */
    @Override
    public ColorModel getColorModel(int transparency) {
        switch (transparency) {
            case Transparency.TRANSLUCENT:
                return ColorModel.getRGBdefault();
            case Transparency.OPAQUE:
                return new DirectColorModel(32, 0x00ff0000, 0x0000ff00, 0x000000ff);
            default:
                return null;
        }
    }

    /**
     * <p>Returns the default transform.
     *
     * @return The default transform.
     */
    @Override
    public AffineTransform getDefaultTransform() {
        return new AffineTransform();
    }

    /**
     * <p>Returns the normalizing transform.
     *
     * @return The normalizing transform.
     */
    @Override
    public AffineTransform getNormalizingTransform() {
        return new AffineTransform();
    }

    /**
     * <p>Returns the bounds for this configuration.
     *
     * @return The width and height configured for this device.
     */
    @Override
    public Rectangle getBounds() {
        return new Rectangle(this.width, this.height);
    }

    /**
     * <p>
     * Creates a compatible image. This override is only here to provide support for Java 6 because
     * from Java 7 onwards the super class has a non-abstract implementation for this method.
     *
     * @param width the width of the device
     * @param height the height of the device
     * @return A compatible image.
     */
    @Override
    public BufferedImage createCompatibleImage(int width, int height) {
        ColorModel model = getColorModel();
        WritableRaster raster = model.createCompatibleWritableRaster(width, height);
        return new BufferedImage(model, raster, model.isAlphaPremultiplied(), null);
    }

    /** <p>Stand-in image the fake device draws into. */
    private BufferedImage img;
    /** <p>The configuration the fake device reports. */
    private GraphicsConfiguration gc;

    /**
     * <p>
     * Returns a volatile image. This method is a workaround for a ClassCastException that occurs on
     * MacOSX when exporting a Swing UI that uses the Nimbus Look and Feel to SVG.
     *
     * @param width the image width.
     * @param height the image height.
     * @param caps the image capabilities.
     * @param transparency the transparency of the device
     * @return The volatile image.
     * @throws AWTException if there is a problem creating the image.
     */
    @Override
    public VolatileImage createCompatibleVolatileImage(
            int width, int height, ImageCapabilities caps, int transparency) throws AWTException {
        if (img == null) {
            img = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            gc = img.createGraphics().getDeviceConfiguration();
        }
        return gc.createCompatibleVolatileImage(width, height, caps, transparency);
    }
}
