# Java LSM-Tree 存储引擎

一个嵌入式键值存储引擎，支持字节数组写入 `put`、点查 `get` 和批量查询 `multiGet`。本仓库延续 EvanMi 的课程实现，主要改动集中在持续写入时的刷盘背压、分层归并的版本选择、SSTable 文件同步、块索引查找与批量读取。[课程代码基线](https://github.com/EvanMi/lsm-tree-course/tree/3caed3c23f940fc02c25776ec219c8034f7a0358) · [按天划分的课程版本](https://github.com/EvanMi/lsm-tree-course/tags) · [配套视频](https://www.bilibili.com/video/BV1tb421q7Ry/)

## 数据怎样写入和读出

- **写入**。先追加并同步 WAL，再更新跳表 MemTable。当前 WAL 空间不足时轮转内存表，由后台将旧表写成 L0 SSTable。
- **查询**。依次查活跃表、从新到旧的只读表和 L0 文件。更深层按键范围定位文件，再利用块索引与 Bloom Filter 筛选数据块。
- **批量查询**。调用 `Tree.multiGet(List<byte[]> keys)`，返回列表与输入逐个对应。相同键保留多个位置，命中值独立复制，未命中位置为 `null`。
- **重开**。根据 SSTable 文件名恢复层级，并按序处理保留的 WAL。入口位于 [Tree.java](src/main/java/com/yumi/lsm/Tree.java)。

## 改动与验证

| 改动 | 原因与实现 |
| --- | --- |
| 块索引定位 | 固定长度、间距足够规则的块边界采用一次插值，完整键校验失败时回退标准二分。变长键和偏斜分布直接用二分。[设计与 JMH 实测](docs/block-index.md) |
| 批量读块 | 同一批键按候选块合并读取。在每块 8 条记录的单表上查询 128 个不同的命中键，数据块读取和解码调用由 128 次降至 16 次。[接口语义与读块次数验证](docs/multi-get.md) |
| 刷盘背压 | 旧实现中，前台可能持有写锁等待入队，后台却需要同一把锁完成清理。现在在追加 WAL 前检查待刷盘表的数量，到达阈值就通过 Condition 释放锁等待，后台清理后通知写线程。 |
| 多版本归并 | 每份输入 SSTable 使用一个按块读取的游标。优先队列按键和文件优先级排序，同键只保留读取路径可见的最新值。[三个归并回归场景](src/test/java/com/yumi/lsm/CompactionVersionTest.java) |
| 文件同步 | 数据、过滤器、索引和文件尾写完后统一同步 SSTable。WAL 保持逐条同步，并在写入前检查单条记录能否装入完整日志文件。[SSTable 写入](src/main/java/com/yumi/lsm/sst/SstWriter.java) · [WAL 写入](src/main/java/com/yumi/lsm/wal/WalWriter.java) |

## 构建与运行测试

已在 JDK 21、Maven 3 和 macOS 环境下构建。首次运行需要从 Maven Central 获取依赖。

快速验证块定位、批量读取、跨层覆盖和跨块归并

```sh
mvn -Dtest=BlockIndexTest,MultiGetTest,NodeTest,CompactionVersionTest test
```

在 macOS 或 Linux 上单独运行块索引基准

```sh
./tools/benchmark-index.sh
```

实测 1,024 个等距块时，内存索引定位平均耗时由标准二分的 26.87 ns 降至 9.72 ns。变长键回退到二分，平均耗时 30.82 ns。上述数据只覆盖索引定位，不含数据块读取和解码。[五种分布与原始结果](docs/block-index.md)

运行持续写入用例

```sh
mvn -Dtest=Tree10000000LargeValueTest test
```

该用例在独立临时目录中连续写入 1,000 万条记录，正常关闭并重新打开引擎，按固定随机种子抽取 1,000 个位置，先逐键查询再执行一次批量查询，两次均逐项与原始写入值比对。[压力用例源码](src/test/java/com/yumi/lsm/Tree10000000LargeValueTest.java)

运行全部测试并生成 JAR

```sh
mvn clean verify
```

所有文件测试都使用独立临时目录。跳过千万条持续写入用例时，可用 `mvn '-Dtest=!Tree10000000LargeValueTest' verify` 运行其余测试并打包。
