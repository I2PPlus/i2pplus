package org.rrd4j.graph;

import java.awt.Graphics;
import java.io.IOException;
import java.util.function.Supplier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.swing.ImageIcon;
import org.rrd4j.data.DataProcessor;

/** <p>Class which actually creates Rrd4j graphs (does the hard work). */
public class RrdGraph implements RrdGraphConstants {
/** <p>The definition describing what this graph plots. */
    final RrdGraphDef gdef;
    /** <p>The dimensions and text layout of the rendered image. */
    final ImageParameters im;
    /** <p>Metadata about the graph, such as its value range and time bounds. */
    private final RrdGraphInfo info;

    /**
     * <p>Creates graph from the corresponding {@link org.rrd4j.graph.RrdGraphDef} object.
     *
     * @param gdef the graph definition to render
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public RrdGraph(RrdGraphDef gdef) throws IOException {
        this(gdef, () -> RrdGraph.generateImageWorker(gdef));
    }

    /**
     * <p>Create graph from a custom image worker
     *
     * @param gdef the graph definition to render
     * @param worker the image worker painting the graph, replacing the default one
     * @throws IOException Thrown in case of I/O error
     */
    public RrdGraph(RrdGraphDef gdef, ImageWorker worker) throws IOException {
        this(gdef, () -> worker);
    }

    /**
     * <p>Creates graph from the corresponding {@link org.rrd4j.graph.RrdGraphDef} object.
     *
     * <p>The graph will be created using customs {@link javax.imageio.ImageWriter} and {@link
     * javax.imageio.ImageWriteParam} given.
     *
     * <p>The ImageWriter type and ImageWriteParam settings have priority other the RrdGraphDef
     * settings.
     *
     * @param gdef the graph definition to render
     * @param writer the ImageWriter that encodes the graph
     * @param param the encoder settings applied by that writer
     * @throws IOException Thrown in case of I/O error
     * @since 3.5
     */
    public RrdGraph(RrdGraphDef gdef, ImageWriter writer, ImageWriteParam param)
            throws IOException {
        this(gdef, () -> RrdGraph.generateImageWorker(gdef, writer, param));
    }

    /**
     * <p>Builds the image for a graph definition.
     *
     * @param gdef the graph definition
     * @param worker supplies the image worker
     * @throws IOException if the image cannot be rendered
     */
    private RrdGraph(RrdGraphDef gdef, Supplier<ImageWorker> worker) throws IOException {
        this.gdef = gdef;
        RrdGraphGenerator generator =
                new RrdGraphGenerator(
                        gdef, worker.get(), new DataProcessor(gdef.startTime, gdef.endTime));
        try {
            generator.createGraph();
        } finally {
            generator.worker.dispose();
        }
        info = generator.info;
        im = generator.im;
        // Recorded before the worker goes away: a client that only wants the numbers
        // (a cursor tooltip, say) should not have to parse the rendered image for them.
        RrdGraphMeta meta = new RrdGraphMeta();
        meta.populate(generator.im, gdef.plotElements);
        info.setMeta(meta);
    }

    /**
     * <p>Creates the worker that renders the graph.
     *
     * @param gdef the graph definition
     * @param writer the image writer to render with
     * @param param the writer parameters, or null
     * @return the worker to render with
     */
    private static ImageWorker generateImageWorker(
            RrdGraphDef gdef, ImageWriter writer, ImageWriteParam param) {
        return BufferedImageWorker.getBuilder()
                .setGdef(gdef)
                .setWriter(writer)
                .setImageWriteParam(param)
                .build();
    }
    /**
     * <p>Generate image worker
     *
     * @param gdef the graph definition the worker renders
     * @return the image worker for the definition
     */
    private static ImageWorker generateImageWorker(RrdGraphDef gdef) {
        return BufferedImageWorker.getBuilder().setGdef(gdef).build();
    }

    /**
     * <p>Returns complete graph information in a single object.
     *
     * @return Graph information (width, height, filename, image bytes, etc...)
     */
    public RrdGraphInfo getRrdGraphInfo() {
        return info;
    }

    /**
     * <p>Renders this graph onto graphing device
     *
     * @param g Graphics to paint the already-rendered image onto
     */
    public void render(Graphics g) {
        byte[] imageData = getRrdGraphInfo().getBytes();
        ImageIcon image = new ImageIcon(imageData);
        image.paintIcon(null, g, 0, 0);
    }
}
