package com.yumi.lsm;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static java.nio.charset.StandardCharsets.UTF_8;

public class Tree10000000LargeValueTest {
    private static final int RECORD_COUNT = 10_000_000;

    @TempDir
    Path directory;

    @Test
    public void writesTenMillionRecordsAndReadsTheirValuesAfterReopen() {
        String ww = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" +
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

        String workDir = directory.toString();
        Tree writer = new Tree(Config.newConfig(workDir));
        try {
            for (int i = 0; i < RECORD_COUNT; i++) {
                writer.put(key(i), (i + ww).getBytes(UTF_8));
                if ((i + 1) % 100_000 == 0) {
                    System.out.println("Written " + (i + 1) + " records");
                }
            }
        } finally {
            writer.close();
        }

        Tree reader = new Tree(Config.newConfig(workDir));
        try {
            Random random = new Random(0);
            List<byte[]> keys = new ArrayList<>();
            List<byte[]> expected = new ArrayList<>();
            for (int sample = 0; sample < 1_000; sample++) {
                int i = random.nextInt(RECORD_COUNT);
                byte[] key = key(i);
                byte[] value = (i + ww).getBytes(UTF_8);
                Assertions.assertArrayEquals(value, reader.get(key), "record " + i);
                keys.add(key);
                expected.add(value);
            }
            List<byte[]> batch = reader.multiGet(keys);
            Assertions.assertEquals(keys.size(), batch.size());
            for (int sample = 0; sample < keys.size(); sample++) {
                Assertions.assertArrayEquals(expected.get(sample), batch.get(sample), "batch position " + sample);
            }
        } finally {
            reader.close();
        }
    }

    private byte[] key(int i) {
        return ("testKey" + i).getBytes(UTF_8);
    }
}
