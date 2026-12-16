/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.spark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hbase.HBaseClassTestRule;
import org.apache.hadoop.hbase.HBaseTestingUtility;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.hadoop.hbase.client.Put;
import org.apache.hadoop.hbase.client.Result;
import org.apache.hadoop.hbase.client.Scan;
import org.apache.hadoop.hbase.client.Table;
import org.apache.hadoop.hbase.io.ImmutableBytesWritable;
import org.apache.hadoop.hbase.mapreduce.TableSnapshotInputFormatImpl;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.hbase.testclassification.MiscTests;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.hbase.util.RegionSplitter;
import org.apache.spark.SparkConf;
import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.api.java.JavaSparkContext;
import org.apache.spark.rdd.NewHadoopRDD;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import scala.Tuple2;

@Category({ MiscTests.class, MediumTests.class })
public class TestHBaseSnapshotRDD {
  @ClassRule
  public static final HBaseClassTestRule TIMEOUT =
    HBaseClassTestRule.forClass(TestHBaseSnapshotRDD.class);

  private static final HBaseTestingUtility TEST_UTIL = new HBaseTestingUtility();
  private static final TableName TABLE = TableName.valueOf("snapshot_source");
  private static final String SNAPSHOT = "spark_snapshot";
  private static final byte[] FAMILY = Bytes.toBytes("f");
  private static final byte[] QUALIFIER = Bytes.toBytes("q");
  private static Path staging;
  private static Path unrelated;
  private static Path customRoot;
  private static JavaSparkContext jsc;
  private static JavaHBaseContext context;

  @BeforeClass
  public static void beforeClass() throws Exception {
    TEST_UTIL.startMiniCluster();
    try (
      Table table =
        TEST_UTIL.createTable(TABLE, new byte[][] { FAMILY }, new byte[][] { Bytes.toBytes("m") });
      Admin admin = TEST_UTIL.getConnection().getAdmin()) {
      table.put(Arrays.asList(put("a"), put("l"), put("m"), put("z")));
      admin.snapshot(SNAPSHOT, TABLE);
      table.put(put("n"));
    }
    SparkConf sparkConf = new SparkConf().setMaster("local[2]").setAppName("TestHBaseSnapshotRDD")
      .set("spark.ui.enabled", "false").set("spark.hadoopRDD.ignoreEmptySplits", "true");
    jsc = new JavaSparkContext(sparkConf);
    Configuration clusterConf = new Configuration(TEST_UTIL.getConfiguration());
    clusterConf.setBoolean(TableSnapshotInputFormatImpl.SNAPSHOT_INPUTFORMAT_LOCALITY_ENABLED_KEY,
      true);
    clusterConf.setBoolean(TableSnapshotInputFormatImpl.SNAPSHOT_INPUTFORMAT_SCAN_METRICS_ENABLED,
      true);
    staging = new Path(TEST_UTIL.getDataTestDirOnTestFS().getParent(), "snapshot-staging");
    clusterConf.set(HConstants.TEMPORARY_FS_DIRECTORY_KEY, staging.toString());
    unrelated = new Path(staging, "snapshot-scan/another-application");
    FileSystem fs = staging.getFileSystem(clusterConf);
    fs.mkdirs(unrelated);
    customRoot = new Path(staging.getParent(), "custom-restore");
    fs.mkdirs(new Path(customRoot, "keep"));
    context = new JavaHBaseContext(jsc, clusterConf);
    assertEquals(1, fs.listStatus(unrelated.getParent()).length);
  }

  @AfterClass
  public static void afterClass() throws Exception {
    try {
      if (jsc != null) {
        jsc.close();
        if (unrelated != null) {
          FileSystem fs = staging.getFileSystem(TEST_UTIL.getConfiguration());
          assertTrue(fs.exists(unrelated));
          assertTrue(fs.exists(new Path(customRoot, "keep")));
          assertEquals(1, fs.listStatus(customRoot).length);
          assertEquals(1, fs.listStatus(unrelated.getParent()).length);
        }
      }
    } finally {
      try {
        TEST_UTIL.shutdownMiniCluster();
      } finally {
        TEST_UTIL.cleanupTestDir();
      }
    }
  }

  @Test
  public void readsSnapshotWithRowBoundsAndIgnoresLaterWrites() throws IOException {
    Scan scan = new Scan().withStartRow(Bytes.toBytes("l")).withStopRow(Bytes.toBytes("z"));
    JavaRDD<Tuple2<ImmutableBytesWritable, Result>> rows = context.hbaseSnapshotRDD(SNAPSHOT, scan);
    assertEquals(Arrays.asList("l=value-l", "m=value-m"), keyValues(rows));
  }

