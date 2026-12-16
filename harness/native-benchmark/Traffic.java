import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/** JDK 25 driver for the isolated Netty benchmark fixture. No external target or credentials. */
public class Traffic {
    static final int LIMIT = 256;
    static final String PAGE = java.util.stream.IntStream.range(42, 62)
        .mapToObj(i -> "{\"id\":" + i + ",\"name\":\"item-" + i + "\"}")
        .collect(Collectors.joining(",", "[", "]"));

    enum Route {
        ID("id", "{\"id\":42,\"name\":\"item-42\"}"),
        PAGE_READ("page", PAGE),
        WRITE("write", "{\"id\":42,\"name\":\"written\"}");

        final HttpRequest request;
        final String expected;

        Route(String path, String expected) {
            var builder = HttpRequest.newBuilder(URI.create("http://app0:8080/" + path))
                .timeout(Duration.ofSeconds(5));
            request = (path.equals("write") ? builder.POST(HttpRequest.BodyPublishers.noBody()) : builder.GET()).build();
            this.expected = expected;
        }
    }

    record Arrival(long nanos, Route route) {}

    static Arrival[] schedule(int rate, int seconds, String mix, long seed) {
        var rng = new SplittableRandom(seed);
        var jobs = new Arrival[rate * seconds];
        for (int i = 0; i < jobs.length; i++) {
            long offset = i * 1_000_000_000L / rate;
            Route route = switch (mix) {
                case "read" -> i % 2 == 0 ? Route.ID : Route.PAGE_READ;
                case "write" -> Route.WRITE;
                case "mixed" -> i % 5 == 0 ? Route.WRITE : i % 2 == 0 ? Route.ID : Route.PAGE_READ;
                case "random" -> {
                    offset = rng.nextLong(seconds * 1_000_000_000L);
                    yield rng.nextInt(5) == 0 ? Route.WRITE : rng.nextBoolean() ? Route.ID : Route.PAGE_READ;
                }
                default -> throw new IllegalArgumentException(mix);
            };
            jobs[i] = new Arrival(offset, route);
        }
        if (mix.equals("random")) Arrays.sort(jobs, Comparator.comparingLong(Arrival::nanos));
        return jobs;
    }

    static String percentile(long[] sorted, int rank) {
        return sorted.length == 0 ? "null" : Double.toString(sorted[(sorted.length * rank - 1) / 100] / 1e6);
    }

    static void phase(HttpClient client, ExecutorService pool, String spec, long seed) throws Exception {
        String[] args = spec.split(":");
        int seconds = Integer.parseInt(args[3]);
        var jobs = schedule(Integer.parseInt(args[2]), seconds, args[1], seed);
        var permits = new Semaphore(LIMIT);
        var http = new AtomicInteger();
        var invalid = new AtomicInteger();
        var errors = new AtomicInteger();
        var writes = new AtomicInteger();
        var done = new CountDownLatch(jobs.length);
        long[] nanos = new long[jobs.length];
        int[] missed = new int[seconds];
        long start = System.nanoTime(), maxLate = 0;
        for (int i = 0; i < jobs.length; i++) {
            int index = i;
            var job = jobs[i];
            long due = start + job.nanos();
            long left;
            while ((left = due - System.nanoTime()) > 0) LockSupport.parkNanos(left);
            maxLate = Math.max(maxLate, System.nanoTime() - due);
            if (!permits.tryAcquire()) {
                missed[(int)(job.nanos() / 1_000_000_000L)]++;
                done.countDown();
                continue;
            }
            pool.execute(() -> {
                try {
                    var response = client.send(job.route().request, HttpResponse.BodyHandlers.ofString());
                    long elapsed = System.nanoTime() - due;
                    if (response.statusCode() != 200) http.incrementAndGet();
                    else if (!job.route().expected.equals(response.body())) invalid.incrementAndGet();
                    else {
                        nanos[index] = elapsed;
                        if (job.route() == Route.WRITE) writes.incrementAndGet();
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    permits.release();
                    done.countDown();
                }
            });
        }
        if (!done.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("drain timeout");
        long[] ok = Arrays.stream(nanos).filter(v -> v > 0).sorted().toArray();
        System.out.printf(Locale.ROOT,
            "{\"phase\":\"%s\",\"scheduled\":%d,\"ok\":%d,\"writes\":%d,\"unsent\":%d,\"skipsBySecond\":%s," +
            "\"http\":%d,\"invalid\":%d,\"client\":%d,\"p50ms\":%s,\"p99ms\":%s,\"maxWakeDelayMs\":%.3f}%n",
            args[0], jobs.length, ok.length, writes.get(), Arrays.stream(missed).sum(), Arrays.toString(missed),
            http.get(), invalid.get(), errors.get(), percentile(ok, 50), percentile(ok, 99), maxLate / 1e6);
    }

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[0]);
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 1; i < args.length; i++) phase(client, pool, args[i], seed + i);
        }
    }
}
