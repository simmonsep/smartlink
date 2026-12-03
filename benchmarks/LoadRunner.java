import java.io.BufferedWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-load generator for the redirect path, used because the Apache JMeter binary is not reachable from
 * this environment (the download host is blocked by the proxy). The plan in smartlink-redirect.jmx stays
 * the reference workload; this runner issues the same request shape (GET /{code}, no redirect following)
 * and writes a JMeter-compatible CSV so the raw data can be replayed into JMeter's HTML report.
 *
 * Usage:
 *   java LoadRunner.java <url> <threads> <durationSeconds> <warmupSeconds> <outFile> <label>
 */
public class LoadRunner {

    public static void main(String[] args) throws Exception {
        String url = args[0];
        int threads = Integer.parseInt(args[1]);
        int durationSeconds = Integer.parseInt(args[2]);
        int warmupSeconds = Integer.parseInt(args[3]);
        Path outFile = Path.of(args[4]);
        String label = args.length > 5 ? args[5] : "redirect";
        int expectedStatus = args.length > 6 ? Integer.parseInt(args[6]) : 302;

        HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

        if (warmupSeconds > 0) {
            run(client, url, threads, warmupSeconds, new ConcurrentLinkedQueue<>(), new AtomicLong(), new AtomicLong(),
                expectedStatus);
            System.out.println("warmup done: " + warmupSeconds + "s @" + threads + " threads");
        }

        ConcurrentLinkedQueue<long[]> samples = new ConcurrentLinkedQueue<>();
        AtomicLong ok = new AtomicLong();
        AtomicLong errors = new AtomicLong();
        long startedAt = System.currentTimeMillis();
        run(client, url, threads, durationSeconds, samples, ok, errors, expectedStatus);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        List<Long> latencies = new ArrayList<>();
        for (long[] sample : samples) {
            latencies.add(sample[1]);
        }
        Collections.sort(latencies);

        long total = latencies.size();
        double throughput = total / (elapsedMs / 1000.0);
        long p50 = percentile(latencies, 0.50);
        long p95 = percentile(latencies, 0.95);
        long p99 = percentile(latencies, 0.99);
        double errorRate = total == 0 ? 0 : errors.get() * 100.0 / total;

        Files.createDirectories(outFile.getParent());
        try (BufferedWriter writer = Files.newBufferedWriter(outFile)) {
            writer.write("timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,success,"
                + "failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect\n");
            for (long[] sample : samples) {
                writer.write(String.format(Locale.ROOT, "%d,%d,%s,%d,%s,t%d,text,%b,,%d,0,%d,%d,%s,%d,0,0%n",
                    sample[0], sample[1], label, sample[2], sample[2] == expectedStatus ? "expected" : "-",
                    sample[3], sample[2] == expectedStatus, 0, threads, threads, url, sample[1]));
            }
        }

        System.out.printf(Locale.ROOT,
            "label=%s threads=%d duration=%ds samples=%d throughput=%.1f req/s "
                + "p50=%dms p95=%dms p99=%dms errors=%d (%.2f%%)%n",
            label, threads, durationSeconds, total, throughput, p50, p95, p99, errors.get(), errorRate);
        System.out.println("jtl=" + outFile.toAbsolutePath());
    }

    private static void run(HttpClient client, String url, int threads, int seconds,
                            ConcurrentLinkedQueue<long[]> samples, AtomicLong ok, AtomicLong errors,
                            int expectedStatus)
        throws InterruptedException {
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch done = new CountDownLatch(threads);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .GET()
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", "smartlink-benchmark")
            .build();

        for (int i = 0; i < threads; i++) {
            final int index = i;
            Thread.ofVirtual().start(() -> {
                try {
                    while (running.get()) {
                        long start = System.currentTimeMillis();
                        int status;
                        try {
                            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                            status = response.statusCode();
                        } catch (Exception ex) {
                            status = -1;
                        }
                        long elapsed = System.currentTimeMillis() - start;
                        samples.add(new long[]{start, elapsed, status, index});
                        if (status == expectedStatus) {
                            ok.incrementAndGet();
                        } else {
                            errors.incrementAndGet();
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
        }

        TimeUnit.SECONDS.sleep(seconds);
        running.set(false);
        done.await(15, TimeUnit.SECONDS);
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }
}