  @Test
  public void readsEveryRowUsingMultipleSplitsPerRegion() throws IOException {
    JavaRDD<Tuple2<ImmutableBytesWritable, Result>> rows =
      context.hbaseSnapshotRDD(SNAPSHOT, new Scan(), new RegionSplitter.UniformSplit(), 2);
    assertEquals(4, rows.getNumPartitions());
    assertEquals(Arrays.asList("a=value-a", "l=value-l", "m=value-m", "z=value-z"),
      keyValues(rows));
  }

  @Test
  public void disablesLocalityAndScanMetricsOnlyForSnapshotReads() throws IOException {
    String locality = TableSnapshotInputFormatImpl.SNAPSHOT_INPUTFORMAT_LOCALITY_ENABLED_KEY;
    String metrics = TableSnapshotInputFormatImpl.SNAPSHOT_INPUTFORMAT_SCAN_METRICS_ENABLED;
    Configuration clusterConf = context.config();
    JavaRDD<Tuple2<ImmutableBytesWritable, Result>> rows =
      context.hbaseSnapshotRDD(SNAPSHOT, new Scan());
    Configuration readConf = ((NewHadoopRDD<?, ?>) rows.rdd()).getConf();

    assertFalse(readConf.getBoolean(locality, true));
    assertFalse(readConf.getBoolean(metrics, true));
    assertTrue(clusterConf.getBoolean(locality, false));
    assertTrue(clusterConf.getBoolean(metrics, false));
  }

  @Test
  public void rejectsMultipleSplitsWithoutAnAlgorithm() {
    assertThrows(IllegalArgumentException.class,
      () -> context.hbaseSnapshotRDD(SNAPSHOT, new Scan(), null, 2));
  }

  @Test
  public void isolatesReadsUntilApplicationEnd() throws IOException {
    FileSystem fs = staging.getFileSystem(context.config());
    Path parent = unrelated.getParent();
    JavaHBaseContext other = new JavaHBaseContext(jsc, new Configuration(context.config()));
    int before = fs.listStatus(parent).length;
    JavaRDD<Tuple2<ImmutableBytesWritable, Result>> first =
      other.hbaseSnapshotRDD(SNAPSHOT, new Scan());
    assertEquals(before + 1, fs.listStatus(parent).length);
    JavaRDD<Tuple2<ImmutableBytesWritable, Result>> second =
      other.hbaseSnapshotRDD(SNAPSHOT, new Scan());
    assertEquals(before + 1, fs.listStatus(parent).length);
    assertEquals(4L, second.count());
    assertEquals(4L, first.count());
    assertEquals(4L, first.count());
  }

  @Test
  public void snapshotRestoreDirOverridesStagingDirectory() throws IOException {
    Configuration conf = new Configuration(context.config());
    conf.set("hbase.spark.snapshot.restore.dir", customRoot.toString());
    FileSystem fs = staging.getFileSystem(conf);
    int before = fs.listStatus(unrelated.getParent()).length;
    JavaHBaseContext custom = new JavaHBaseContext(jsc, conf);
    assertEquals(4L, custom.hbaseSnapshotRDD(SNAPSHOT, new Scan()).count());
    assertEquals(1, fs.listStatus(customRoot,
      path -> path.getName().startsWith(jsc.sc().applicationId() + "-")).length);
    assertEquals(before, fs.listStatus(unrelated.getParent()).length);
    assertEquals(staging.toString(), conf.get(HConstants.TEMPORARY_FS_DIRECTORY_KEY));
  }

  @Test
  public void usesDefaultStagingDirectory() throws IOException {
    Configuration conf = new Configuration(context.config());
    conf.unset(HConstants.TEMPORARY_FS_DIRECTORY_KEY);
    JavaHBaseContext defaults = new JavaHBaseContext(jsc, conf);
    assertEquals(4L, defaults.hbaseSnapshotRDD(SNAPSHOT, new Scan()).count());
    Path parent = new Path(HConstants.DEFAULT_TEMPORARY_HDFS_DIRECTORY, "snapshot-scan");
    assertEquals(1, parent.getFileSystem(conf).listStatus(parent).length);
  }

  private static Put put(String row) {
    return new Put(Bytes.toBytes(row)).addColumn(FAMILY, QUALIFIER, Bytes.toBytes("value-" + row));
  }

  private static List<String> keyValues(JavaRDD<Tuple2<ImmutableBytesWritable, Result>> rows) {
    return rows
      .map(row -> Bytes.toString(row._1().copyBytes()) + "="
        + Bytes.toString(row._2().getValue(FAMILY, QUALIFIER)))
      .collect().stream().sorted().collect(Collectors.toList());
  }
}
