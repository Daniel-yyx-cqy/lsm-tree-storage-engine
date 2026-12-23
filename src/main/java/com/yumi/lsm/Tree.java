package com.yumi.lsm;

import com.yumi.lsm.filter.BitsArray;
import com.yumi.lsm.memtable.MemTable;
import com.yumi.lsm.sst.Index;
import com.yumi.lsm.sst.Node;
import com.yumi.lsm.sst.SstReader;
import com.yumi.lsm.sst.SstWriter;
import com.yumi.lsm.util.AllUtils;
import com.yumi.lsm.util.Kv;
import com.yumi.lsm.wal.WalReader;
import com.yumi.lsm.wal.WalWriter;
import org.jctools.queues.SpscArrayQueue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class Tree {
    private static final int MAX_PENDING_FLUSHES = 500;
    private final ExecutorService poolService = Executors.newSingleThreadExecutor();
    private Config config;
    private final ReentrantReadWriteLock dataLock = new ReentrantReadWriteLock();
    private final Condition flushCompleted = dataLock.writeLock().newCondition();
    private Exception backgroundFailure;
    private int memTableIndex = 0;
    private WalWriter walWriter;
    private MemTable memTable;
    private List<MemTableCompactItem> readOnlyMemTableList = new ArrayList<>();
    private List<List<Node>> nodes;
    private ReentrantReadWriteLock[] levelLocks;

    private final ConcurrentLinkedQueue<MemTableCompactItem> memCompactQueue = new ConcurrentLinkedQueue<>();
    private SpscArrayQueue<Integer> levelCompactQueue = new SpscArrayQueue<>(200);
    private AtomicBoolean stop = new AtomicBoolean(false);
    private AtomicInteger[] levelToSeq;

    public Tree(Config config) {
        this.config = config;
        this.nodes = new ArrayList<>();
        this.levelToSeq = new AtomicInteger[config.getMaxLevel()];
        for (int i = 0; i < levelToSeq.length; i++) {
            levelToSeq[i] = new AtomicInteger(0);
        }
        for (int i = 0; i < config.getMaxLevel(); i++) {
            nodes.add(new ArrayList<>());
        }
        this.levelLocks = new ReentrantReadWriteLock[config.getMaxLevel()];
        for (int i = 0; i < levelLocks.length; i++) {
            levelLocks[i] = new ReentrantReadWriteLock();
        }
        //加载文件
        // TODO: by yumi -> 加载过程中是否要考虑文件损坏问题，如何解决
        constructTree(); //加载sst文件
        constructMemTable(); //恢复mem table
        // TODO: by yumi -> 当前只有一个线程用来压缩数据，是否考虑每层一个线程?
        poolService.submit(this::doBackendTask);
        Runtime.getRuntime().addShutdownHook(new Thread(this::close));
    }

    private void constructMemTable() {
        File dir = new File(config.getDir() + File.separator + "walfile");
        if (!dir.exists() || !dir.isDirectory()) {
            throw new IllegalStateException("非法的wal文件夹");
        }
        File[] wals = dir.listFiles(f -> f.isFile() && f.getName().endsWith(".wal"));
        if (wals == null || wals.length == 0) {
            newMemTable(config.getWalFileSize());
        } else {
            restoreMemTable(wals);
        }
    }

    private void restoreMemTable(File[] wals) {
        Arrays.sort(wals, (f1, f2) -> walFileToMemTableIndex(f1.getName()) - walFileToMemTableIndex(f2.getName()));
        for (int i = 0; i < wals.length; i++) {
            File wal = wals[i];
            String name = wal.getName();
            String file = config.getDir() + File.separator + "walfile" + File.separator + name;
            WalReader walReader = new WalReader(file);
            try {
                MemTable memTable = config.getMemTableConstructor().create();
                walReader.restoreMemTable(memTable);
                if (i == wals.length - 1) {
                    //i是最后一个，尝试作为活跃的mem table
                    this.memTableIndex = walFileToMemTableIndex(name);
                    try {
                        WalWriter walWriter = new WalWriter(file, config.getWalFileSize());
                        this.memTable = memTable;
                        this.walWriter = walWriter;
                    } catch (IllegalStateException e) {
                        addToReadonlyAndFireCompact(file, memTable);
                        this.memTableIndex++;
                        this.newMemTable(config.getWalFileSize());
                    }
                } else {
                    addToReadonlyAndFireCompact(file, memTable);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                walReader.close();
            }
        }
    }

    private void addToReadonlyAndFireCompact(String file, MemTable memTable) {
        MemTableCompactItem memTableCompactItem = new MemTableCompactItem(file, memTable);
        this.readOnlyMemTableList.add(memTableCompactItem);
        this.memCompactQueue.add(memTableCompactItem);
    }

    private int walFileToMemTableIndex(String name) {
        return Integer.valueOf(name.replaceAll(".wal",""));
    }

    private void constructTree() {
        File[] sstFiles = getSortedSstFiles();
        for (File sstFile : sstFiles) {
            loadNode(sstFile);
        }
    }

    private void loadNode(File sstFile) {
        String file = sstFile.getName();
        SstReader sstReader = new SstReader(file, config);
        Map<Integer, BitsArray> filterMap = sstReader.readFilter();
        Index[] indices = sstReader.readIndex();
        int size = sstReader.size();
        int[] levelSeqFromSSTFile = getLevelSeqFromSstFile(file);
        int level = levelSeqFromSSTFile[0];
        int seq = levelSeqFromSSTFile[1];
        this.insertNodeWithReader(level, seq, size, filterMap, indices, sstReader);
    }

    private File[] getSortedSstFiles() {
        File file = new File(config.getDir());
        if (!file.exists() || !file.isDirectory()) {
            throw new IllegalStateException("非法的文件夹参数");
        }
        File[] files = file.listFiles(item -> item.isFile() && item.getName().endsWith(".sst"));
        if (null == files || files.length == 0) {
            return new File[0];
        }
        Arrays.sort(files, (f1, f2) -> {
            int[] f1LevelSeqFromSstFile = getLevelSeqFromSstFile(f1.getName());
            int[] f2LevelSeqFromSstFile = getLevelSeqFromSstFile(f2.getName());
            if (f1LevelSeqFromSstFile[0] == f2LevelSeqFromSstFile[0]) {
                return f1LevelSeqFromSstFile[1] - f2LevelSeqFromSstFile[1];
            }
            return f1LevelSeqFromSstFile[0] - f2LevelSeqFromSstFile[0];
        });
        return files;
    }

    private int[] getLevelSeqFromSstFile(String sstFileName) {
        String localFileName = sstFileName.replaceAll(".sst", "");
        String[] split = localFileName.split("_");
        // 0 level 1 seq
        return new int[] {Integer.valueOf(split[0]), Integer.valueOf(split[1])};
    }

    public void remove(byte[] key) {
        // TODO: by yumi -> 实现删除功能
    }


    public void put(byte[] key, byte[] value) {
        ReentrantReadWriteLock.WriteLock lock = dataLock.writeLock();
        lock.lock();
        try {
            awaitFlushCapacity();
            if (!this.walWriter.canFitEmpty(key, value)) {
                throw new IllegalArgumentException("The record exceeds the WAL file capacity");
            }
            if (!this.walWriter.write(key, value)) {
                refreshMemTable();
                if (!this.walWriter.write(key, value)) {
                    throw new IllegalStateException("A fresh WAL could not fit an accepted record");
                }
            }
            this.memTable.put(key, value);
        } finally {
            lock.unlock();
        }
    }

    private void awaitFlushCapacity() {
        while (!stop.get() && backgroundFailure == null && readOnlyMemTableList.size() >= MAX_PENDING_FLUSHES) {
            try {
                flushCompleted.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for a memtable flush", e);
            }
        }
        if (stop.get()) {
            throw new IllegalStateException("The tree is closed");
        }
        if (backgroundFailure != null) {
            throw new IllegalStateException("The background storage task failed", backgroundFailure);
        }
    }

    private void refreshMemTable() {
        String oldWal = this.walFile();
        MemTable oldMemTable = this.memTable;
        this.walWriter.close();
        addToReadonlyAndFireCompact(oldWal, oldMemTable);
        this.memTableIndex++;
        this.newMemTable(this.config.getWalFileSize());
    }

    private void doBackendTask() {
        while (!stop.get()) {
            try {
                int processCnt = 0;
                for (int i = 0; i < 60; i++) {
                    MemTableCompactItem item = this.memCompactQueue.poll();
                    if (null != item) {
                        this.compactMemTable(item);
                        processCnt++;
                    } else {
                        break;
                    }
                }
                int lastLevel = -1;
                for (int i = 0; i < 30; i++) {
                    Integer level = this.levelCompactQueue.poll();
                    if (null != level) {
                        if (lastLevel == level) {
                            continue;
                        }
                        lastLevel = level;
                        this.compactLevel(level);
                        processCnt++;
                    } else {
                        break;
                    }
                }
                if (processCnt == 0) {
                    TimeUnit.MILLISECONDS.sleep(500);
                }
            } catch (Exception e) {
                ReentrantReadWriteLock.WriteLock lock = dataLock.writeLock();
                lock.lock();
                try {
                    backgroundFailure = e;
                    flushCompleted.signalAll();
                } finally {
                    lock.unlock();
                }
                return;
            }
        }
    }

    private void compactLevel(int level) {
        List<Node> pickedNodes = pickCompactNodes(level);
        if (pickedNodes.isEmpty()) {
            return;
        }
        int seq = levelToSeq[level + 1].get() + 1;
        SstWriter sstWriter = new SstWriter(sstFile(level + 1, seq), config);
        int sstLimit = config.getLevelSstSize(level + 1);
        try {
            PriorityQueue<CompactionCursor> queue = new PriorityQueue<>((first, second) -> {
                int byKey = AllUtils.compare(first.current().getKey(), second.current().getKey());
                return byKey != 0 ? byKey : Integer.compare(second.priority, first.priority);
            });
            // Input order is destination first, then source, with L0 oldest to newest.
            for (int priority = 0; priority < pickedNodes.size(); priority++) {
                CompactionCursor cursor = new CompactionCursor(pickedNodes.get(priority), priority);
                if (cursor.advance()) {
                    queue.add(cursor);
                }
            }
            while (!queue.isEmpty()) {
                if (sstWriter.size() > sstLimit) {
                    SstWriter.FinishRes finish = sstWriter.finish();
                    sstWriter.close();
                    this.insertNode(level + 1, seq, finish.getSize(), finish.getBlockToFilter(), finish.getIndices());
                    seq = this.levelToSeq[level + 1].get() + 1;
                    sstWriter = new SstWriter(this.sstFile(level + 1, seq), this.config);
                }

                Kv newest = queue.element().current();
                do {
                    CompactionCursor cursor = queue.remove();
                    if (cursor.advance()) {
                        queue.add(cursor);
                    }
                } while (!queue.isEmpty()
                        && AllUtils.compare(queue.element().current().getKey(), newest.getKey()) == 0);
                sstWriter.append(newest.getKey(), newest.getValue());
            }
            SstWriter.FinishRes finish = sstWriter.finish();
            this.insertNode(level + 1, seq, finish.getSize(), finish.getBlockToFilter(), finish.getIndices());
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            sstWriter.close();
        }
        removeNodes(level, pickedNodes);
        tryCompactSst(level + 1);
    }

    private static final class CompactionCursor {
        private final Node node;
        private final Index[] indices;
        private final int priority;
        private Kv[] entries = new Kv[0];
        private int blockIndex;
        private int entryIndex = -1;

        private CompactionCursor(Node node, int priority) {
            this.node = node;
            this.indices = node.indices();
            this.priority = priority;
        }

        private Kv current() {
            return entries[entryIndex];
        }

        private boolean advance() {
            entryIndex++;
            while (entryIndex >= entries.length) {
                if (blockIndex >= indices.length) {
                    return false;
                }
                Index next = indices[blockIndex++];
                entries = node.getRange(next.getBlockOffset(), next.getBlockSize());
                entryIndex = 0;
            }
            return true;
        }
    }

    private void removeNodes(int level, List<Node> pickedNodes) {
        // 从 lsm tree 的 nodes 中移除老节点
        for (int i = level + 1; i >= level; i--) {
            ReentrantReadWriteLock.WriteLock writeLock = this.levelLocks[i].writeLock();
            writeLock.lock();
            try {
                this.nodes.get(i).removeAll(pickedNodes);
            } finally {
                writeLock.unlock();
            }
        }
        // 销毁老节点，包括关闭 sst reader，并且删除节点对应 sst 磁盘文件
        for (Node pickedNode : pickedNodes) {
            pickedNode.destroy();
        }
    }


    private List<Node> pickCompactNodes(int level) {
        List<Node> levelNodes = nodes.get(level);
        if (levelNodes.isEmpty()) {
            return Collections.emptyList();
        }
        byte[] startKey, endKey;
        if (level == 0) {
            //全部合并
            startKey= levelNodes.get(0).start();
            endKey = levelNodes.get(0).end();
            for (int i = 1; i < levelNodes.size(); i++) {
                Node curNode = levelNodes.get(i);
                if (AllUtils.compare(curNode.start(), startKey) < 0) {
                    startKey = curNode.start();
                }
                if (AllUtils.compare(curNode.end(), endKey) > 0) {
                    endKey = curNode.end();
                }
            }
        } else {
            //高层有序，层数越多合并的文件越少
            startKey = levelNodes.get(0).start();
            int end = levelNodes.size() / (level + 1);
            endKey = levelNodes.get(end).end();
        }

        List<Node> pickedNodes = new ArrayList<>();
        for (int i = level + 1; i >= level; i--) {
            for (Node node : this.nodes.get(i)) {
                if (AllUtils.compare(endKey, node.start()) < 0 || AllUtils.compare(startKey, node.end()) > 0) {
                    continue;
                }
                // 所有范围有重叠的节点都追加到 list
                pickedNodes.add(node);
            }
        }
        return pickedNodes;
    }

    private void compactMemTable(MemTableCompactItem item) {
        flushMemTable(item.memTable);
        ReentrantReadWriteLock.WriteLock writeLock = this.dataLock.writeLock();
        writeLock.lock();
        try {
            readOnlyMemTableList.remove(item);
            new File(item.getWalFile()).delete();
            flushCompleted.signalAll();
        } finally {
            writeLock.unlock();
        }
    }

    private void flushMemTable(MemTable memTable) {
        int seq = levelToSeq[0].get() + 1;
        SstWriter sstWriter = new SstWriter(sstFile(0, seq), config);
        try {
            for (Kv kv : memTable.all()) {
                sstWriter.append(kv.getKey(), kv.getValue());
            }
            SstWriter.FinishRes finish = sstWriter.finish();
            //插入内存表示node
            insertNode(0, seq, finish.getSize(), finish.getBlockToFilter(), finish.getIndices());
            //尝试发起下一层的压缩
            tryCompactSst(0);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            sstWriter.close();
        }
    }

    private void tryCompactSst(int level) {
        if (level == this.nodes.size() - 1) {
            //最后一层不压缩
            return;
        }
        int size = 0;
        for (Node node : this.nodes.get(level)) {
            size += node.size();
        }
        if (size <= this.config.getLevelSstSize(level + 1)) {
            return;
        }
        boolean offer = this.levelCompactQueue.offer(level);
        if (!offer) {
            System.out.println("压缩文件正忙");
        }
    }

    private void insertNode(int level, int seq, int size, Map<Integer, BitsArray> blockToFilter, Index[] indices) {
        String file = sstFile(level, seq);
        SstReader sstReader = new SstReader(file, config);
        this.insertNodeWithReader(level, seq, size, blockToFilter, indices, sstReader);
    }

    private void insertNodeWithReader(int level, int seq, int size, Map<Integer, BitsArray> blockToFilter, Index[] indices, SstReader sstReader) {
        String file = sstFile(level, seq);
        this.levelToSeq[level].set(seq);
        Node newNode = new Node(config, file, sstReader, size, blockToFilter, indices);
        ReentrantReadWriteLock.WriteLock writeLock = this.levelLocks[level].writeLock();
        writeLock.lock();
        try {
            if (level == 0) {
                this.nodes.get(level).add(newNode);
            } else {
                List<Node> levelNodes = nodes.get(level);
                if (levelNodes.isEmpty()) {
                    levelNodes.add(newNode);
                } else {
                    int i = 0;
                    for (; i < levelNodes.size(); i++) {
                        if (AllUtils.compare(newNode.end(), levelNodes.get(i).start()) < 0) {
                            levelNodes.add(i, newNode);
                            break;
                        }
                    }
                    if (i == levelNodes.size()) {
                        levelNodes.add(newNode);
                    }
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            writeLock.unlock();
        }

    }

    private String sstFile(int level, int seq) {
        return level + "_" + seq + ".sst";
    }

    private void newMemTable(int size) {
        this.walWriter = new WalWriter(walFile(), size);
        this.memTable = this.config.getMemTableConstructor().create();
    }

    private String walFile() {
        return config.getDir() + File.separator + "walfile" + File.separator + this.memTableIndex + ".wal";
    }


    // Caller holds dataLock.readLock() during both active and frozen memtable reads.
    private byte[] getFromMemory(byte[] key) {
        Optional<byte[]> value = memTable.get(key);
        for (int i = readOnlyMemTableList.size() - 1; !value.isPresent() && i >= 0; i--) {
            value = readOnlyMemTableList.get(i).getMemTable().get(key);
        }
        return value.orElse(null);
    }

    /**
     * Returns a separate value copy per input position, or null where get would miss.
     * As with get, locks protect each level separately, not an atomic snapshot of the batch.
     */
    public List<byte[]> multiGet(List<byte[]> keys) {
        NavigableMap<byte[], byte[]> values = new TreeMap<>(AllUtils::compare);
        for (byte[] key : keys) {
            values.put(Objects.requireNonNull(key, "key"), null);
        }

        int missing = values.size();
        dataLock.readLock().lock();
        try {
            for (Map.Entry<byte[], byte[]> entry : values.entrySet()) {
                byte[] value = getFromMemory(entry.getKey());
                if (value != null) {
                    entry.setValue(value);
                    missing--;
                }
            }
        } finally {
            dataLock.readLock().unlock();
        }

        for (int level = 0; missing > 0 && level < nodes.size(); level++) {
            ReentrantReadWriteLock.ReadLock lock = levelLocks[level].readLock();
            lock.lock();
            try {
                List<Node> tables = nodes.get(level);
                if (level == 0) {
                    // L0 tables overlap. Newer files must get the first chance at each key.
                    for (int i = tables.size() - 1; missing > 0 && i >= 0; i--) {
                        missing -= tables.get(i).fillMissing(values);
                    }
                } else {
                    // Higher levels have disjoint ranges. Route once per touched table,
                    // including when keys inside that table's range are absent.
                    Node previous = null;
                    for (Map.Entry<byte[], byte[]> entry : values.entrySet()) {
                        byte[] key = entry.getKey();
                        if (entry.getValue() != null || (previous != null && AllUtils.compare(key, previous.end()) <= 0)) {
                            continue;
                        }
                        previous = levelBinarySearch(level, key, 0, tables.size() - 1).orElse(null);
                        if (previous != null) {
                            missing -= previous.fillMissing(values);
                        }
                    }
                }
            } finally {
                lock.unlock();
            }
        }
        List<byte[]> answers = new ArrayList<>(keys.size());
        for (byte[] key : keys) {
            byte[] value = values.get(key);
            answers.add(value == null ? null : value.clone());
        }
        return answers;
    }

    public byte[] get(byte[] key) {
        ReentrantReadWriteLock.ReadLock lock = this.dataLock.readLock();
        lock.lock();
        try {
            byte[] value = getFromMemory(key);
            if (value != null) {
                return value;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            lock.unlock();
        }
        //从新到旧0层的sst文件找
        ReentrantReadWriteLock.ReadLock level0Lock = this.levelLocks[0].readLock();
        level0Lock.lock();
        try {
            List<Node> level0Nodes = this.nodes.get(0);
            int level0Len = level0Nodes.size();
            for (int i = level0Len - 1; i >= 0; i--) {
                Node node = level0Nodes.get(i);
                Optional<byte[]> level0Opt = node.get(key);
                if (level0Opt.isPresent()) {
                    return level0Opt.get();
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            level0Lock.unlock();
        }
        //从1层开始，逐层寻找，可以二分查找
        for (int level = 1; level < this.nodes.size(); level++) {
            ReentrantReadWriteLock.ReadLock levelLock = this.levelLocks[level].readLock();
            levelLock.lock();
            try {
                Optional<Node> nodeOpt = this.levelBinarySearch(level, key, 0, this.nodes.get(level).size() - 1);
                if (!nodeOpt.isPresent()) {
                    continue;
                }
                Node node = nodeOpt.get();
                Optional<byte[]> valOpt = node.get(key);
                if (valOpt.isPresent()) {
                    return valOpt.get();
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                levelLock.unlock();
            }
        }
        return null;
    }

    private Optional<Node> levelBinarySearch(int level, byte[] key, int start, int end) {
        if (end < start) {
            return Optional.empty();
        }

        int mid = start + ((end - start) >> 1);
        List<Node> levelNodes = this.nodes.get(level);
        Node midNode = levelNodes.get(mid);

        if (AllUtils.compare(midNode.end(), key) >= 0 && AllUtils.compare(midNode.start(), key) <= 0) {
            return Optional.of(midNode);
        }

        if (AllUtils.compare(midNode.start(), key) > 0) {
            if (mid > 0 && AllUtils.compare(key, levelNodes.get(mid - 1).end()) > 0 || mid == 0) {
                return Optional.empty();
            } else {
                return this.levelBinarySearch(level, key, start, mid - 1);
            }
        }


        if (AllUtils.compare(midNode.end(), key) < 0) {
            if (mid < levelNodes.size() - 1 && AllUtils.compare(key, levelNodes.get(mid + 1).start()) < 0 || mid == levelNodes.size() - 1) {
                return Optional.empty();
            } else {
                return this.levelBinarySearch(level, key, mid + 1, end);
            }
        }
        return Optional.empty();
    }


    public void close() {
        if (stop.compareAndSet(false, true)) {
            ReentrantReadWriteLock.WriteLock lock = dataLock.writeLock();
            lock.lock();
            try {
                flushCompleted.signalAll();
                walWriter.close();
            } finally {
                lock.unlock();
            }
            ExecutorService poolToShutdown = this.poolService;
            poolToShutdown.shutdown();
            boolean shutdown = false;
            for (int i = 0; i < 3; i++) {
                System.out.println("waiting... " + System.currentTimeMillis());
                try {
                    shutdown = poolToShutdown.awaitTermination(30, TimeUnit.SECONDS);
                    if (shutdown) {
                        break;
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
            if (!shutdown) {
                System.out.println("force shutdown");
                poolToShutdown.shutdownNow();
                try {
                    if (!poolToShutdown.awaitTermination(30, TimeUnit.SECONDS)) {
                        System.out.printf("%s didn't terminate!%n", poolToShutdown);
                    }
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }

            for (List<Node> nodeArr : nodes) {
                for (Node node : nodeArr) {
                    node.close();
                }
            }
            config.getBlockBufferPool().destroy(5);
            System.out.println("bye!");
        }
    }

    public static class MemTableCompactItem {
        private final String walFile;
        private final MemTable memTable;

        public MemTableCompactItem(String walFile, MemTable memTable) {
            this.walFile = walFile;
            this.memTable = memTable;
        }

        public String getWalFile() {
            return walFile;
        }

        public MemTable getMemTable() {
            return memTable;
        }
    }
}
