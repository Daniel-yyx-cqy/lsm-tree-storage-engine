package com.yumi.lsm.sst;

import com.yumi.lsm.Config;
import com.yumi.lsm.filter.BitsArray;
import com.yumi.lsm.util.AllUtils;
import com.yumi.lsm.util.Kv;

import java.io.File;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;

public class Node {
    private Config config;
    private String file;
    //大小，单位byte
    private int size;
    private Map<Integer, BitsArray> blockToFilter;
    private final Index[] indices;
    private final BlockIndex blockIndex;
    private byte[] startKey;
    private byte[] endKey;

    private SstReader sstReader;

    public Node(Config config, String file, SstReader sstReader, int size,
                Map<Integer, BitsArray> blockToFilter, Index[] indices) {
        this.config = config;
        this.file = file;
        this.sstReader = sstReader;
        this.blockToFilter = blockToFilter;
        this.indices = indices;
        this.blockIndex = new BlockIndex(indices);
        this.size = size;

        this.startKey = this.sstReader.readData(indices[0].getBlockOffset(), indices()[0].getBlockSize())[0]
                .getKey();
        this.endKey = this.indices[this.indices.length - 1].getLastKey();
    }

    private Index candidateBlock(byte[] key) {
        int pos = blockIndex.lowerBound(key);
        if (pos == indices.length) {
            return null;
        }
        Index index = indices[pos];
        BitsArray bitsArray = blockToFilter.get(index.getBlockOffset());
        assert bitsArray != null;
        return config.getFilter().exist(key, bitsArray) ? index : null;
    }

    public Optional<byte[]> get(byte[] key) {
        Index index = candidateBlock(key);
        if (index == null) {
            return Optional.empty();
        }
        Kv[] kvs = sstReader.readData(index.getBlockOffset(), index.getBlockSize());
        return binarySearchKv(kvs, 0, kvs.length - 1, key);
    }

    /**
     * Fill only still-missing entries in a request ordered by AllUtils.compare.
     * Ordered keys make each block's matches contiguous, so one decoded block suffices.
     * Returns the number of newly resolved keys.
     */
    public int fillMissing(NavigableMap<byte[], byte[]> values) {
        int found = 0;
        Index current = null;
        Kv[] records = null;
        for (Map.Entry<byte[], byte[]> entry : values.subMap(startKey, true, endKey, true).entrySet()) {
            if (entry.getValue() != null) {
                continue;
            }
            Index candidate = candidateBlock(entry.getKey());
            if (candidate == null) {
                continue;
            }
            if (current != candidate) {
                current = candidate;
                records = sstReader.readData(current.getBlockOffset(), current.getBlockSize());
            }
            Optional<byte[]> value = binarySearchKv(records, 0, records.length - 1, entry.getKey());
            if (value.isPresent()) {
                entry.setValue(value.get());
                found++;
            }
        }
        return found;
    }

    private Optional<byte[]> binarySearchKv(Kv[] kvs, int l, int h, byte[] targetKey) {
        if (l > h) {
            return Optional.empty();
        }
        int mid = l + ((h - l) >> 1);
        byte[] midKey = kvs[mid].getKey();
        if (AllUtils.compare(midKey, targetKey) == 0) {
            return Optional.of(kvs[mid].getValue());
        } else if (AllUtils.compare(midKey, targetKey) < 0) {
            return binarySearchKv(kvs, mid + 1, h, targetKey);
        } else {
            return binarySearchKv(kvs, l, mid -1 , targetKey);
        }
    }

    public Kv[] getRange(int offset, int size) {
        return this.sstReader.readData(offset, size);
    }

    public int size() {
        return size;
    }

    public byte[] start() {
        return startKey;
    }

    public byte[] end() {
        return endKey;
    }

    public Index[] indices() {
        return indices;
    }

    //销毁，要删除对应的文件
    public void destroy() {
        this.close();
        new File(this.config.getDir() + File.separator + this.file).delete();
    }

    //关闭读流
    public void close() {
        this.sstReader.close();
    }


}
