package com.yumi.lsm;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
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
            for (int sample = 0; sample < 1_000; sample++) {
                int i = random.nextInt(RECORD_COUNT);
                Assertions.assertArrayEquals((i + ww).getBytes(UTF_8), reader.get(key(i)), "record " + i);
            }
        } finally {
            reader.close();
        }
    }

    private byte[] key(int i) {
        return ("testKey" + i).getBytes(UTF_8);
    }
}
