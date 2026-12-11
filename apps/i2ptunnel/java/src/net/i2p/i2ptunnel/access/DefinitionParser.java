package net.i2p.i2ptunnel.access;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Utility class for parsing filter definitions.
 *
 * @since 0.9.40
 */
class DefinitionParser {

    /** <p>Prevents instantiating the utility class. */
    private DefinitionParser() {}

    /** <p>The access rule kinds a definition line can name. */
    /**
     * <p>The access rule kinds a definition line can name.
     */
    private static enum Rule {
        /** <p>The built-in default rule. */
        DEFAULT,
        /** <p>The rule using the configured address lists. */
        EXPLICIT,
        /** <p>The rule reading addresses from a file. */
        FILE,
        /** <p>The rule recording the connections it sees. */
        RECORDER,
    }

    /**
     * <p>
     * Processes an array of String objects containing the human-readable definition of
     * the filter.
     * </p>
     * <p>
     * The definition of a filter is a list of Strings.  Each line can represent one of
     * these items:
     * </p>
     * <ul>
     * <li>definition of a default threshold to apply to any remote destinations not
     *   listed in this file or any of the referenced files</li>
     * <li>definition of a threshold to apply to a specific remote destination</li>
     * <li>definition of a threshold to apply to remote destinations listed in a file</li>
     * <li>definition of a threshold that if breached will cause the offending remote
     *   destination to be recorded in a specified file</li>
     * </ul>
     * <p>
     * The order of the definitions matters.  The first threshold for a given destination
     * (whether explicit or listed in a file) overrides any future thresholds for the
     * same destination, whether explicit or listed in a file.
     * </p>
     * <p>
     * Thresholds:
     * </p>
     * <p>
     * A threshold is defined by the number of connection attempts a remote destination is
     * permitted to perform over a specified number of seconds before a "breach" occurs.
     * For example the following threshold definition "15/5" means that the same remote
     * destination is allowed to make 14 connection attempts over a 5 second period,  If
     * it makes one more attempt within the same period, the threshold will be breached.
     * </p>
     * <p>
     * The threshold format can be one of the following:
     * </p>
     * <ul>
     * <li>Numeric definition of number of connections over number seconds - &amp;quot;15/5&amp;quot;,
     *   &amp;quot;30/60&amp;quot;, and so on.  Note that if the number of connections is 1 (as for
     *   example in &amp;quot;1/1&amp;quot;) first connection attempt will result in a breach.</li>
     * <li>The word &amp;quot;allow&amp;quot;.  This threshold is never breached, i.e. infinite number of
     *   connection attempts is permitted.</li>
     * <li>The word &amp;quot;deny&amp;quot;.  This threshold is always breached, i.e. no connection attempts
     *   will be allowed.</li>
     * </ul>
     * <p>
     * The default threshold applies to any remote destinations that are not explicitly
     * listed in the definition or in any of the referenced files.  To set a default
     * threshold use the keyword "default".  The following are examples of default thresholds:
     * <pre>
     * 15/5 default
     * allow default
     * deny default
     * </pre>
     * <p>
     * Explicit thresholds are applied to a remote destination listed in the definition itself.
     * Examples:
     * <pre>
     * 15/5 explicit asdfasdfasdf.b32.i2p
     * allow explicit fdsafdsafdsa.b32.i2p
     * deny explicit qwerqwerqwer.b32.i2p
     * </pre>
     * <p>
     * For convenience it is possible to maintain a list of destinations in a file and define
     * a threshold for all of them in bulk.  Examples:
     * <pre>
     * 15/5 file /path/throttled_destinations.txt
     * deny file /path/forbidden_destinations.txt
     * allow file /path/unlimited_destinations.txt
     * </pre>
     * <p>
     * Recorders keep track of connection attempts made by a remote destination, and if that
     * breaches a certain threshold, that destination gets recorded in a given file.  Examples:
     * <pre>
     * 30/5 record /path/aggressive.txt
     * 60/5 record /path/very_aggressive.txt
     * </pre>
     * <p>
     * It is possible to use a recorder to record aggressive destinations to a given file,
     * and then use that same file to throttle them.  For example, the following snippet will
     * define a filter that initially allows all connection attempts, but if any single
     * destination exceeds 30 attempts per 5 seconds it gets throttled down to 15 attempts per
     * 5 seconds:
     * </p>
     * <pre>
     * # by default there are no limits
     * allow default
     * # but record overly aggressive destinations
     * 30/5 record /path/throttled.txt
     * # and any that end up in that file will get throttled in the future
     * 15/5 file /path/throttled.txt
     * </pre>
     * <p>
     * It is possible to use a recorder in one tunnel that writes to a file that throttles
     * another tunnel.  It is possible to reuse the same file with destinations in multiple
     * tunnels.  And of course, it is possible to edit these files by hand.
     * </p>
     * <p>
     * Here is an example filter definition that applies some throttling by default, no throttling
     * for destinations in the file "friends.txt", forbids any connections from destinations
     * in the file "enemies.txt" and records any aggressive behavior in a file called
     * "suspicious.txt":
     * </p>
     * <pre>
     * 15/5 default
     * allow file /path/friends.txt
     * deny file /path/enemies.txt
     * 60/5 record /path/suspicious.txt
     * </pre>
     *
     * @param definition the string array defining the filter
     * @return a FilterDefinition POJO representation for internal use
     * @throws InvalidDefinitionException if the definition is malformed
     */
    static FilterDefinition parse(String []definition) throws InvalidDefinitionException {
        return parse(definition, null);
    }

