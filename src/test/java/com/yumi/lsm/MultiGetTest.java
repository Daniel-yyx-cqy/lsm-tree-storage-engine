package com.yumi.lsm;

import com.yumi.lsm.filter.BitsArray;
import com.yumi.lsm.filter.LsmBloomFilter;
import com.yumi.lsm.memtable.SkipListMemTable;
import com.yumi.lsm.sst.Node;
import com.yumi.lsm.sst.SstReader;
import com.yumi.lsm.sst.SstWriter;
import com.yumi.lsm.util.AllUtils;
import com.yumi.lsm.util.Kv;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MultiGetTest {
    @TempDir
    Path directory;

    private Config config() {
        return Config.newConfig(directory.toString(), c -> {
            c.setSstDataBlockSize(112);
            c.setBlockBufferPoolSize(8);
            c.setMaxLevel(3);
        });
    }

    private static byte[] b(int value) {
        return new byte[]{(byte) value};
    }

    private static void write(Config config, String file, int from, int to, int version) throws IOException {
        SstWriter writer = new SstWriter(file, config);
        try {
            for (int i = from; i < to; i += 2) {
                writer.append(b(i), b(version));
            }
            writer.finish();
        } finally {
            writer.close();
        }
    }

    @Test
    void newestValueWinsAcrossOverlappingFilesAndWalReplay() throws Exception {
        Config config = config();
        write(config, "2_1.sst", -128, 128, 1);
        write(config, "1_1.sst", -98, -58, 2);
        write(config, "1_2.sst", 0, 64, 3);
        write(config, "0_1.sst", -42, 30, 4);
        write(config, "0_2.sst", -10, 16, 5);

        Tree tree = new Tree(config);
        try {
            tree.put(b(4), b(6));
            tree.put(b(3), new byte[0]);
            checkVersions(tree);
            assertTrue(tree.multiGet(Collections.emptyList()).isEmpty());
            assertThrows(NullPointerException.class, () -> tree.multiGet(Arrays.asList(b(4), null)));
        } finally {
            tree.close();
        }

        Tree reopened = new Tree(config());
        try {
            checkVersions(reopened);
        } finally {
            reopened.close();
        }
    }

    private static void checkVersions(Tree tree) {
        byte[] same = b(4);
        List<byte[]> keys = Arrays.asList(same, b(2), b(3), b(-40), b(-80), b(40), b(126),
                b(-127), b(4), b(2), same, new byte[]{126, 1});
        List<byte[]> result = tree.multiGet(keys);
        byte[][] expected = {b(6), b(5), new byte[0], b(4), b(2), b(3), b(1), null, b(6), b(5), b(6), null};
        assertArrayEquals(expected, result.toArray(new byte[0][]));
        result.get(0)[0] = 55;
        result.get(1)[0] = 55;
        assertArrayEquals(b(6), result.get(8));
        assertArrayEquals(b(6), result.get(10));
        assertArrayEquals(b(5), result.get(9));
        assertArrayEquals(b(6), tree.get(b(4)));

        List<byte[]> mixed = new ArrayList<>();
        for (int i = -128; i < 128; i++) {
            mixed.add(b(i));
            mixed.add(new byte[]{(byte) i, 0});
        }
        Collections.shuffle(mixed, new Random(42));
        List<byte[]> batch = tree.multiGet(mixed);
        assertEquals(mixed.size(), batch.size());
        for (int i = 0; i < mixed.size(); i++) {
            assertArrayEquals(tree.get(mixed.get(i)), batch.get(i), "position " + i);
        }
    }

    @Test
    void activeAndFrozenMemtablesWinWhileTheFirstFlushIsBlocked() throws Exception {
        CountDownLatch flushing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Config config = config();
        config.setSstSize(30); // WAL holds two 10-byte records and a four-byte end marker.
        config.setMemTableConstructor(() -> new SkipListMemTable() {
            @Override
            public List<Kv> all() {
                flushing.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("flush wait timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return super.all();
            }
        });
        Tree tree = new Tree(config);
        try {
            tree.put(b(1), b(1));
            tree.put(b(2), b(2));
            tree.put(b(1), b(3));
            tree.put(b(3), b(4));
            tree.put(b(3), b(5));
            assertTrue(flushing.await(10, TimeUnit.SECONDS));
            List<byte[]> result = tree.multiGet(Arrays.asList(b(1), b(2), b(3), b(4)));
            assertArrayEquals(new byte[][]{b(3), b(2), b(5), null}, result.toArray(new byte[0][]));
        } finally {
            release.countDown();
            tree.close();
        }
    }

    @Test
    void falsePositiveInANewerTableDoesNotMaskAnOlderValue() throws Exception {
        Config config = config();
        config.setFilter(new LsmBloomFilter() {
            @Override
            public boolean exist(byte[] key, BitsArray bits) {
                return true;
            }
        });
        write(config, "1_1.sst", 1, 4, 1);
        write(config, "0_1.sst", 0, 8, 2);
        Tree tree = new Tree(config);
        try {
            List<byte[]> answers = tree.multiGet(Arrays.asList(b(0), b(1), b(5)));
            assertArrayEquals(new byte[][]{b(2), b(1), null}, answers.toArray(new byte[0][]));
        } finally {
            tree.close();
        }
    }

    @Test
    void readsEachMatchingBlockOnceAndSkipsResolvedAndBloomNegativeKeys() throws Exception {
        Config config = config();
        String file = "0_1.sst";
        write(config, file, -128, 128, 1);
        CountingReader reader = new CountingReader(file, config);
        Node node = new Node(config, file, reader, reader.size(), reader.readFilter(), reader.readIndex());
        try {
            assertEquals(16, node.indices().length);
            reader.reads = 0; // Exclude the initial start-key lookup on opening the table.
            NavigableMap<byte[], byte[]> values = new TreeMap<>(AllUtils::compare);
            for (int i = -128; i < 128; i += 2) {
                assertArrayEquals(b(1), node.get(b(i)).get());
                values.put(b(i), null);
            }
            assertEquals(128, reader.reads);
            reader.reads = 0;
            assertEquals(128, node.fillMissing(values));
            assertEquals(16, reader.reads);
            values.values().forEach(value -> assertArrayEquals(b(1), value));

            reader.reads = 0;
            values.put(b(-127), null);
            assertEquals(0, node.fillMissing(values));
            assertNull(values.get(b(-127)));
            assertEquals(0, reader.reads);
        } finally {
            node.close();
            config.getBlockBufferPool().destroy(5);
        }
    }

    private static final class CountingReader extends SstReader {
        int reads;

        CountingReader(String file, Config config) {
            super(file, config);
        }

        @Override
        public Kv[] readData(int offset, int size) {
            reads++;
            return super.readData(offset, size);
        }
    }
}
