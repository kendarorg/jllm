package org.kendar.llm.evalrunner.report;

/** The float {@code sum()} of Python 3.12+: Neumaier compensated summation, the compensation added at the end. */
public final class FloatSum {
    private double sum;
    private double c;

    public FloatSum add(double x) {
        double t = sum + x;
        if (Math.abs(sum) >= Math.abs(x)) {
            c += (sum - t) + x;
        } else {
            c += (x - t) + sum;
        }
        sum = t;
        return this;
    }

    public double value() {
        return c != 0 && Double.isFinite(c) ? sum + c : sum;
    }
}
