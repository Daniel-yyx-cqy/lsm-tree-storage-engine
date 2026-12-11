# Java LSM-Tree 存储引擎

一个嵌入式键值存储引擎，提供字节数组的 `put` 和 `get`。本仓库延续 EvanMi 的课程实现，主要改动集中在持续写入时的刷盘背压、分层归并的版本选择和 SSTable 的文件同步。[课程代码基线](https://github.com/EvanMi/lsm-tree-course/tree/3caed3c23f940fc02c25776ec219c8034f7a0358) · [按天划分的课程版本](https://github.com/EvanMi/lsm-tree-course/tags) · [配套视频](https://www.bilibili.com/video/BV1tb421q7Ry/)

## 数据怎样写入和读出

- **写入**。先追加并同步 WAL，再更新跳表 MemTable。当前 WAL 空间不足时轮转内存表，由后台将旧表写成 L0 SSTable。
- **查询**。依次查活跃表、从新到旧的只读表和 L0 文件。更深层按键范围定位文件，再利用块索引与 Bloom Filter 筛选数据块。
- **重开**。根据 SSTable 文件名恢复层级，并按序处理保留的 WAL。入口位于 [Tree.java](src/main/java/com/yumi/lsm/Tree.java)。

## 改动与验证

| 改动 | 原因与实现 |
| --- | --- |
| 刷盘背压 | 旧实现中，前台可能持有写锁等待入队，后台却需要同一把锁完成清理。现在在追加 WAL 前检查待刷盘表的数量，到达阈值就通过 Condition 释放锁等待，后台清理后通知写线程。 |
| 多版本归并 | 每份输入 SSTable 使用一个按块读取的游标。优先队列按键和文件优先级排序，同键只保留读取路径可见的最新值。[三个归并回归场景](src/test/java/com/yumi/lsm/CompactionVersionTest.java) |
| 文件同步 | 数据、过滤器、索引和文件尾写完后统一同步 SSTable。WAL 保持逐条同步，并在写入前检查单条记录能否装入完整日志文件。[SSTable 写入](src/main/java/com/yumi/lsm/sst/SstWriter.java) · [WAL 写入](src/main/java/com/yumi/lsm/wal/WalWriter.java) |

## 构建与运行测试

已在 JDK 21、Maven 3 和 macOS 环境下构建。首次运行需要从 Maven Central 获取依赖。

快速验证同层覆盖、跨层覆盖及跨块归并：

```sh
mvn -Dtest=CompactionVersionTest test
```

运行持续写入用例：

```sh
mvn -Dtest=Tree10000000LargeValueTest test
```

该用例在独立临时目录中连续写入 1,000 万条记录，正常关闭并重新打开引擎，再按固定随机种子抽查 1,000 次并逐值比对。[压力用例源码](src/test/java/com/yumi/lsm/Tree10000000LargeValueTest.java)

运行全部测试并生成 JAR：

```sh
mvn clean verify
```

部分早期测试会清理固定的 `/tmp/yumi` 目录或写入 `/tmp/ff.txt`。完整构建宜在一次性的开发环境或 CI 工作节点运行。历史完整构建记录为 34 项测试通过。
