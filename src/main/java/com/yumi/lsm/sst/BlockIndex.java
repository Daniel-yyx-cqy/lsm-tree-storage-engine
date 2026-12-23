package com.yumi.lsm.sst;

import com.yumi.lsm.util.AllUtils;

/** Immutable search plan for the ordered block separators of a single SSTable. */
final class BlockIndex {
    private static final int MIN_BLOCKS = 16;
    private final Index[] blocks;
    private final int prefix;
    private final long first;
    private final long span;

    BlockIndex(Index[] blocks) {
        this.blocks = blocks;
        if (blocks.length >= MIN_BLOCKS) {
            byte[] low = blocks[0].getLastKey();
            byte[] high = blocks[blocks.length - 1].getLastKey();
            int common = AllUtils.sharedPrefixLen(low, high);
            int width = low.length - common;
            if (low.length == high.length && width > 0 && width <= 4) {
                long start = project(low, common);
                long range = project(high, common) - start;
                if (range > 0 && fits(blocks, common, start, range)) {
                    prefix = common;
                    first = start;
                    span = range;
                    return;
                }
            }
        }
        prefix = -1;
        first = span = 0;
    }

    // Reject unevenly spaced separators if the line through both endpoints
    // misses any block by more than one position. Compare without rounding.
    private static boolean fits(Index[] blocks, int prefix, long first, long span) {
        byte[] low = blocks[0].getLastKey();
        long previous = first;
        for (int i = 1; i < blocks.length; i++) {
            byte[] key = blocks[i].getLastKey();
            if (key.length != low.length || AllUtils.sharedPrefixLen(low, key) < prefix) {
                return false;
            }
            long value = project(key, prefix);
            long error = (value - first) * (blocks.length - 1) - i * span;
            if (value <= previous || Math.abs(error) > span) {
                return false;
            }
            previous = value;
        }
        return true;
    }

    // AllUtils.compare uses signed bytes. Shift each digit before packing it.
    private static long project(byte[] key, int prefix) {
        long value = 0;
        for (int i = prefix; i < key.length; i++) {
            value = (value << 8) | (key[i] + 128);
        }
        return value;
    }

    boolean usesInterpolation() {
        return prefix >= 0;
    }

    /** First separator >= key, or blocks.length if the key is above the last one. */
    int lowerBound(byte[] key) {
        if (usesInterpolation() && key.length == blocks[0].getLastKey().length) {
            long delta = project(key, prefix) - first;
            if (delta >= 0 && delta <= span) {
                // ceil(delta * (n - 1) / span). Four suffix bytes keep this in a long.
                int pos = (int) ((delta * (blocks.length - 1) + span - 1) / span);
                // Always verify against full keys, including queries with a different prefix.
                int cmp = AllUtils.compare(blocks[pos].getLastKey(), key);
                if (cmp == 0 || (cmp > 0 && (pos == 0
                        || AllUtils.compare(blocks[pos - 1].getLastKey(), key) < 0))) {
                    return pos;
                }
                if (cmp < 0 && (pos + 1 == blocks.length
                        || AllUtils.compare(blocks[pos + 1].getLastKey(), key) >= 0)) {
                    return pos + 1;
                }
            }
        }
        return binarySearch(blocks, key);
    }

    static int binarySearch(Index[] blocks, byte[] key) {
        int lo = 0;
        int hi = blocks.length;
        while (lo < hi) {
            int mid = lo + ((hi - lo) >>> 1);
            if (AllUtils.compare(blocks[mid].getLastKey(), key) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
