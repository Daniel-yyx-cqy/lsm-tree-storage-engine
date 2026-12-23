package com.yumi.lsm.sst;

import com.yumi.lsm.Config;
import com.yumi.lsm.util.AllUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class BlockIndexTest {
    private static byte[] key(int prefix, long value) {
        byte[] bytes = new byte[prefix + 4];
        for (int i = bytes.length - 1; i >= prefix; i--) {
            bytes[i] = (byte) ((value & 255) - 128);
            value >>>= 8;
        }
        return bytes;
    }

    private static Index[] regular(int count, int prefix, long spacing) {
        Index[] blocks = new Index[count];
        for (int i = 0; i < count; i++) {
            blocks[i] = new Index();
            blocks[i].setLastKey(key(prefix, i * spacing));
        }
        return blocks;
    }

    private static void check(Index[] blocks, BlockIndex index, byte[] query) {
        int expected = 0;
        while (expected < blocks.length && AllUtils.compare(blocks[expected].getLastKey(), query) < 0) {
            expected++;
        }
        assertEquals(expected, index.lowerBound(query));
        assertEquals(expected, BlockIndex.binarySearch(blocks, query));
    }

    @Test
    void fallsBackOnSmallDuplicateSkewedAndUnsupportedKeys() {
        for (int count : new int[] {0, 1, 15, 16}) {
            Index[] blocks = regular(count, 0, 10);
            BlockIndex index = new BlockIndex(blocks);
            assertEquals(count == 16, index.usesInterpolation());
            for (int i = 0; i <= 160; i++) {
                check(blocks, index, key(0, i));
            }
            check(blocks, index, new byte[0]);
        }
        Index[] blocks = regular(32, 0, 16);
        for (byte[] middle : new byte[][] {key(0, 15 * 16), Arrays.copyOf(key(0, 256), 5)}) {
            blocks[16].setLastKey(middle);
            BlockIndex index = new BlockIndex(blocks);
            assertFalse(index.usesInterpolation());
            check(blocks, index, middle);
        }
        for (int i = 0; i < blocks.length; i++) {
            blocks[i].setLastKey(key(0, i * i));
        }
        assertFalse(new BlockIndex(blocks).usesInterpolation());
        blocks = regular(32, 1, 16);
        blocks[31].getLastKey()[0] = 1; // five variable bytes
        assertFalse(new BlockIndex(blocks).usesInterpolation());
    }

    @Test
    void verifiesBothNeighborsAndRejectsQueriesOutsideTheSharedPrefix() {
        Index[] blocks = regular(80, 48, 16);
        blocks[20].setLastKey(key(48, 20 * 16 + 9));
        blocks[40].setLastKey(key(48, 40 * 16 - 9));
        BlockIndex index = new BlockIndex(blocks);
        assertTrue(index.usesInterpolation());
        for (int i = 0; i <= 80 * 16; i++) {
            check(blocks, index, key(48, i));
        }
        byte[] query = key(48, 15 * 16);
        query[0] = -1;
        check(blocks, index, query);
        query[0] = 1;
        check(blocks, index, query);
        check(blocks, index, Arrays.copyOf(query, 17));
        check(blocks, index, Arrays.copyOf(blocks[79].getLastKey(), 53));
    }

    @Test
    void handlesAllFourSignedBytesWithoutIntOverflow() {
        Index[] blocks = regular(256, 0, 0x01010101L);
        BlockIndex index = new BlockIndex(blocks);
        assertTrue(index.usesInterpolation());
        Random random = new Random(2028);
        for (int i = 0; i < 10000; i++) {
            check(blocks, index, key(0, Integer.toUnsignedLong(random.nextInt())));
        }
        check(blocks, index, key(0, 0));
        check(blocks, index, key(0, 0xffffffffL));
    }

    @Test
    void agreesWithLinearScanOnVariableBinaryKeys() {
        Random random = new Random(42);
        TreeSet<byte[]> sorted = new TreeSet<>(AllUtils::compare);
        while (sorted.size() < 512) {
            byte[] key = new byte[1 + random.nextInt(24)];
            random.nextBytes(key);
            sorted.add(key);
        }
        Index[] blocks = regular(sorted.size(), 0, 1);
        int i = 0;
        for (byte[] key : sorted) {
            blocks[i++].setLastKey(key);
        }
        BlockIndex index = new BlockIndex(blocks);
        assertFalse(index.usesInterpolation());
        for (byte[] key : sorted) {
            check(blocks, index, key.clone());
        }
        for (i = 0; i < 3000; i++) {
            byte[] query = new byte[random.nextInt(30)];
            random.nextBytes(query);
            check(blocks, index, query);
        }
    }

    @Test
    void readsEveryRecordAndGapAfterReopeningCompressedTable(@TempDir Path dir) throws IOException {
        Config config = Config.newConfig(dir.toString(), c -> c.setSstDataBlockSize(66));
        String file = "reopen.sst";
        SstWriter writer = new SstWriter(file, config);
        SstWriter.FinishRes written;
        try {
            for (int i = 0; i < 260; i++) {
                writer.append(key(0, i * 2), key(12, i));
            }
            written = writer.finish();
        } finally {
            writer.close();
        }
        SstReader reader = new SstReader(file, config);
        try {
            Index[] blocks = reader.readIndex();
            assertEquals(130, blocks.length);
            assertArrayEquals(written.getIndices(), blocks);
            assertTrue(new BlockIndex(blocks).usesInterpolation());
            Node node = new Node(config, file, reader, reader.size(), reader.readFilter(), blocks);
            for (int i = 0; i < 260; i++) {
                assertArrayEquals(key(12, i), node.get(key(0, i * 2)).get());
                assertFalse(node.get(key(0, i * 2 + 1)).isPresent());
            }
        } finally {
            reader.close();
        }
    }
}
