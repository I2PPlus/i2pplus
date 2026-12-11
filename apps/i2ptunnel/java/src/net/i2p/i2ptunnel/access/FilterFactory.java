package net.i2p.i2ptunnel.access;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.StatefulConnectionFilter;

/**
 * <p>Factory for incoming connection filters. Only public class in this package.
 *
 * @since 0.9.40
 */
public class FilterFactory {

    /**
     * <p>Constructor. Filters are always built by the static {@link #createFilter} from a
     * definition file, so an instance carries no state.
     */
    public FilterFactory() {}

    /**
     * <p>Creates an instance of IncomingConnectionFilter based on the definition
     * contained in the given file. A file a definition line names - a list or a
     * recorder - is resolved by {@link I2PAppContext#filterFile(String)}, so a bare
     * name is a file in the filter directory under the log directory.
     *
     * @param context the app context whose service references the created filter consults
     * @param definition file containing the filter definition
     * @return the filter built from the parsed definition, ready to filter connections
     * @throws IOException if the definition file cannot be read
     * @throws InvalidDefinitionException if the file does not parse as a filter definition
     */
    public static StatefulConnectionFilter createFilter(I2PAppContext context,
                                                        File definition)
        throws IOException, InvalidDefinitionException {
        List<String> linesList = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(definition), StandardCharsets.UTF_8))) {
            String line;
            // Kept verbatim, blank and comment lines included, so the line number
            // the parser reports for a bad rule is the one in this file.
            while((line = reader.readLine()) != null) {
                linesList.add(line);
            }
        }

        FilterDefinition parsedDefinition = DefinitionParser.parse(linesList.toArray(new String[0]), context);
        return new AccessFilter(context, parsedDefinition);
    }
}
