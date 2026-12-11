package org.rrd4j.data;

/**
 * <p>RRD CDEF (Computed Data Source Definition) implementation.<br>
 * Creates computed data sources using Reverse Polish Notation (RPN) expressions on existing data
 * sources.
 */
class CDef extends Source implements NonRrdSource {
    /** <p>The RPN expression that computes this source's values. */
    private final String rpnExpression;

    /**
     * <p>Create a CDef.
     *
     * @param name the source name
     * @param rpnExpression the RPN expression
     */
    CDef(String name, String rpnExpression) {
        super(name);
        this.rpnExpression = rpnExpression;
    }

    /**
     * <p>Return the RPN expression for this CDef.
     *
     * @return the RPN expression
     */
    String getRpnExpression() {
        return rpnExpression;
    }

    /** <p>{@inheritDoc} */
    public void calculate(long tStart, long tEnd, DataProcessor dataProcessor) {
        RpnCalculator calc = new RpnCalculator(rpnExpression, getName(), dataProcessor);
        setValues(calc.calculateValues());
    }
}