    /**
     * <p>Parses a definition and resolves the files it names the way the router reads
     * them: a name with no path data in it is a file in the filter directory under
     * the log directory, so <code>60/5 record suspicious.txt</code> records to
     * <code>logs/filter/suspicious.txt</code>. A name with path data in it is used
     * as given.
     *
     * @param definition the string array defining the filter
     * @param ctx the context whose filter directory supplies the location of a bare
     *            name, or null to use every name as written
     * @return a FilterDefinition POJO representation for internal use
     * @throws InvalidDefinitionException if the definition is malformed
     * @since 0.9.72+
     */
    static FilterDefinition parse(String []definition, I2PAppContext ctx) throws InvalidDefinitionException {

        DefinitionBuilder builder = new DefinitionBuilder();

        // Counted from 1 so a complaint about a bad rule names the line the
        // operator has to go look at, blank and comment lines included.
        for (int lineNo = 1; lineNo <= definition.length; lineNo++) {
            String line = definition[lineNo - 1].trim();
            if (line.isEmpty() || line.startsWith("#"))
                continue;
            try {
                parseLine(line, builder, ctx);
            } catch (InvalidDefinitionException bad) {
                throw new InvalidDefinitionException("Line " + lineNo + ": " + bad.getMessage(), bad);
            }
        }

        return builder.build();
    }

    /**
     * <p>Parses one non-blank, non-comment definition line and adds what it declares
     * to the definition being built. The threshold and rule keywords are
     * case-insensitive, folded with {@link Locale#US} so a Turkish-locale JVM does
     * not turn a dotted I into a dotless one and stop recognising FILE or RECORD.
     *
     * @param line the line to parse, already trimmed and non-empty
     * @param builder the definition being accumulated
     * @param ctx the context whose filter directory resolves a bare file name, or
     *            null to use each name as written
     * @throws InvalidDefinitionException if the line is not a rule this parser knows
     * @since 0.9.72+
     */
    private static void parseLine(String line, DefinitionBuilder builder,
                                  I2PAppContext ctx) throws InvalidDefinitionException {

        // A run of spaces or a tab is one separator: splitting on a single
        // whitespace character turned "15/5  default" into an empty field where
        // the rule word belongs. The keywords are folded for the lookups only,
        // so the line keeps the case it was written with.
        String [] split = DataHelper.split(line,"[ \t]+");
        if (split.length < 2)
            throw new InvalidDefinitionException("invalid definition " + line);
        Threshold threshold = parseThreshold(split[0].toLowerCase(Locale.US));
        Rule rule = parseRule(split[1].toLowerCase(Locale.US));

        File file;
        switch(rule) {
        case DEFAULT:
            builder.setDefaultThreshold(threshold);
            break;
        case EXPLICIT:
            if (split.length < 3)
                throw new InvalidDefinitionException("invalid definition " + line);
            builder.addElement(new ExplicitFilterDefinitionElement(split[2], threshold));
            break;
        case FILE:
            file = parseFileName(line, ctx);
            builder.addElement(new FileFilterDefinitionElement(file, threshold));
            break;
        case RECORDER:
            file = parseFileName(line, ctx);
            builder.addRecorder(new Recorder(file, threshold));
        }
    }

