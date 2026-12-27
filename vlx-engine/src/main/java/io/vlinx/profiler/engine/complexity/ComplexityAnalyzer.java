package io.vlinx.profiler.engine.complexity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/** Empirical curve fitting between input scale and per-invocation wall-clock duration. All statistics and model selection run on the backend. */
public final class ComplexityAnalyzer {
    public static final int MAX_BUCKETS = 4096;
    public static final int MIN_SAMPLES = 3;
    public static final String WARNING = "Empirical curve fitting does not prove algorithmic complexity; duration includes scheduling, JIT, GC, and instrumentation overhead.";

    public enum Model {
        CONSTANT("constant", "1", 0), LOG("log", "ln(n)", 1), LINEAR("linear", "n", 0),
        N_LOG_N("nLogN", "n * ln(n)", 1), QUADRATIC("quadratic", "n²", 0), CUBIC("cubic", "n³", 0);
        private final String id;
        private final String basis;
        private final long minimumN;
        Model(String id, String basis, long minimumN) { this.id = id; this.basis = basis; this.minimumN = minimumN; }
        public String id() { return id; }
        public String basis() { return basis; }
        public long minimumN() { return minimumN; }
        public double feature(long n) {
            return switch (this) {
                case CONSTANT -> 1;
                case LOG -> Math.log(n);
                case LINEAR -> (double) n;
                case N_LOG_N -> n * Math.log(n);
                case QUADRATIC -> (double) n * n;
                case CUBIC -> (double) n * n * n;
            };
        }
    }

    /** {@code weight} is the repeat count for identical (n, duration), not cumulative duration; standalone callers may pass non-finite values. */
    public record Sample(long n, double durationNanos, long weight, boolean exceptional) { }
    public record Bucket(long lowerN, long upperN, long minN, long maxN, long count,
                         double meanNanos, double standardDeviationNanos, double minNanos, double maxNanos) { }
    public record Fit(String model, String status, String reason, Double interceptNanos,
                      Double coefficient, String coefficientUnit, Double rSquared, Double rmseNanos,
                      Double residualSumSquares, long sampleCount, int distinctNCount,
                      long minN, long maxN) {
        public boolean fitted() { return "fitted".equals(status); }
    }
    public record Result(String status, String reason, long sampleCount, long excludedExceptional,
                         long rejectedSamples, int distinctNCount, long minN, long maxN,
                         long bucketWidth, List<Bucket> buckets, List<Fit> models, String selectedModel) { }

    private ComplexityAnalyzer() { }

    public static Result analyze(List<Sample> input, long width, boolean includeExceptional) {
        if (width < 1) throw new IllegalArgumentException("bucketWidth must be a positive integer");
        List<Sample> samples = new ArrayList<>();
        TreeMap<Long, Moments> buckets = new TreeMap<>();
        TreeMap<Long, Boolean> distinct = new TreeMap<>();
        long count = 0, rejected = 0, exceptional = 0;
        long min = Long.MAX_VALUE, max = 0;
        for (Sample sample : input) {
            if (sample == null || sample.n() < 0 || sample.weight() < 1
                    || !Double.isFinite(sample.durationNanos()) || sample.durationNanos() < 0
                    || sample.durationNanos() > Long.MAX_VALUE) {
                rejected++;
                continue;
            }
            if (sample.exceptional() && !includeExceptional) {
                exceptional = Math.addExact(exceptional, sample.weight());
                continue;
            }
            count = Math.addExact(count, sample.weight());
            samples.add(sample);
            min = Math.min(min, sample.n()); max = Math.max(max, sample.n());
            distinct.put(sample.n(), true);
            long lower = sample.n() / width * width;
            Moments bucket = buckets.get(lower);
            if (bucket == null) {
                if (buckets.size() >= MAX_BUCKETS) throw new IllegalArgumentException("Bucket count exceeds 4096; increase bucketWidth");
                bucket = new Moments(); buckets.put(lower, bucket);
            }
            bucket.add(sample);
        }
        if (count == 0) min = 0;
        String reason = count < MIN_SAMPLES ? "INSUFFICIENT_SAMPLES"
                : distinct.size() < 2 ? "ALL_N_EQUAL"
                : samples.stream().allMatch(s -> s.durationNanos() == 0) ? "ALL_ZERO_DURATION" : null;
        List<Bucket> rows = new ArrayList<>();
        for (var entry : buckets.entrySet()) {
            long lower = entry.getKey();
            long upper = lower > Long.MAX_VALUE - (width - 1) ? Long.MAX_VALUE : lower + width - 1;
            Moments m = entry.getValue();
            rows.add(new Bucket(lower, upper, m.minN, m.maxN, m.count, m.mean,
                    Math.sqrt(Math.max(0, m.m2 / m.count)), m.min, m.max));
        }
        List<Fit> fits = new ArrayList<>();
        for (Model model : Model.values()) fits.add(fit(model, samples, count, distinct.size(), min, max, reason));
        // Break exact ties in favor of simpler models by enum order; do not clamp negative R².
        Fit selected = fits.stream().filter(Fit::fitted).filter(f -> f.rSquared() != null)
                .max(Comparator.comparingDouble((Fit f) -> f.rSquared())
                        .thenComparingInt(f -> -modelIndex(f.model()))).orElse(null);
        return new Result(reason == null ? "available" : "insufficient", reason, count, exceptional,
                rejected, distinct.size(), min, max, width, List.copyOf(rows), List.copyOf(fits),
                selected == null ? null : selected.model());
    }

