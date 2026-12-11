package net.i2p.router.news;

import java.util.List;
import net.i2p.data.DataHelper;
import net.i2p.util.VersionComparator;

/**
 * <p>Data structure for I2P router news feed metadata and update information.
 * <p>
 * Contains standard Atom feed metadata fields including title, subtitle,
 * and update timestamps, along with I2P-specific release information
 * such as version requirements and update sources.
 * <p>
 * Provides structured access to release data with nested classes for
 * individual releases and their associated updates. Supports version
 * comparison and validation for update management.
 * <p>
 * All String and List fields may be null to accommodate optional
 * metadata elements in news feeds.
 *
 * @since 0.9.17
 */
public class NewsMetadata {
    /**
     * <p>Every field is left null or zero; the Atom parser fills them in as it reads
     * the feed element.
     */
    public NewsMetadata() {}

    /** <p>Standard Atom feed metadata. */
    public String feedTitle;
    /** <p>Standard Atom feed metadata. */
    public String feedSubtitle;
    /** <p>Standard Atom feed metadata. */
    public String feedID;
    /** <p>Standard Atom feed metadata. */
    public long feedUpdated;

    /** <p>I2P metadata. */
    public List<Release> releases;

    /**
     * <p>Represents a software release with version requirements and update sources.
     * <p>
     * Contains release metadata including publication date, version
     * requirements, and available update sources. Supports version
     * comparison for determining latest releases and update ordering.
     * <p>
     * All update source lists may be empty if no sources are available
     * for this release. Provides structured access to release information
     * for update management and version checking.
     *
     * @since 0.9.17
     */
    public static class Release implements Comparable<Release> {
        /**
         * <p>Every field is left null or zero; the Atom parser fills them in as it reads
         * the release element.
         */
        public Release() {}

        /** <p>The release date. */
        public long date;
        /** <p>The minimum I2P version required. */
        public String minVersion;
        /** <p>The minimum Java version required. */
        public String minJavaVersion;
        /** <p>The I2P version of this release. */
        public String i2pVersion;
        /** <p>The list of available updates. */
        public List<Update> updates;

        @Override
        public int compareTo(Release other) {
            // Sort latest version first.
            return VersionComparator.comp(other.i2pVersion, i2pVersion);
        }

        /**
         * <p>For findbugs.
         * Warning, not a complete comparison.
         * Must be enhanced before using in a Map or Set.
         * @since 0.9.21
         */
        @Override
        public boolean equals(Object o) {
            if (o == null)
                return false;
            if (!(o instanceof Release))
                return false;
            Release r = (Release) o;
            return DataHelper.eq(i2pVersion, r.i2pVersion);
        }

        /**
         * <p>For findbugs.
         * @return whether h code is present
         * @since 0.9.21
         */
        @Override
        public int hashCode() {
            return DataHelper.hashCode(i2pVersion);
        }
    }

    /**
     * <p>Represents an update source with multiple distribution methods.
     * <p>
     * Defines update types and their associated distribution sources
     * including torrent, clearnet, SSL, and I2P network URLs.
     * Supports type-based ordering for update priority management.
     * <p>
     * All source lists may be empty if no sources are available
     * for this update type.
     *
     * @since 0.9.52
     */
    public static class Update implements Comparable<Update> {
        /**
         * <p>Every field is left null; the Atom parser fills in whichever of the source
         * URLs the update element actually carries.
         */
        public Update() {}

        /** <p>The update type (su3, su2, etc.). */
        public String type;
        /** <p>The torrent source URL. */
        public String torrent;
        /**
         * <p>Stored as of 0.9.52, but there is no registered handler.
         */
        public List<String> clearnet;
        /**
         * <p>Stored as of 0.9.52, but there is no registered handler.
         */
        public List<String> ssl;
        /**
         * <p>In-net URLs.
         * @since 0.9.52
         */
        public List<String> i2pnet;

        @Override
        public int compareTo(Update other) {
            return getTypeOrder() - other.getTypeOrder();
        }

        /**
         * <p>Get the numeric order for this update type.
         * Lower is preferred.
         *
         * @return the type order
         */
        protected int getTypeOrder() {
            if ("su3".equalsIgnoreCase(type))
                return 1;
            else if ("su2".equalsIgnoreCase(type))
                return 2;
            else
                return 3;
        }

        /**
         * <p>For findbugs.
         * Warning, not a complete comparison.
         * Must be enhanced before using in a Map or Set.
         * @since 0.9.21
         */
        @Override
        public boolean equals(Object o) {
            if (o == null)
                return false;
            if (!(o instanceof Update))
                return false;
            Update u = (Update) o;
            return getTypeOrder() == u.getTypeOrder();
        }

        /**
         * <p>For findbugs.
         * @return whether h code is present
         * @since 0.9.21
         */
        @Override
        public int hashCode() {
            return getTypeOrder();
        }
    }
}
