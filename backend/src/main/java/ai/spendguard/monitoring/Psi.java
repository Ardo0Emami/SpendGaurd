package ai.spendguard.monitoring;

import java.util.Arrays;
import java.util.List;

/** Population stability index against a stored reference (08 section 7.3); a port of {@code spendguard_features/reference.py}. */
public final class Psi {

    public static final int MIN_CURRENT = 200;
    public static final int MIN_REFERENCE = 1000;
    private static final double EPS = 1e-4;

    private Psi() {}

    /** Bin i = (edges[i-1], edges[i]] with open outer bins (numpy searchsorted side=left). */
    public static double[] proportions(double[] edges, List<Double> values) {
        double[] counts = new double[edges.length + 1];
        for (double v : values) {
            int i = Arrays.binarySearch(edges, v);
            if (i < 0) {
                i = -i - 1;
            } else { // equal values: leftmost matching index (edges are unique)
                while (i > 0 && edges[i - 1] == v) {
                    i--;
                }
            }
            counts[i]++;
        }
        for (int k = 0; k < counts.length; k++) {
            counts[k] /= values.size();
        }
        return counts;
    }

    public static double psi(double[] expected, double[] actual) {
        double[] e = clipNormalize(expected);
        double[] a = clipNormalize(actual);
        double s = 0;
        for (int i = 0; i < e.length; i++) {
            s += (a[i] - e[i]) * Math.log(a[i] / e[i]);
        }
        return s;
    }

    public static String state(double psi) {
        return psi < 0.10 ? "STABLE" : (psi <= 0.25 ? "MODERATE_SHIFT" : "SIGNIFICANT_SHIFT");
    }

    private static double[] clipNormalize(double[] p) {
        double[] c = Arrays.stream(p).map(x -> Math.max(x, EPS)).toArray();
        double sum = Arrays.stream(c).sum();
        return Arrays.stream(c).map(x -> x / sum).toArray();
    }
}