    /**
     * <p>Parses the threshold word of a definition line.
     *
     * @param s the word to parse
     * @return the threshold found
     * @throws InvalidDefinitionException if the word is not a threshold
     */
    private static Threshold parseThreshold(String s) throws InvalidDefinitionException {
        if ("allow".equals(s))
            return Threshold.ALLOW;
        if ("deny".equals(s))
            return Threshold.DENY;

        String [] split = DataHelper.split(s,"/");
        if (split.length != 2)
            throw new InvalidDefinitionException("Invalid threshold " + s);

        try {
            int connections = Integer.parseInt(split[0]);
            int seconds = Integer.parseInt(split[1]);
            if (connections < 0)
                throw new InvalidDefinitionException("Number of connections cannot be negative " + s);
            if (seconds < 1)
                throw new InvalidDefinitionException("Number of seconds must be at least 1 " + s);
            return new Threshold(connections, seconds);
        } catch (NumberFormatException bad) {
            throw new InvalidDefinitionException("Invalid threshold", bad);
        }
    }

    /**
     * <p>Parses the rule word of a definition line.
     *
     * @param s the word to parse
     * @return the rule found
     * @throws InvalidDefinitionException if the word is not a rule
     */
    private static Rule parseRule(String s) throws InvalidDefinitionException {
        if ("default".equals(s))
            return Rule.DEFAULT;
        if ("explicit".equals(s))
            return Rule.EXPLICIT;
        if ("file".equals(s))
            return Rule.FILE;
        if ("record".equals(s))
            return Rule.RECORDER;

        throw new InvalidDefinitionException("Unknown rule "+s);
    }

    /**
     * <p>Parses the file name of a definition line, which is everything after the
     * threshold and rule words and is taken verbatim so a path may contain spaces.
     * <p>
     * The two leading words are skipped by position rather than searched for in
     * the line: searching for the rule word broke as soon as the line was written
     * with the rule word in another case, since the keyword is folded for the
     * lookup and the line is not.
     *
     * @param line the definition line, already trimmed and non-empty
     * @param ctx the context whose filter directory resolves a name with no path
     *            data in it, or null to use the name as written
     * @return the file named
     * @throws InvalidDefinitionException if the line names no file
     * @since 0.9.72+
     */
    private static File parseFileName(String line, I2PAppContext ctx) throws InvalidDefinitionException {
        int i = 0;
        int len = line.length();
        // Step over the threshold word and the rule word, then the path is the
        // rest of the line.
        for (int field = 0; field < 2; field++) {
            while (i < len && isSeparator(line.charAt(i)))
                i++;
            if (i == len)
                throw new InvalidDefinitionException("invalid definition " + line);
            while (i < len && !isSeparator(line.charAt(i)))
                i++;
        }
        while (i < len && isSeparator(line.charAt(i)))
            i++;
        if (i == len)
            throw new InvalidDefinitionException("invalid definition " + line);
        String name = line.substring(i).trim();
        return ctx != null ? ctx.filterFile(name) : new File(name);
    }

    /**
     * <p>Whether a character separates the fields of a definition line, matching the
     * pattern the line is split on.
     *
     * @param c the character to test
     * @return true if the character is a space or a tab
     */
    private static boolean isSeparator(char c) {
        return c == ' ' || c == '\t';
    }


    /** <p>Accumulates the parts of one definition. */
    private static class DefinitionBuilder {
        /** <p>Accumulates one access definition while parsing. */
        private DefinitionBuilder() {}
        /** <p>The default threshold of the definition. */
        private Threshold threshold;
        /** <p>The filter elements of the definition. */
        private List<FilterDefinitionElement> elements = new ArrayList<>();
        /** <p>The recorders of the definition. */
        private List<Recorder> recorders = new ArrayList<>();

        /**
         * <p>Sets the default threshold, once only.
         *
         * @param threshold the threshold to set
         * @throws InvalidDefinitionException if a threshold was already set
         */
        void setDefaultThreshold(Threshold threshold) throws InvalidDefinitionException {
            if (this.threshold != null)
                throw new InvalidDefinitionException("default already set!");
            this.threshold = threshold;
        }

        /**
         * <p>Adds one filter element.
         *
         * @param element the element to add
         */
        void addElement(FilterDefinitionElement element) {
            elements.add(element);
        }

        /**
         * <p>Adds one recorder.
         *
         * @param recorder the recorder to add
         */
        void addRecorder(Recorder recorder) {
            recorders.add(recorder);
        }

        /**
         * <p>Builds the definition from the parts added.
         *
         * @return the definition built
         */
        FilterDefinition build() {
            if (threshold == null)
                threshold = Threshold.ALLOW;

            FilterDefinitionElement [] elArray = new FilterDefinitionElement[elements.size()];
            elArray = elements.toArray(elArray);

            Recorder [] rArray = new Recorder[recorders.size()];
            rArray = recorders.toArray(rArray);

            return new FilterDefinition(threshold, elArray, rArray);
        }
    }
}
