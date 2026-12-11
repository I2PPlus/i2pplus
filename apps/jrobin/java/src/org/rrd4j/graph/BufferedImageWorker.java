package org.rrd4j.graph;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.spi.ImageWriterSpi;
import javax.imageio.stream.ImageOutputStream;

/**
 * <p>
 * Image worker implementation that creates buffered images for RRD graphs. Provides functionality
 * to create, manipulate, and save graph images in various formats.
 */
class BufferedImageWorker extends ImageWorker {

    /**
     * <p>Builder class for creating BufferedImageWorker instances with configurable parameters.
     * Supports fluent API for setting image properties, writer, and output format.
     *
     * <p>Use {@link BufferedImageWorker#getBuilder} to create a new builder instance.</p>
     */
    static class Builder {
        /** <p>Image width set in the builder. */
        private int width = 1;
        /** <p>Image height set in the builder. */
        private int height = 1;
        /** <p>Graph definition set in the builder. */
        private RrdGraphDef gdef;
        /** <p>Image writer selected in the builder. */
        private ImageWriter writer;
        /** <p>Image write parameters selected in the builder. */
        private ImageWriteParam imageWriteParam;

        /** <p>Use {@link BufferedImageWorker#getBuilder} to obtain an instance. */
        Builder() {}

        /**
         * <p>Creates the worker from the builder's settings.
         * @return a new BufferedImageWorker
         */
        BufferedImageWorker build() {
            return new BufferedImageWorker(this);
        }

        /**
         * <p>Finds the write parameters for the image format.
         *
         * @return the parameters for the writer in use
         */
        private ImageWriteParam getImageParams() {
            ImageWriteParam iwp = writer.getDefaultWriteParam();
            ImageWriterSpi imgProvider = writer.getOriginatingProvider();
            // If lossy compression, use the quality
            if (!imgProvider.isFormatLossless()) {
                iwp.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                iwp.setCompressionQuality(gdef.imageQuality);
            }

            if (iwp.canWriteProgressive()) {
                iwp.setProgressiveMode(
                        gdef.interlaced
                                ? ImageWriteParam.MODE_DEFAULT
                                : ImageWriteParam.MODE_DISABLED);
            }
            return iwp;
        }

        /**
         * <p>Sets the width of the image.
         *
         * @param width The width in pixels.
         * @return This builder for method chaining.
         */
        public Builder setWidth(int width) {
            this.width = width;
            return this;
        }

        /**
         * <p>Sets the height of the image.
         *
         * @param height The height in pixels.
         * @return This builder for method chaining.
         */
        public Builder setHeight(int height) {
            this.height = height;
            return this;
        }

        /**
         * <p>Sets the graph definition for this worker.
         *
         * @param gdef The RRD graph definition.
         * @return This builder for method chaining.
         */
        public Builder setGdef(RrdGraphDef gdef) {
            this.gdef = gdef;
            if (this.writer == null) {
                this.writer = ImageIO.getImageWritersByFormatName(gdef.imageFormat).next();
            }
            if (this.imageWriteParam == null) {
                this.imageWriteParam = getImageParams();
            }
            return this;
        }

        /**
         * <p>Sets the image writer for encoding the image.
         *
         * @param writer The image writer to use.
         * @return This builder for method chaining.
         */
        public Builder setWriter(ImageWriter writer) {
            this.writer = writer;
            if (this.imageWriteParam == null) {
                this.imageWriteParam = getImageParams();
            }
            return this;
        }

        /**
         * <p>Sets the image write parameters for encoding.
         *
         * @param imageWriteParam The image write parameters.
         * @return This builder for method chaining.
         */
        public Builder setImageWriteParam(ImageWriteParam imageWriteParam) {
            this.imageWriteParam = imageWriteParam;
            return this;
        }
    }

    /**
     * <p>Creates a new builder for BufferedImageWorker.
     *
     * @return A new builder instance.
     */
    public static Builder getBuilder() {
        return new Builder();
    }
    /** <p>The image being written out. */
    private BufferedImage img;
    /** <p>Width of the image. */
    private int imgWidth;
    /** <p>Height of the image. */
    private int imgHeight;
    /** <p>Initial affine transform */
    private AffineTransform initialAffineTransform;
    /** <p>Writer that writes the image out. */
    private final ImageWriter writer;
    /** <p>Parameters given to the writer. */
    private final ImageWriteParam iwp;

    /**
     * <p>Builds the worker from its builder.
     *
     * @param builder the builder holding the image and parameters
     */
    private BufferedImageWorker(Builder builder) {
        this.imgHeight = builder.height;
        this.imgWidth = builder.width;
        this.writer = builder.writer;
        this.iwp = builder.imageWriteParam;
        resize(imgWidth, imgHeight);
    }

    /**
     * <p>Not for use, only for tests
     *
     * @param width the width in pixels
     * @param height the height in pixels
     */
    BufferedImageWorker(int width, int height) {
        this.imgHeight = height;
        this.imgWidth = width;
        this.writer = ImageIO.getImageWritersByFormatName("png").next();
        this.iwp = writer.getDefaultWriteParam();
        resize(imgWidth, imgHeight);
    }

    /**
     * <p>Resizes the worker to the specified dimensions.
     *
     * @param width The new width in pixels.
     * @param height The new height in pixels.
     */
    void resize(int width, int height) {
        imgWidth = width;
        imgHeight = height;
        img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);

        Graphics2D g2d = img.createGraphics();
        setG2d(g2d);
        initialAffineTransform = g2d.getTransform();

        setAntiAliasing(false);
        setTextAntiAliasing(false);

        g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
    }
    /**
     * <p>Reset the allocator state
     */

    protected void reset(Graphics2D g2d) {
        g2d.setTransform(initialAffineTransform);
        g2d.setClip(0, 0, imgWidth, imgHeight);
    }

    /**
     * <p>Creates and writes the image to the specified output stream.
     *
     * @param stream The output stream to write the image to.
     * @throws java.io.IOException If an I/O error occurs during writing.
     */
    void makeImage(OutputStream stream) throws IOException {
        BufferedImage outputImage = img;

        ImageWriterSpi imgProvider = writer.getOriginatingProvider();

        img.coerceData(false);

        // Some format can't manage 16M colors images
        // JPEG don't like transparency
        if (!imgProvider.canEncodeImage(outputImage)
                || "image/jpeg".equalsIgnoreCase(imgProvider.getMIMETypes()[0])) {
            int w = img.getWidth();
            int h = img.getHeight();
            outputImage = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            outputImage.getGraphics().drawImage(img, 0, 0, w, h, null);
            if (!imgProvider.canEncodeImage(outputImage)) {
                throw new IllegalArgumentException("Invalid image type");
            }
        }

        if (!imgProvider.canEncodeImage(outputImage)) {
            throw new IllegalArgumentException("Invalid image type");
        }

        try (ImageOutputStream imageStream = ImageIO.createImageOutputStream(stream)) {
            writer.setOutput(imageStream);
            writer.write(null, new IIOImage(outputImage, null, null), iwp);
            imageStream.flush();
        } catch (IOException e) {
            writer.abort();
            throw e;
        } finally {
            writer.dispose();
        }
    }
}
