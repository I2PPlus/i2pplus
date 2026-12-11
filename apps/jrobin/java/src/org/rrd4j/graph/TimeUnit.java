package org.rrd4j.graph;

import static org.rrd4j.graph.RrdGraphConstants.HH_MM;

import java.util.Calendar;

/**
 * <p>Enumeration of time units used in RRD graphs. Provides mapping between calendar constants and
 * time unit labels for axis formatting.
 */
public enum TimeUnit {
    /** <p>Second time unit with second-level label */
    SECOND {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return "s";
        }
    },
    /** <p>Minute time unit with minute-level label */
    MINUTE {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return HH_MM;
        }
    },
    /** <p>Hour time unit with hour-level label */
    HOUR {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return HH_MM;
        }
    },
    /** <p>Day time unit with day-level label */
    DAY {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return "EEE dd";
        }
    },
    /** <p>Week time unit with week-level label */
    WEEK {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return "'Week 'w";
        }
    },
    /** <p>Month time unit with month-level label */
    MONTH {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return "MMM";
        }
    },
    /** <p>Year time unit with year-level label */
    YEAR {
        /** <p>getLabel. */
        @Override
        public String getLabel() {
            return "yy";
        }
    };

    /**
     * <p>Get the label format pattern for this time unit.
     *
     * @return the date format pattern for this unit's axis labels
     */
    public abstract String getLabel();
    /**
     * <p>Map a {@link Calendar} field constant to the matching time unit.
     *
     * @param unitKey Calendar constant (SECOND, MINUTE, HOUR, DAY, WEEK, MONTH, YEAR)
     * @return matching TimeUnit enum value
     */

    public static TimeUnit resolveUnit(int unitKey) {
        switch (unitKey) {
            case Calendar.SECOND:
                return SECOND;
            case Calendar.MINUTE:
                return MINUTE;
            case Calendar.HOUR_OF_DAY:
                return HOUR;
            case Calendar.DAY_OF_MONTH:
                return DAY;
            case Calendar.WEEK_OF_YEAR:
                return WEEK;
            case Calendar.MONTH:
                return MONTH;
            case Calendar.YEAR:
                return YEAR;
            default:
                throw new IllegalArgumentException("Unidentified key " + unitKey);
        }
    }
}
