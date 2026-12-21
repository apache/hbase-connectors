<!---
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Apache HBase&trade; Spark Connector

## Spark, Scala and Configurable Options

To generate an artifact for a different [Spark version](https://mvnrepository.com/artifact/org.apache.spark/spark-core) and/or [Scala version](https://www.scala-lang.org/download/all.html),
[Hadoop version](https://mvnrepository.com/artifact/org.apache.hadoop/hadoop-core), or [HBase version](https://mvnrepository.com/artifact/org.apache.hbase/hbase), pass command-line options as follows (changing version numbers appropriately):

```
$ mvn -Dspark.version=3.1.2 -Dscala.version=2.12.10 -Dhadoop-three.version=3.2.0 -Dscala.binary.version=2.12 -Dhbase.version=2.4.8 clean install
```

## Java batch API on Spark 4

Spark 4 applications can use `org.apache.hbase.connectors.spark:hbase-spark4`
(Scala 2.13, JDK 17+) and `org.apache.hadoop.hbase.spark.JavaHBaseContext`.
The batch API retains the Spark 3 Java method signatures, including `scala.Tuple2`
callback arguments. Applications must recompile against the Spark 4 dependencies.
Java callers use Spark's Java function interfaces and `java.util.Iterator` without
supplying Scala collection conversions or ClassTags.

For example, with an existing table `example` and column family `cf`:

```java
import java.util.Arrays;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Get;
import org.apache.hadoop.hbase.client.Put;
import org.apache.hadoop.hbase.spark.JavaHBaseContext;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.api.java.JavaSparkContext;

public class JavaHBaseBatchExample {
  public static void main(String[] args) {
    try (JavaSparkContext jsc = new JavaSparkContext(
        new SparkConf().setAppName("JavaHBaseBatchExample"))) {
      JavaHBaseContext context = new JavaHBaseContext(jsc, HBaseConfiguration.create());
      TableName table = TableName.valueOf("example");
      byte[] family = Bytes.toBytes("cf");
      byte[] qualifier = Bytes.toBytes("value");
      JavaRDD<String> keys = jsc.parallelize(Arrays.asList("row1", "row2"));
      context.bulkPut(keys, table, key -> new Put(Bytes.toBytes(key))
          .addColumn(family, qualifier, Bytes.toBytes("hello " + key)));
      JavaRDD<String> values = context.bulkGet(table, 100, keys,
          key -> new Get(Bytes.toBytes(key)),
          result -> Bytes.toString(result.getValue(family, qualifier)));
      System.out.println(values.collect());
    }
  }
}
```

`foreachPartition` and `mapPartitions` supply a connector-managed Connection:
callbacks must close the Tables, scanners and mutators they create, while leaving
that Connection open. Both `hbaseRDD` scan overloads and the `bulkDelete` API are
also available. `bulkLoad` and `bulkLoadThinRows` generate staging HFiles; callers
must subsequently import them, for example with `LoadIncrementalHFiles.doBulkLoad`.
For `bulkLoadThinRows`, each input record must contain all cells for its row key,
and each row key must occur only once. Legacy DStream wrappers are not included.

## Reading an HBase snapshot

With Spark 3 or Spark 4, call the Scala or Java `hbaseSnapshotRDD` API to scan
an existing snapshot directly from the filesystem. For example, in Scala:

```scala
import org.apache.hadoop.hbase.client.Scan

val rows = hbaseContext.hbaseSnapshotRDD("daily_snapshot", new Scan())
val count = rows.count()
```

The driver prepares restore data when you create the RDD. The driver and executors
need read access to the snapshot and referenced HFiles. Set
`hbase.spark.snapshot.restore.dir` in the HBase configuration to choose a writable
base directory on the snapshot filesystem outside `hbase.rootdir`. For example,
when using Spark's Hadoop configuration, pass
`--conf spark.hadoop.hbase.spark.snapshot.restore.dir=/tmp/snapshot-scan`.

By default, the connector uses `snapshot-scan` under `hbase.fs.tmp.dir`, which
defaults to `/user/<user.name>/hbase-staging`. Each HBase context creates its
own subdirectory directly under the selected base. The connector removes only
that subdirectory when the Spark application ends. An abrupt driver exit may
leave restore data behind.

The default uses one split per region. The overload that accepts a split
algorithm and a split count lets you change that parallelism.
Snapshot scans disable HBase block-locality discovery and scan metrics for that
read.

## Configuration and Installation
**Client-side** (Spark) configuration:
- The HBase configuration file `hbase-site.xml` should be made available to Spark, it can be copied to `$SPARK_CONF_DIR` (default is $SPARK_HOME/conf`)

**Server-side** (HBase region servers) configuration:
- The following jars need to be in the CLASSPATH of the HBase region servers:
  - scala-library, hbase-spark, and hbase-spark-protocol-shaded.
- The server-side configuration is needed for column filter pushdown
  - if you cannot perform the server-side configuration, consider using `.option("hbase.spark.pushdown.columnfilter", false)`
- The Scala library version must match the Scala version (2.11 or 2.12) used for compiling the connector.

## Composite row keys in Spark 4

Spark 4 encodes and decodes composite row keys in the order the key fields
appear in `hbase.columns.mapping`. Adding a non-key column preserves that order.

Spark 3 can encode the same mapping in a different order. Reusing it in
Spark 4 can swap field values on reads and cause writes to create a second
row or update the wrong row.

Before using Spark 4 with an existing table, compare the HBase row key bytes
of known records with their field values. For example, if `p=left` and
`a=right` were stored as `right\x00left`, use `"rowkey": "a:p"` in a JSON
catalog. Keep the original field types and non-key column mappings.

```json
{
  "table": {"namespace": "default", "name": "example"},
  "rowkey": "a:p",
  "columns": {
    "p": {"cf": "rowkey", "col": "p", "type": "string"},
    "a": {"cf": "rowkey", "col": "a", "type": "string"},
    "v": {"cf": "f", "col": "v", "type": "string"}
  }
}
```

Use the same `catalog` option for all readers and writers, including Spark 3
jobs that share the table. Remove `hbase.table` and `hbase.columns.mapping`.
Setting `hbase.table` triggers legacy conversion and overrides the catalog.
A single catalog cannot handle mixed key orders or recover missing field
boundaries. Reconcile such rows separately before migrating.

## Predicate pushdown limits

Spark 3 and Spark 4 evaluate predicates in Spark when the connector cannot safely
encode both the comparison and any row-key bounds. This includes comparisons on
date, timestamp, decimal, floating-point, Avro and custom-SerDes fields, and range
comparisons on byte fields. A compound AND or OR is accepted only when both sides
are supported; a residual predicate never supplies row-key bounds.

Range comparisons are supported only with the exact built-in `NaiveEncoder`.
Custom encoders, including subclasses of `NaiveEncoder`, may change comparison
tags or range encoding, so their range predicates stay in Spark. Equality, string
prefix and NULL checks are checked separately. Disabling
`hbase.spark.pushdown.columnfilter` retains safe row-key pruning.

For Boolean columns, readers treat a nonzero first byte as true. With the built-in
`NaiveEncoder` and single-version reads, the connector uses `>= 0x01` for true
and `< 0x01` for false. It skips older versions of each qualifier so that the
filter sees the same value as Spark. Spark rechecks the original predicate
and treats empty cells as NULL. Boolean row-key comparisons stay in Spark
because a single lookup for `0xff` would miss other encodings of true.

In Spark 3, NULL checks in residual predicates prevent qualifier pruning for
Scan and Get operations. Scans with NULL checks or a server-side SQL filter
disable cell batching (`hbase.spark.query.batchsize`) so predicates can see
complete rows. A message is logged at INFO when a positive batch size is ignored.

Spark 4 Scan and Get operations read all visible cells to preserve sparse rows
with missing projected qualifiers, at the cost of reading additional data.
Spark 4 scans ignore `hbase.spark.query.batchsize` so each result is a complete row.

The SQL pushdown filter declares that it needs complete rows, including when
scanner limits or PREAD switching would otherwise produce partial results.
Deploy the updated pushdown filter on the RegionServers as well.
