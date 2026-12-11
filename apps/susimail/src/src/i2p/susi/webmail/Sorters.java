package i2p.susi.webmail;

import java.io.Serializable;
import java.text.Collator;
import java.util.Comparator;
import java.util.Locale;

/**
 * <p>Collection of comparators for sorting email messages by various criteria.
 *
 * @since 0.9.34 pulled out of WebMail
 */
class Sorters {

    /**
     * <p>The outer class only groups the sorters below, each of which is a static nested
     * class, so an instance carries nothing.
     */
    Sorters() {}

    /**
     * <p>Base for the various sorters.
     *
     * @since 0.9.13
     */
    private abstract static class SorterBase implements Comparator<String>, Serializable {
        /** <p>Mail cache to fetch mail objects from. */
        private final MailCache mailCache;

        /**
         * <p>Mail cache for fetching mail objects to compare.
         * @param mailCache the cache to retrieve Mail objects from
         */
        protected SorterBase(MailCache mailCache) {this.mailCache = mailCache;}

        /**
         * <p>Compare two objects.
         */
        public int compare(String arg0, String arg1) {
            Mail a = mailCache.getMail(arg0, MailCache.FetchMode.HEADER_CACHE_ONLY);
            Mail b = mailCache.getMail(arg1, MailCache.FetchMode.HEADER_CACHE_ONLY);
            if (a == null) {return (b == null) ? 0 : 1;}
            if (b == null) {return -1;}
            int rv = compare(a, b);
            if (rv != 0) {return rv;}
            return fallbackCompare(a, b);
        }

        /**
         * <p>Compare two mail objects.
         *
         * @param a the mail on the left of the comparison
         * @param b the mail on the right of the comparison
         * @return negative, zero or positive as the left mail sorts before or after the right
         */
        protected abstract int compare(Mail a, Mail b);

        /**
         * <p>Date-based fallback comparator.
         *
         * @param a the first mail to compare
         * @param b the second mail to compare
         * @return negative, zero or positive as a's date sorts before or after b's
         */
        private int fallbackCompare(Mail a, Mail b) {return DateSorter.scompare(a, b);}
    }

    /**
     * <p>Sorts Mail objects by sender field.
     */
    public static class SenderSorter extends SorterBase {

        /** <p>Locale-aware string collator. */
        private final Comparator<Object> collator = Collator.getInstance();

        /**
         * <p>Sorts by sender field.
         * @param mailCache the mail cache
         */
        public SenderSorter(MailCache mailCache) {super(mailCache);}

        /**
         * <p>Compare two objects.
         */
        protected int compare(Mail a, Mail b) {
            String as = a.sender.replace("\"", "").replace("<", "").replace(">", "");
            String bs = b.sender.replace("\"", "").replace("<", "").replace(">", "");
            return collator.compare(as, bs);
        }
    }

    /**
     * <p>Sorts Mail objects by recipient fields.
     *
     * @since 0.9.43
     */
    public static class ToSorter extends SorterBase {

        /** <p>Locale-aware string collator. */
        private final Comparator<Object> collator = Collator.getInstance();

        /**
         * <p>Sorts by recipient field.
         * @param mailCache the mail cache
         */
        public ToSorter(MailCache mailCache) {super(mailCache);}

        /**
         * <p>Compare two objects.
         */
        protected int compare(Mail a, Mail b) {
            if (a.to == null) {return b.to == null ? 0 : -1;}
            if (b.to == null) {return 1;}
            int minsz = Math.min(a.to.length, b.to.length);
            for (int i = 0; i < minsz; i++) {
                String as = a.to[i].replace("\"", "").replace("<", "").replace(">", "");
                String bs = b.to[i].replace("\"", "").replace("<", "").replace(">", "");
                int rv = collator.compare(as, bs);
                if (rv != 0) {return rv;}
            }
            if (a.to.length > minsz) {return 1;}
            if (b.to.length > minsz) {return -1;}
            return 0;
        }
    }

    /**
     * <p>Sorts Mail objects by subject field.
     */
    public static class SubjectSorter extends SorterBase {
        /** <p>Lower-cased "Re:" prefix, stripped when sorting by subject */
        private static final String xre = Messages.getString("Re:").toLowerCase(Locale.US);
        /** <p>Lower-cased "Fwd:" prefix, stripped when sorting by subject */
        private static final String xfwd = Messages.getString("Fwd:").toLowerCase(Locale.US);
        /** <p>Locale-aware string collator. */
        private final Comparator<Object> collator = Collator.getInstance();

        /**
         * <p>Sorts by subject field.
         * @param mailCache the mail cache
         */
        public SubjectSorter(MailCache mailCache) {super(mailCache);}

        /**
         * <p>Compare two objects.
         */
        protected int compare(Mail a, Mail b) {
            String as = a.subject;
            String bs = b.subject;
            String aslc = as.toLowerCase(Locale.US);
            String bslc = bs.toLowerCase(Locale.US);
            if (aslc.startsWith("re:") || aslc.startsWith("fw:")) {as = as.substring(3).trim();}
            else if (aslc.startsWith("fwd:")) {as = as.substring(4).trim();}
            else {
                if (aslc.startsWith(xre)) {as = as.substring(xre.length()).trim();}
                else {
                    if (aslc.startsWith(xfwd)) {as = as.substring(xfwd.length()).trim();}
                }
            }
            if (bslc.startsWith("re:") || bslc.startsWith("fw:")) {bs = bs.substring(3).trim();}
            else if (bslc.startsWith("fwd:")) {bs = bs.substring(4).trim();}
            else {
                if (bslc.startsWith(xre)) {bs = bs.substring(xre.length()).trim();}
                else {
                    if (bslc.startsWith(xfwd)) {bs = bs.substring(xfwd.length()).trim();}
                }
            }
            return collator.compare(as, bs);
        }
    }

    /**
     * <p>Sorts Mail objects by date field.
     */
    public static class DateSorter extends SorterBase {

        /**
         * <p>Sorts by date field.
         * @param mailCache the mail cache
         */
        public DateSorter(MailCache mailCache) {super(mailCache);}

        /**
         * <p>Compare two objects.
         */
        protected int compare(Mail a, Mail b) {return scompare(a, b);}

        /**
         * <p>Use as fallback in other sorters.
         * @param a non-null
         * @param b non-null
         * @return negative, zero or positive as the first mail sorts before, at the same
         * date as, or after the second; a mail with no date sorts last
         */
        public static int scompare(Mail a, Mail b) {
            return a.date != null ? ( b.date != null ? a.date.compareTo( b.date ) : -1 ) : ( b.date != null ? 1 : 0 );
        }
    }

    /**
     * <p>Sorts Mail objects by message size.
     */
    public static class SizeSorter extends SorterBase {

        /**
         * <p>Sorts by message size.
         * @param mailCache the mail cache
         */
        public SizeSorter(MailCache mailCache) {super(mailCache);}

        /**
         * <p>Compare two objects.
         */
        protected int compare(Mail a, Mail b) {
            long as = a.getSize();
            long bs = b.getSize();
            if (as > bs) {return 1;}
            if (as < bs) {return -1;}
            return 0;
        }
    }
}
