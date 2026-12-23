package com.yumi.lsm.sst;

import com.yumi.lsm.Config;
import com.yumi.lsm.util.AllUtils;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** Only time the in-memory lookup. Build and reopen a real table before measurement. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 250, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 250, timeUnit = TimeUnit.MILLISECONDS)
public class BlockIndexBenchmark {
    @Param({"small83", "uniform", "longPrefix", "skewed", "variable"})
    public String shape;
    private Index[] blocks;
    private BlockIndex index;
    private final byte[][] queries = new byte[4096][];
    private int cursor;

    @Setup
    public void setup() throws IOException {
        int n = shape.equals("small83") ? 83 : 1024;
        Path dir = Files.createTempDirectory("lsm-index-");
        String file = "lookup.sst";
        try {
            // Fit exactly one record per block, including variable-length keys.
            int size = 12 + key(0, 0).length + 4 + 32;
            Config config = Config.newConfig(dir.toString(), c -> c.setSstDataBlockSize(size));
            SstWriter writer = new SstWriter(file, config);
            try {
                for (int i = 0; i < n; i++) {
                    writer.append(key(i, 0), new byte[32]);
                }
                writer.finish();
            } finally {
                writer.close();
            }
            SstReader reader = new SstReader(file, config);
            try {
                blocks = reader.readIndex();
            } finally {
                reader.close();
            }
        } finally {
            Files.deleteIfExists(dir.resolve(file));
            Files.deleteIfExists(dir.resolve("walfile"));
            Files.delete(dir);
        }
        index = new BlockIndex(blocks);
        if (blocks.length != n) {
            throw new AssertionError("Unexpected block count");
        }
        Random random = new Random(42);
        for (int j = 0; j < queries.length; j++) {
            int i = random.nextInt(n);
            int gap = j & 1;
            byte[] q = key(i, gap);
            int expected = i + gap;
            if (index.lowerBound(q) != expected || BlockIndex.binarySearch(blocks, q) != expected
                    || original(q, 0, n - 1) != expected) {
                throw new AssertionError("Different lower bounds");
            }
            queries[j] = q;
        }
    }

    private byte[] key(int i, int gap) {
        int pos = shape.equals("longPrefix") ? 48 : 0;
        int extra = shape.equals("variable") ? i % 4 : 0;
        byte[] bytes = new byte[pos + 4 + extra];
        int value = (shape.equals("skewed") ? i * i * 2 : i * 256) + gap;
        for (int j = pos + 3; j >= pos; j--) {
            bytes[j] = (byte) ((value & 255) - 128);
            value >>>= 8;
        }
        return bytes;
    }

    private byte[] next() {
        return queries[cursor++ & (queries.length - 1)];
    }

    @Benchmark
    public int adaptive() {
        return index.lowerBound(next());
    }

    @Benchmark
    public int binary() {
        return BlockIndex.binarySearch(blocks, next());
    }

    @Benchmark
    public int quarter() {
        return original(next(), 0, blocks.length - 1);
    }

    // Prior Node.binarySearchIndex, returning a position for all three variants.
    private int original(byte[] key, int lo, int hi) {
        if (lo == hi) {
            return AllUtils.compare(blocks[lo].getLastKey(), key) >= 0 ? lo : blocks.length;
        }
        int mid = lo + ((hi - lo) >> 2);
        return AllUtils.compare(blocks[mid].getLastKey(), key) < 0
                ? original(key, mid + 1, hi) : original(key, lo, mid);
    }
}
