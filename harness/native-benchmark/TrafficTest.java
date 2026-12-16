import java.util.Arrays;

/** Run with assertions enabled. No application or network required. */
public class TrafficTest {
    public static void main(String[] args) {
        var read = Traffic.schedule(3000, 16, "read", 421);
        assert read.length == 48000;
        assert read[0].nanos() == 0;
        assert read[3000].nanos() == 1_000_000_000L;
        assert read[47999].nanos() < 16_000_000_000L;
        assert Arrays.stream(read).noneMatch(job -> job.route() == Traffic.Route.WRITE);
        var write = Traffic.schedule(1800, 60, "write", 421);
        assert write.length == 108000;
        assert Arrays.stream(write).allMatch(job -> job.route() == Traffic.Route.WRITE);
        var mixed = Traffic.schedule(2400, 60, "mixed", 0);
        assert Arrays.stream(mixed).filter(job -> job.route() == Traffic.Route.WRITE).count() == 28800;
        var random = Traffic.schedule(2400, 24, "random", 17);
        assert Arrays.equals(random, Traffic.schedule(2400, 24, "random", 17));
        assert !Arrays.equals(random, Traffic.schedule(2400, 24, "random", 18));
        for (int i = 1; i < random.length; i++) {
            assert random[i].nanos() >= random[i-1].nanos();
            assert random[i].nanos() < 24_000_000_000L;
        }
        assert Traffic.percentile(new long[0], 99).equals("null");
        assert Traffic.percentile(new long[]{1, 2, 3_000_000}, 99).equals("3.0");
    }
}
