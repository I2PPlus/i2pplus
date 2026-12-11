package net.i2p.util;

import java.io.File;
import java.io.FileFilter;
import java.util.Locale;

/**
 * <p>A FileFilter that accepts regular files
 * with a suffix and optionally a prefix, case-insensitive.
 *
 * @since 0.9.34
 */
public class FileSuffixFilter implements FileFilter {

    /** <p>The name must start with this, or null. */
    private final String begin;
    /** <p>The name must end with this, or null. */
    private final String end;

    /**
     * <p>A filter that accepts regular files that
     * end with suffix, case-insensitive.
     *
     * @param suffix the ending filename suffix to require, matched case-insensitively
     */
    public FileSuffixFilter(String suffix) {
        begin = null;
        end = suffix.toLowerCase(Locale.US);
    }

    /**
     * <p>A filter that accepts regular files that
     * start with prefix and
     * end with suffix, case-insensitive.
     *
     * @param prefix the starting filename prefix to require, matched case-insensitively
     * @param suffix the ending filename suffix to require, matched case-insensitively
     */
    public FileSuffixFilter(String prefix, String suffix) {
        begin = prefix.toLowerCase(Locale.US);
        end = suffix.toLowerCase(Locale.US);
    }

    @Override
    public boolean accept(File file) {
        String name = file.getName().toLowerCase(Locale.US);
        return name.endsWith(end) && (begin == null || name.startsWith(begin)) && file.isFile();
    }
}
