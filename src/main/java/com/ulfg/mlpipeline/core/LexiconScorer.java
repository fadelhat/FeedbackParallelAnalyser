package com.ulfg.mlpipeline.core;

import java.util.Set;

/**
 * Local sentiment scorer.
 *
 * Two roles:
 *  1) FALLBACK path when the Python ML service times out or fails -> the system
 *     degrades instead of failing (graceful degradation requirement).
 *  2) The CPU-bound workload for the sequential-vs-parallel benchmark.
 *
 * It is a PURE FUNCTION over immutable data (static final sets, no mutable
 * fields). Stateless + immutable inputs = inherently thread-safe: any number
 * of threads may call score() concurrently with no synchronization at all.
 * This is the strongest concurrency tool there is - share nothing mutable.
 */
public final class LexiconScorer {

    private static final Set<String> POSITIVE = Set.of(
            "good", "great", "love", "excellent", "happy", "best", "amazing",
            "wonderful", "nice", "fast", "easy", "perfect", "reliable", "clean");

    private static final Set<String> NEGATIVE = Set.of(
            "bad", "terrible", "hate", "awful", "worst", "sad", "horrible",
            "poor", "broken", "slow", "buggy", "crash", "fail", "ugly");

    private LexiconScorer() { }

    public record Score(String label, double score) { }

    public static Score score(String text) {
        int pos = 0, neg = 0;
        // Manual tokenization (cheap, allocation-light, deterministic cost per char).
        int i = 0, n = text.length();
        StringBuilder tok = new StringBuilder(16);
        while (i <= n) {
            char c = i < n ? text.charAt(i) : ' ';
            if (Character.isLetter(c)) {
                tok.append(Character.toLowerCase(c));
            } else if (tok.length() > 0) {
                String w = tok.toString();
                if (POSITIVE.contains(w)) pos++;
                else if (NEGATIVE.contains(w)) neg++;
                tok.setLength(0);
            }
            i++;
        }
        if (pos == neg) return new Score("neutral", 0.5);
        if (pos > neg)  return new Score("positive", round3((double) pos / (pos + neg)));
        return new Score("negative", round3((double) neg / (pos + neg)));
    }

    private static double round3(double d) {
        return Math.round(d * 1000.0) / 1000.0;
    }
}