    private static int modelIndex(String id) {
        for (int i = 0; i < Model.values().length; i++) if (Model.values()[i].id().equals(id)) return i;
        return Integer.MAX_VALUE;
    }

    private static Fit fit(Model model, List<Sample> samples, long count, int distinct, long min, long max, String reason) {
        if (reason != null && !(reason.equals("ALL_N_EQUAL") && model == Model.CONSTANT)) {
            return unavailable(model, reason, count, distinct, min, max);
        }
        if (min < model.minimumN()) return unavailable(model, "OUTSIDE_MODEL_DOMAIN", count, distinct, min, max);
        double scaleX = Math.max(1, model.feature(max));
        double scaleY = samples.stream().mapToDouble(Sample::durationNanos).max().orElse(0);
        if (!(scaleY > 0)) return unavailable(model, "ALL_ZERO_DURATION", count, distinct, min, max);
        double meanX = 0, meanY = 0, xx = 0, xy = 0, yy = 0;
        long accumulated = 0;
        for (Sample s : samples) {
            double x = model.feature(s.n()) / scaleX, y = s.durationNanos() / scaleY;
            long next = Math.addExact(accumulated, s.weight());
            double dx = x - meanX, dy = y - meanY;
            double fraction = (double) s.weight() / next;
            meanX += fraction * dx; meanY += fraction * dy;
            double factor = (double) accumulated * s.weight() / next;
            xx += factor * dx * dx; xy += factor * dx * dy; yy += factor * dy * dy;
            accumulated = next;
        }
        if (model != Model.CONSTANT && !(xx > 0)) return unavailable(model, "DEGENERATE_FEATURE", count, distinct, min, max);
        double slope = model == Model.CONSTANT ? 0 : xy / xx;
        double intercept = meanY - slope * meanX;
        double residual = 0;
        for (Sample s : samples) {
            double error = s.durationNanos() / scaleY - intercept - slope * model.feature(s.n()) / scaleX;
            residual += s.weight() * error * error;
        }
        double a = intercept * scaleY, b = slope * scaleY / scaleX;
        double sse = residual * scaleY * scaleY;
        double rmse = Math.sqrt(residual / count) * scaleY;
        Double r2 = yy > 0 ? 1 - residual / yy : null;
        if (!Double.isFinite(a) || !Double.isFinite(b) || !Double.isFinite(sse)
                || !Double.isFinite(rmse) || (r2 != null && !Double.isFinite(r2))) {
            return unavailable(model, "NON_FINITE_RESULT", count, distinct, min, max);
        }
        return new Fit(model.id(), "fitted", yy > 0 ? null : "CONSTANT_RESPONSE", a, b,
                "ns / (" + model.basis() + ")", r2, rmse, sse, count, distinct, min, max);
    }

    private static Fit unavailable(Model model, String reason, long count, int distinct, long min, long max) {
        return new Fit(model.id(), "unavailable", reason, null, null, "ns / (" + model.basis() + ")",
                null, null, null, count, distinct, min, max);
    }

    private static final class Moments {
        long count, minN = Long.MAX_VALUE, maxN;
        double mean, m2, min = Double.POSITIVE_INFINITY, max;
        void add(Sample s) {
            long next = Math.addExact(count, s.weight());
            double delta = s.durationNanos() - mean;
            mean += delta * ((double) s.weight() / next);
            m2 += delta * delta * ((double) count * s.weight() / next);
            count = next; minN = Math.min(minN, s.n()); maxN = Math.max(maxN, s.n());
            min = Math.min(min, s.durationNanos()); max = Math.max(max, s.durationNanos());
        }
    }
}
