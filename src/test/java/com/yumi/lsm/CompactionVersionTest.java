package com.yumi.lsm;

import com.yumi.lsm.sst.SstWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class CompactionVersionTest {
    @TempDir
    Path directory;

    @Test
    void compactionPreservesNewestL0ValueAcrossRestart() throws Exception {
        Config config = openConfig();
        writeTable(config, "1_1.sst", "oldest");
        writeTable(config, "0_1.sst", "older");
        writeTable(config, "0_2.sst", "newest");

        Tree tree = new Tree(config);
        try {
            assertArrayEquals(bytes("newest"), tree.get(bytes("key")));
            compactLevel(tree, 0);
            assertArrayEquals(bytes("newest"), tree.get(bytes("key")));
        } finally {
            tree.close();
        }

        Tree reopened = new Tree(openConfig());
        try {
            assertArrayEquals(bytes("newest"), reopened.get(bytes("key")));
        } finally {
            reopened.close();
        }
    }

    @Test
    void compactionPreservesShallowerLevelValue() throws Exception {
        Config config = openConfig();
        writeTable(config, "2_1.sst", "older");
        writeTable(config, "1_1.sst", "newer");

        Tree tree = new Tree(config);
        try {
            assertArrayEquals(bytes("newer"), tree.get(bytes("key")));
            compactLevel(tree, 1);
            assertArrayEquals(bytes("newer"), tree.get(bytes("key")));
        } finally {
            tree.close();
        }
    }

    @Test
    void preservesUniqueAndUpdatedKeysAcrossDataBlocks() throws Exception {
        Config config = Config.newConfig(directory.toString(), settings -> {
            settings.setMaxLevel(3);
            settings.setSstDataBlockSize(96);
        });
        writeRange(config, "1_1.sst", 0, 15, "old");
        writeRange(config, "0_1.sst", 5, 20, "new");

        Tree tree = new Tree(config);
        try {
            compactLevel(tree, 0);
            for (int key = 0; key < 20; key++) {
                String value = key < 5 ? "old" : "new";
                assertArrayEquals(bytes(value + key), tree.get(numberedKey(key)), "key " + key);
            }
        } finally {
            tree.close();
        }
    }

    private static void writeRange(Config config, String filename, int start, int end, String value) throws Exception {
        SstWriter writer = new SstWriter(filename, config);
        try {
            for (int key = start; key < end; key++) {
                writer.append(numberedKey(key), bytes(value + key));
            }
            writer.finish();
        } finally {
            writer.close();
        }
    }

    private static byte[] numberedKey(int key) {
        return new byte[]{(byte) ('a' + key)};
    }

    private Config openConfig() {
        return Config.newConfig(directory.toString(), config -> config.setMaxLevel(3));
    }

    private static void writeTable(Config config, String file, String value) throws Exception {
        SstWriter writer = new SstWriter(file, config);
        try {
            writer.append(bytes("key"), bytes(value));
            writer.finish();
        } finally {
            writer.close();
        }
    }

    private static void compactLevel(Tree tree, int level) throws Exception {
        Method compact = Tree.class.getDeclaredMethod("compactLevel", int.class);
        compact.setAccessible(true);
        compact.invoke(tree, level);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(UTF_8);
    }
}
