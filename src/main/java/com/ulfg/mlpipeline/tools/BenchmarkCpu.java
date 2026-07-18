package com.ulfg.mlpipeline.tools;

import com.ulfg.mlpipeline.core.LexiconScorer;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Sequential vs parallel benchmark for one CPU-BOUND operation (a checklist
 * item): scoring a corpus of documents with the same LexiconScorer the
 * service uses as its fallback path.
 *
 * Parallel execution uses parallelStream(), which runs on the common
 * Fork/Join pool (work-stealing, defaults to #cores-1 workers + the caller).
 *
 * Methodology notes that matter for honest numbers:
 *  - WARMUP first: the JIT compiles hot methods after thousands of calls;
 *    timing cold code measures the compiler, not the work.
 *  - The workload is pure CPU over an in-memory list: no I/O, no locks ->
 *    embarrassingly parallel, so expected speedup ~= number of cores.
 *  - On a SINGLE-core machine, parallel is the SAME or slightly SLOWER
 *    (split/merge overhead with no extra silicon). That is the Week 6
 *    "break-even" lesson: parallelism is not free; it pays only when
 *    per-element work x element count exceeds the coordination cost,
 *    AND extra cores exist.
 *
 * Usage: BenchmarkCpu [docs] [wordsPerDoc]
 */
public final class BenchmarkCpu {

    public static void main(String[] args) {
        int docs = args.length > 0 ? Integer.parseInt(args[0]) : 200_000;
        int words = args.length > 1 ? Integer.parseInt(args[1]) : 60;

        System.out.println("cores available: " + Runtime.getRuntime().availableProcessors());
        System.out.printf("corpus: %,d docs x %d words%n", docs, words);

        List<String> corpus = makeCorpus(docs, words);

        // warmup: let the JIT compile score() before we time anything
        long warm = 0;
        for (int i = 0; i < 3; i++) {
            warm += corpus.stream().limit(20_000)
                    .mapToLong(s -> LexiconScorer.score(s).label().length()).sum();
        }

        // NOTE: we use a SUM over the results, not count(): Stream.count() may
        // skip the map() stage entirely (it can derive size from the source),
        // which silently benchmarks nothing. The sum forces every score() call,
        // and printing it prevents dead-code elimination.
        long[] sink = new long[2];
        long seqMs = time(() -> sink[0] = corpus.stream()
                .mapToLong(s -> LexiconScorer.score(s).label().length()).sum());
        long parMs = time(() -> sink[1] = corpus.parallelStream()
                .mapToLong(s -> LexiconScorer.score(s).label().length()).sum());

        System.out.println();
        System.out.println("=== CPU BENCHMARK (sequential vs parallel) ===");
        System.out.printf("sequential: %d ms  (checksum %d)%n", seqMs, sink[0]);
        System.out.printf("parallel:   %d ms  (checksum %d)%n", parMs, sink[1]);
        System.out.printf("speedup:    %.2fx   (warmup checksum %d)%n",
                (double) seqMs / Math.max(1, parMs), warm);
        System.out.println("(expected ~= core count for this embarrassingly parallel CPU task;");
        System.out.println(" ~1x or below on a single core - parallelism has overhead, no free lunch)");
    }

    private static long time(Runnable r) {
        long t0 = System.nanoTime();
        r.run();
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static List<String> makeCorpus(int docs, int wordsPerDoc) {
        String[] vocab = {"good", "bad", "great", "terrible", "the", "a", "service",
                "product", "love", "hate", "fast", "slow", "ok", "fine", "broken",
                "perfect", "ugly", "nice", "report", "data"};
        Random rnd = new Random(42);                 // fixed seed -> reproducible runs
        List<String> corpus = new ArrayList<>(docs);
        StringBuilder sb = new StringBuilder(wordsPerDoc * 8);
        for (int d = 0; d < docs; d++) {
            sb.setLength(0);
            for (int w = 0; w < wordsPerDoc; w++) {
                sb.append(vocab[rnd.nextInt(vocab.length)]).append(' ');
            }
            corpus.add(sb.toString());
        }
        return corpus;
    }

    private BenchmarkCpu() { }
}
