package dev.faraway.k7q4m9.diagnostics;

import com.google.gson.Gson;
import dev.faraway.k7q4m9.render.PreviewRenderer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Single render-thread writer. Export a stopped snapshot off the render thread. */
public final class FrameRecorder {
    public static final long LIMIT_NS = 10_000_000L;
    private final long[] intervals;
    private int size;
    private long previous;
    private long dropped;
    private boolean active;

    public FrameRecorder(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        intervals = new long[capacity];
    }

    public void start(long now) {
        size = 0;
        dropped = 0;
        previous = now;
        active = true;
    }

    public void frame(long now) {
        if (!active) return;
        long elapsed = now - previous;
        if (elapsed < 0) throw new IllegalArgumentException("non-monotonic frame clock");
        previous = now;
        if (size < intervals.length) intervals[size++] = elapsed;
        else dropped++;
    }

    public Capture stop() {
        active = false;
        return new Capture(Arrays.copyOf(intervals, size), dropped);
    }

    public boolean active() { return active; }

    public static final class Capture {
        private final long[] frames;
        private final long dropped;

        private Capture(long[] frames, long dropped) {
            this.frames = frames;
            this.dropped = dropped;
        }

        public Summary summary() {
            long[] sorted = frames.clone();
            Arrays.sort(sorted);
            long violations = Arrays.stream(sorted).filter(n -> n > LIMIT_NS).count();
            return new Summary(sorted.length, dropped, violations,
                sorted.length == 0 ? 0 : sorted[sorted.length - 1],
                percentile(sorted, .50), percentile(sorted, .95), percentile(sorted, .99));
        }

        private static long percentile(long[] sorted, double quantile) {
            return sorted.length == 0 ? 0 : sorted[(int)Math.ceil(sorted.length * quantile) - 1];
        }

        public void writeCsv(Path path) throws IOException {
            Path parent = path.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            try (BufferedWriter out = Files.newBufferedWriter(path)) {
                out.write("frame,interval_ns\n");
                for (int i = 0; i < frames.length; i++) {
                    out.write(Integer.toString(i));
                    out.write(',');
                    out.write(Long.toString(frames[i]));
                    out.newLine();
                }
            }
        }
    }

    public record Summary(int frames, long dropped, long over10ms, long maxNs,
                          long p50Ns, long p95Ns, long p99Ns) {}

    /** Records the game's displayed FPS counter, not inverse individual frame time. */
    public static final class GameFpsRecorder {
        public static final long PREPARATION_NS = 1_000_000_000L;
        private static final long SAMPLE_INTERVAL_NS = 100_000_000L;
        private final long[] times;
        private final int[] values;
        private long start, nextSample, dropped;
        private int size;
        private boolean active;

        public GameFpsRecorder(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
            times = new long[capacity];
            values = new int[capacity];
        }

        public void start(long now) {
            start = now;
            nextSample = now + PREPARATION_NS;
            size = 0;
            dropped = 0;
            active = true;
        }

        public void observe(long now, int gameFps) {
            if (!active || now < nextSample) return;
            nextSample = now + SAMPLE_INTERVAL_NS;
            if (size == values.length) { dropped++; return; }
            times[size] = now - start;
            values[size++] = gameFps;
        }

        public Capture stop() {
            active = false;
            return new Capture(Arrays.copyOf(times, size), Arrays.copyOf(values, size), dropped);
        }

        public static final class Capture {
            private final long[] times;
            private final int[] values;
            private final long dropped;
            private Capture(long[] times, int[] values, long dropped) {
                this.times = times; this.values = values; this.dropped = dropped;
            }
            public Summary summary() {
                var stats = Arrays.stream(values).summaryStatistics();
                return new Summary(values.length, dropped, values.length == 0 ? 0 : stats.getMin(),
                    values.length == 0 ? 0 : stats.getMax(), Arrays.stream(values).filter(v -> v < 100).count());
            }
            public void writeCsv(Path file) throws IOException {
                Files.createDirectories(file.toAbsolutePath().getParent());
                try (var out = Files.newBufferedWriter(file)) {
                    out.write("elapsed_ns,minecraft_fps\n");
                    for (int i = 0; i < values.length; i++) {
                        out.write(times[i] + "," + values[i]);
                        out.newLine();
                    }
                }
            }
        }

        public record Summary(int observations, long dropped, int minFps, int maxFps, long below100) {
            public boolean passes() { return observations > 0 && dropped == 0 && below100 == 0; }
        }
    }

    /** Bounded raw coverage trace; a final resident count alone cannot prove movement coverage. */
    public static final class CoverageRecorder {
        public record Observation(long elapsedNs,double x,double y,double z,long heapUsed,
                                  PreviewRenderer.Metrics metrics) {}
        public record Capture(List<Observation> observations,long dropped) {
            public void writeCsv(Path file) throws IOException {
                try(var out=Files.newBufferedWriter(file)) {
                    out.write("elapsed_ns,x,y,z,heap_used,radius_chunks,wanted,resident,drawn,gpu_bytes,pending_bytes,oldest_missing_ns,failed,resource_limit,upload_ns,gpu_peak_bytes,pending_peak_bytes,prefetch_ready,vanilla_ready_columns\n");
                    for(var row:observations) {
                        var m=row.metrics();
                        out.write(row.elapsedNs()+","+row.x()+","+row.y()+","+row.z()+","+row.heapUsed()+","+m.radiusChunks()+","+m.wanted()+","+m.resident()+","+m.drawn()+","+m.gpuBytes()+","+m.pendingBytes()+","+m.oldestMissingNanos()+","+m.failed()+","+m.resourceLimit()+","+m.uploadNanos()+","+m.gpuPeakBytes()+","+m.pendingPeakBytes()+","+m.prefetchReady()+","+m.vanillaReadyColumns()+"\n");
                    }
                }
            }
        }
        private final ArrayList<Observation> observations=new ArrayList<>();
        private long start,next,dropped;
        private boolean active;
        public void start(long now) { observations.clear(); start=next=now; dropped=0; active=true; }
        public void observe(long now,double x,double y,double z,PreviewRenderer.Metrics metrics) {
            if(!active || now<next) return;
            next=now+100_000_000L;
            if(observations.size()==36_000) { dropped++; return; }
            var runtime=Runtime.getRuntime();
            observations.add(new Observation(now-start,x,y,z,runtime.totalMemory()-runtime.freeMemory(),metrics));
        }
        public Capture stop() { active=false; return new Capture(List.copyOf(observations),dropped); }
    }

    /** Snapshot at client startup: later development builds cannot relabel a live run. */
    public record BuildIdentity(String version,String sourceSha256) {
        public static final BuildIdentity CURRENT=read();
        private static BuildIdentity read() {
            try(var stream=BuildIdentity.class.getResourceAsStream("/faraway-build.json")) {
                if(stream==null) throw new IllegalStateException("Missing generated FarAway build identity");
                var identity=new Gson().fromJson(new InputStreamReader(stream,StandardCharsets.UTF_8),BuildIdentity.class);
                if(identity==null || identity.version()==null || identity.sourceSha256()==null || !identity.sourceSha256().matches("[a-f0-9]{64}"))
                    throw new IllegalStateException("Invalid FarAway build identity");
                return identity;
            } catch(java.io.IOException e) { throw new IllegalStateException("Cannot read FarAway build identity",e); }
        }
    }
}
