package org.rrd4j.core.jrrd;

import org.rrd4j.ConsolFun;

/**
 * <p>Class ConsolidationFunctionType
 *
 * @version $Revision: 1.1 $
 */
public enum ConsolidationFunctionType {
    /** <p>Average consolidation function. */
    AVERAGE {
        /**
         * <p>Returns the averaging consolidation function.
         */
        @Override
        public ConsolFun getConsolFun() {
            return ConsolFun.AVERAGE;
        }
    },

    /** <p>Minimum consolidation function. */
    MIN {
        /**
         * <p>Returns the minimum consolidation function.
         */
        @Override
        public ConsolFun getConsolFun() {
            return ConsolFun.MIN;
        }
    },

    /** <p>Maximum consolidation function. */
    MAX {
        /**
         * <p>Returns the maximum consolidation function.
         */
        @Override
        public ConsolFun getConsolFun() {
            return ConsolFun.MAX;
        }
    },

    /** <p>Last value consolidation function. */
    LAST {
        /**
         * <p>Returns the last recorded value as the consolidation function.
         */
        @Override
        public ConsolFun getConsolFun() {
            return ConsolFun.LAST;
        }
    },

    /** <p>Holt-Winters prediction consolidation function. */
    HWPREDICT {
        /**
         * <p>The Holt-Winters predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("HWPREDICT not supported");
        }
    },

    /** <p>Seasonal consolidation function. */
    SEASONAL {
        /**
         * <p>The seasonal predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("SEASONAL not supported");
        }
    },

    /** <p>Deviation prediction consolidation function. */
    DEVPREDICT {
        /**
         * <p>The deviation predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("DEVPREDICT not supported");
        }
    },

    /** <p>Deviation seasonal consolidation function. */
    DEVSEASONAL {
        /**
         * <p>The seasonal deviation predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("DEVSEASONAL not supported");
        }
    },

    /** <p>Failures consolidation function. */
    FAILURES {
        /**
         * <p>The failure predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("FAILURES not supported");
        }
    },

    /** <p>Multiply Holt-Winters prediction consolidation function. */
    MHWPREDICT {
        /**
         * <p>The modified Holt-Winters predictor has no consolidation function; always throws.
         */
        @Override
        public ConsolFun getConsolFun() {
            throw new UnsupportedOperationException("MHWPREDICT not supported");
        }
    };

    /**
     * <p>Returns the I2P JRobin consolidation function this type stands for.
     * @return the I2P JRobin ConsolFun this type stands for, or an implementation that throws UnsupportedOperationException for types JRobin does not support
     */
    public abstract ConsolFun getConsolFun();
}
