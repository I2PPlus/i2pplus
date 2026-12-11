// ========================================================================
// Copyright 2000-2005 Mort Bay Consulting Pty. Ltd.
// ------------------------------------------------------------------------
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
// ========================================================================

package org.klomp.snark.web;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.ResourceBundle;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.DataHelper;
import net.i2p.util.SystemVersion;

import java.nio.charset.StandardCharsets;
/**
 * <p>
 * Based on MimeTypes from Jetty 6.1.26, heavily simplified and modified to remove all dependencies
 * on Jetty libs.
 *
 * <p>Supports mime types only, not encodings. Does not support a default "*" mapping.
 *
 * <p>This is only for local mappings. Caller should use getServletContext().getMimeType() if this
 * returns null.
 * @since Jetty 7
 */
class MimeTypes {

    /** <p>File extension to content type, loaded from the mime database. */
    private final Map<String, String> _mimeMap;

    /**
     * <p>Create an empty table, pre-loaded with the system MIME map on Unix hosts with
     * at least 100MB of heap; skipped on Windows, macOS and small-heap configurations.
     */
    public MimeTypes() {
        _mimeMap = new ConcurrentHashMap<>();
        if (!(SystemVersion.isWindows()
                || SystemVersion.isMac()
                || SystemVersion.getMaxMemory() < 100 * 1024 * 1024L)) loadSystemMimeTypes();
    }

    /**
     * <p>Load MIME type mappings from a resource file.
     *
     * @param resourcePath the resource path in the classpath, without ".properties" extension
     */
    public void loadMimeMap(String resourcePath) {
        loadMimeMap(_mimeMap, resourcePath);
    }

    /**
     * <p>Tries both webapp and system class loader, since Jetty blocks its classes from the webapp
     * class loader.
     *
     * @param map the map filled with lower-case extension to MIME type mappings
     * @param resourcePath the resource path in the classpath, without the
     *                     ".properties" extension
     */
    private static void loadMimeMap(Map<String, String> map, String resourcePath) {
        try {
            ResourceBundle mime;
            try {
                mime = ResourceBundle.getBundle(resourcePath);
            } catch (MissingResourceException e) {
                mime =
                        ResourceBundle.getBundle(
                                resourcePath,
                                Locale.getDefault(),
                                ClassLoader.getSystemClassLoader());
            }
            Enumeration<String> i = mime.getKeys();
            while (i.hasMoreElements()) {
                String ext = i.nextElement();
                String m = mime.getString(ext);
                map.put(ext.toLowerCase(Locale.US), m);
            }
        } catch (MissingResourceException e) { /* ignored */ }
    }

    /**
     * <p>Load mime types from /etc/mime.types. Format: mimetype suffix1 suffix2 ...
     *
     * @since 0.9.54
     */
    private void loadSystemMimeTypes() {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(
                        new FileInputStream("/etc/mime.types"), StandardCharsets.ISO_8859_1))) {
            while (true) {
                String line = in.readLine();
                if (line == null) break;
                if (line.startsWith("#")) continue;
                String[] s = DataHelper.split(line, "[ \t]+", 16);
                if (s.length < 2) continue;
                for (int i = 1; i < s.length; i++) {
                    _mimeMap.put(s[i].toLowerCase(Locale.US), s[0]);
                }
            }
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>The MIME type by filename extension.
     *
     * <p>Returns ONLY local mappings. Caller should use getServletContext().getMimeType() if this
     * returns null.
     *
     * @param filename A file name
     * @return MIME type matching the longest dot extension of the file name, or null if not found
     */
    public String getMimeByExtension(String filename) {
        String type = null;

        if (filename != null) {
            int i = -1;
            while (type == null) {
                i = filename.indexOf('.', i + 1);

                if (i < 0 || i >= filename.length()) break;

                String ext = filename.substring(i + 1).toLowerCase(Locale.US);
                type = _mimeMap.get(ext);
            }
        }
        return type;
    }

    /**
     * <p>Add a MIME mapping.
     *
     * @param extension the file extension (without the dot), case-insensitive
     * @param type the MIME type to associate with the extension
     */
    public void addMimeMapping(String extension, String type) {
        _mimeMap.put(extension.toLowerCase(Locale.US), type);
    }
}
