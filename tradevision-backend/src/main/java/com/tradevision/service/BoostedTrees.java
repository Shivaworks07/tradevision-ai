package com.tradevision.service;

import java.util.Arrays;
import java.util.Random;

/**
 * Gradient-boosted decision trees, small enough to train on the server in a few seconds. Every
 * input is a bin number from 0 to {@link #BINS} - 1. Each tree asks three questions and is fitted
 * to what the trees before it got wrong.
 */
final class BoostedTrees {

    static final int BINS = 32;
    private static final int TREES = 240, DEPTH = 3, LEAVES = 1 << DEPTH;
    private static final double LEARNING_RATE = 0.05, SHRINK = 50, ROWS_PER_TREE = 0.5, COLUMNS_PER_TREE = 0.7;

    private BoostedTrees() {}

    /** Per tree: 7 columns and 7 bins to be above (level by level), then 8 leaf values. */
    record Model(double base, int[] columns, int[] above, double[] leaves) {
        double score(byte[] row) {
            double sum = base;
            for (int t = 0; t * LEAVES < leaves.length; t++) sum += leaves[t * LEAVES + leaf(row, columns, above, t * (LEAVES - 1))];
            return sum;
        }
    }

    private static int leaf(byte[] row, int[] columns, int[] above, int from) {
        int node = 0;
        for (int level = 0; level < DEPTH; level++) {
            int at = from + (1 << level) - 1 + node;
            node = node * 2 + (row[columns[at]] > above[at] ? 1 : 0);
        }
        return node;
    }

    static Model train(byte[][] x, double[] y, long seed) {
        int n = x.length, width = x[0].length, fewest = Math.max(200, n / 150);
        double base = Arrays.stream(y).average().orElse(0);
        double[] error = Arrays.stream(y).map(v -> v - base).toArray();
        int[] columns = new int[TREES * (LEAVES - 1)], above = new int[columns.length];
        double[] leaves = new double[TREES * LEAVES];
        Random random = new Random(seed);
        int[] rows = new int[n], node = new int[n], order = new int[width];
        for (int i = 0; i < width; i++) order[i] = i;
        int tried = Math.max(1, (int) (width * COLUMNS_PER_TREE));
        for (int t = 0; t < TREES; t++) {
            int m = 0;
            for (int i = 0; i < n; i++) if (random.nextDouble() < ROWS_PER_TREE) { rows[m] = i; node[m++] = 0; }
            for (int i = 0; i < tried; i++) {
                int j = i + random.nextInt(width - i), swap = order[i];
                order[i] = order[j];
                order[j] = swap;
            }
            int from = t * (LEAVES - 1);
            for (int level = 0; level < DEPTH; level++) {
                split(x, error, rows, node, m, Arrays.copyOf(order, tried), 1 << level, fewest, columns, above, from + (1 << level) - 1);
                for (int i = 0; i < m; i++) {
                    int at = from + (1 << level) - 1 + node[i];
                    node[i] = node[i] * 2 + (x[rows[i]][columns[at]] > above[at] ? 1 : 0);
                }
            }
            double[] sum = new double[LEAVES];
            int[] count = new int[LEAVES];
            for (int i = 0; i < m; i++) { sum[node[i]] += error[rows[i]]; count[node[i]]++; }
            for (int l = 0; l < LEAVES; l++) leaves[t * LEAVES + l] = LEARNING_RATE * sum[l] / (count[l] + SHRINK);
            for (int i = 0; i < n; i++) error[i] -= leaves[t * LEAVES + leaf(x[i], columns, above, from)];
        }
        return new Model(base, columns, above, leaves);
    }

    /** The best question for each of a level's {@code nodes}; one with none good enough sends every row left. */
    private static void split(byte[][] x, double[] error, int[] rows, int[] node, int m, int[] tried, int nodes, int fewest,
                              int[] columns, int[] above, int at) {
        double[] best = new double[nodes];
        Arrays.fill(above, at, at + nodes, BINS);
        for (int c : tried) {
            double[] sum = new double[nodes * BINS];
            int[] count = new int[nodes * BINS];
            for (int i = 0; i < m; i++) {
                int k = node[i] * BINS + x[rows[i]][c];
                sum[k] += error[rows[i]];
                count[k]++;
            }
            for (int d = 0; d < nodes; d++) {
                double all = 0, left = 0;
                int allCount = 0, leftCount = 0;
                for (int b = 0; b < BINS; b++) { all += sum[d * BINS + b]; allCount += count[d * BINS + b]; }
                for (int b = 0; b < BINS - 1; b++) {
                    left += sum[d * BINS + b];
                    leftCount += count[d * BINS + b];
                    if (leftCount < fewest || allCount - leftCount < fewest) continue;
                    double right = all - left;
                    double gain = left * left / (leftCount + SHRINK) + right * right / (allCount - leftCount + SHRINK) - all * all / (allCount + SHRINK);
                    if (gain > best[d]) { best[d] = gain; columns[at + d] = c; above[at + d] = b; }
                }
            }
        }
    }
}
