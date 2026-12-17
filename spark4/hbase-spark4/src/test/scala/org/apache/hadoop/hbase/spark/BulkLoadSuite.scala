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
package org.apache.hadoop.hbase.spark

import java.io.File
import java.net.URI
import java.nio.file.Files
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.hbase.{CellUtil, HBaseTestingUtility, HConstants, TableName}
import org.apache.hadoop.hbase.client.{ConnectionFactory, Get}
import org.apache.hadoop.hbase.io.hfile.{CacheConfig, HFile}
import org.apache.hadoop.hbase.spark.HBaseRDDFunctions._
import org.apache.hadoop.hbase.tool.{BulkLoadHFiles, LoadIncrementalHFiles}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.{SparkConf, SparkContext}
import org.junit.rules.TemporaryFolder
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.scalatest.funsuite.AnyFunSuite

class BulkLoadSuite
    extends AnyFunSuite
    with BeforeAndAfterEach
    with BeforeAndAfterAll
    with Logging {
  @transient var sc: SparkContext = null
  var TEST_UTIL = new HBaseTestingUtility

  val tableName = "t1"
  val columnFamily1 = "f1"
  val columnFamily2 = "f2"
  val testFolder = new TemporaryFolder()

  override def beforeAll(): Unit = {
    TEST_UTIL.startMiniCluster()
    logInfo(" - minicluster started")

    try {
      TEST_UTIL.deleteTable(TableName.valueOf(tableName))
    } catch {
      case e: Exception =>
        logInfo(" - no table " + tableName + " found")
    }

    logInfo(" - created table")

    val sparkConf = new SparkConf()
      .setMaster("local[2]")
      .setAppName("BulkLoadSuite")
      .set("spark.hadoopRDD.ignoreEmptySplits", "false")
    sc = new SparkContext(sparkConf)
  }

  override def afterAll(): Unit = {
    logInfo("shutting down minicluster")
    TEST_UTIL.shutdownMiniCluster()
    logInfo(" - minicluster shut down")
    TEST_UTIL.cleanupTestDir()
    sc.stop()
  }

  test("Wide Row Bulk Load preserves mixed cell versions of the same column") {
    val name = TableName.valueOf("bulkLoadCellVersions")
    val row = Bytes.toBytes("row")
    val family = Bytes.toBytes("family")
    val qualifier = Bytes.toBytes("qualifier")
    val batchTimestamp = 3000000000L
    val newestTimestamp = 6000000000L
    val config = TEST_UTIL.getConfiguration
    val stagingPath = TEST_UTIL.getDataTestDirOnTestFS("bulkLoadCellVersions")
    val table = TEST_UTIL.createTable(name, family, 3)
    try {
      val input = sc.parallelize(
        Seq((Some(0L), "oldest"), (Some(newestTimestamp), "newest"), (None, "batch")),
        2)
      val hbaseContext = new HBaseContext(sc, config)
      hbaseContext.bulkLoad[(Option[Long], String)](
        input,
        name,
        {
          case (timestamp, value) =>
            val key = timestamp match {
              case Some(version) => new KeyFamilyQualifier(row, family, qualifier, version)
              case None => new KeyFamilyQualifier(row, family, qualifier)
            }
            Iterator.single((key, Bytes.toBytes(value)))
        },
        stagingPath.toString,
        nowTimeStamp = batchTimestamp)

      BulkLoadHFiles.create(config).bulkLoad(name, stagingPath)

      val result = table.get(new Get(row).addColumn(family, qualifier).readVersions(3))
      val versions = result
        .rawCells()
        .map(cell => (cell.getTimestamp, Bytes.toString(CellUtil.cloneValue(cell))))
      assert(
        versions.toSeq == Seq(
          (newestTimestamp, "newest"),
          (batchTimestamp, "batch"),
          (0L, "oldest")))
    } finally {
      table.close()
      TEST_UTIL.deleteTable(name)
      stagingPath.getFileSystem(config).delete(stagingPath, true)
    }
  }

  test("Staging dir: Test usage of staging dir on a separate filesystem") {
    val config = TEST_UTIL.getConfiguration

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)))

    // Test creates rdd with 2 column families and
    // write those to hfiles on local filesystem
    // using bulkLoad functionality. We don't check the load functionality
    // due the limitations of the HBase Minicluster

    val rdd = sc.parallelize(
      Array[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
        (
          Bytes.toBytes("1"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))

    val hbaseContext = new HBaseContext(sc, config)
    val uri = Files.createTempDirectory("tmpDirPrefix").toUri
    val stagingUri = new URI(uri + "staging_dir")
    val stagingFolder = new File(stagingUri)
    val fs = new Path(stagingUri.toString).getFileSystem(config)
    val conn = ConnectionFactory.createConnection(config)
    try {
      hbaseContext.bulkLoad[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
        rdd,
        TableName.valueOf(tableName),
        t => {
          val rowKey = t._1
          val family: Array[Byte] = t._2._1
          val qualifier = t._2._2
          val value: Array[Byte] = t._2._3

          val keyFamilyQualifier = new KeyFamilyQualifier(rowKey, family, qualifier)

          Seq((keyFamilyQualifier, value)).iterator
        },
        stagingUri.toString)

      assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 2)

    } finally {
      try {
        val admin = conn.getAdmin
        try {
          admin.disableTable(TableName.valueOf(tableName))
          admin.deleteTable(TableName.valueOf(tableName))
        } finally {
          admin.close()
        }
      } finally {
        conn.close()
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()

    }
  }

  test(
    "Wide Row Bulk Load: Test multi family and multi column tests " +
      "with all default HFile Configs.") {
    val config = TEST_UTIL.getConfiguration

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)))

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc.parallelize(
      Array[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
        (
          Bytes.toBytes("1"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo2.a"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("a"), Bytes.toBytes("foo2.b"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.c"))),
        (
          Bytes.toBytes("5"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    hbaseContext.bulkLoad[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
      rdd,
      TableName.valueOf(tableName),
      t => {
        val rowKey = t._1
        val family: Array[Byte] = t._2._1
        val qualifier = t._2._2
        val value: Array[Byte] = t._2._3

        val keyFamilyQualifier = new KeyFamilyQualifier(rowKey, family, qualifier)

        Seq((keyFamilyQualifier, value)).iterator
      },
      stagingFolder.getPath)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 2)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("b"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()

    }
  }

  test(
    "Wide Row Bulk Load: Test HBase client: Test Roll Over and " +
      "using an implicit call to bulk load") {
    val config = TEST_UTIL.getConfiguration

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)))

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc.parallelize(
      Array[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
        (
          Bytes.toBytes("1"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("foo2.b"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.a"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("c"), Bytes.toBytes("foo2.c"))),
        (
          Bytes.toBytes("5"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    rdd.hbaseBulkLoad(
      hbaseContext,
      TableName.valueOf(tableName),
      t => {
        val rowKey = t._1
        val family: Array[Byte] = t._2._1
        val qualifier = t._2._2
        val value = t._2._3

        val keyFamilyQualifier = new KeyFamilyQualifier(rowKey, family, qualifier)

        Seq((keyFamilyQualifier, value)).iterator
      },
      stagingFolder.getPath,
      new java.util.HashMap[Array[Byte], FamilyHFileWriteOptions],
      compactionExclude = false,
      20)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 1)

    assert(fs.listStatus(new Path(stagingFolder.getPath + "/f1")).length == 5)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("b"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("c"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()
    }
  }

  test(
    "Wide Row Bulk Load: Test multi family and multi column tests" +
      " with one column family with custom configs plus multi region") {
    val config = TEST_UTIL.getConfiguration

    val splitKeys: Array[Array[Byte]] = new Array[Array[Byte]](2)
    splitKeys(0) = Bytes.toBytes("2")
    splitKeys(1) = Bytes.toBytes("4")

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)),
      splitKeys)

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc.parallelize(
      Array[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
        (
          Bytes.toBytes("1"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo2.a"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("a"), Bytes.toBytes("foo2.b"))),
        (
          Bytes.toBytes("3"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.c"))),
        (
          Bytes.toBytes("5"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
        (
          Bytes.toBytes("4"),
          (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
        (
          Bytes.toBytes("2"),
          (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    val familyHBaseWriterOptions = new java.util.HashMap[Array[Byte], FamilyHFileWriteOptions]

    val f1Options = new FamilyHFileWriteOptions("GZ", "ROW", 128, "PREFIX")

    familyHBaseWriterOptions.put(Bytes.toBytes(columnFamily1), f1Options)

    hbaseContext.bulkLoad[(Array[Byte], (Array[Byte], Array[Byte], Array[Byte]))](
      rdd,
      TableName.valueOf(tableName),
      t => {
        val rowKey = t._1
        val family: Array[Byte] = t._2._1
        val qualifier = t._2._2
        val value = t._2._3

        val keyFamilyQualifier = new KeyFamilyQualifier(rowKey, family, qualifier)

        Seq((keyFamilyQualifier, value)).iterator
      },
      stagingFolder.getPath,
      familyHBaseWriterOptions,
      compactionExclude = false,
      HConstants.DEFAULT_MAX_FILE_SIZE)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 2)

    val f1FileList = fs.listStatus(new Path(stagingFolder.getPath + "/f1"))
    for (i <- 0 until f1FileList.length) {
      val reader =
        HFile.createReader(fs, f1FileList(i).getPath, new CacheConfig(config), true, config)
      assert(reader.getTrailer.getCompressionCodec().getName.equals("gz"))
      assert(reader.getDataBlockEncoding.name().equals("PREFIX"))
    }

    assert(3 == f1FileList.length)

    val f2FileList = fs.listStatus(new Path(stagingFolder.getPath + "/f2"))
    for (i <- 0 until f2FileList.length) {
      val reader =
        HFile.createReader(fs, f2FileList(i).getPath, new CacheConfig(config), true, config)
      assert(reader.getTrailer.getCompressionCodec().getName.equals("none"))
      assert(reader.getDataBlockEncoding.name().equals("NONE"))
    }

    assert(2 == f2FileList.length)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("b"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()

    }
  }

  test("Test partitioner") {

    var splitKeys: Array[Array[Byte]] = new Array[Array[Byte]](3)
    splitKeys(0) = Bytes.toBytes("")
    splitKeys(1) = Bytes.toBytes("3")
    splitKeys(2) = Bytes.toBytes("7")

    var partitioner = new BulkLoadPartitioner(splitKeys)

    assert(0 == partitioner.getPartition(Bytes.toBytes("")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("1")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("2")))
    assert(1 == partitioner.getPartition(Bytes.toBytes("3")))
    assert(1 == partitioner.getPartition(Bytes.toBytes("4")))
    assert(1 == partitioner.getPartition(Bytes.toBytes("6")))
    assert(2 == partitioner.getPartition(Bytes.toBytes("7")))
    assert(2 == partitioner.getPartition(Bytes.toBytes("8")))

    splitKeys = new Array[Array[Byte]](1)
    splitKeys(0) = Bytes.toBytes("")

    partitioner = new BulkLoadPartitioner(splitKeys)

    assert(0 == partitioner.getPartition(Bytes.toBytes("")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("1")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("2")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("3")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("4")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("6")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("7")))

    splitKeys = new Array[Array[Byte]](7)
    splitKeys(0) = Bytes.toBytes("")
    splitKeys(1) = Bytes.toBytes("02")
    splitKeys(2) = Bytes.toBytes("04")
    splitKeys(3) = Bytes.toBytes("06")
    splitKeys(4) = Bytes.toBytes("08")
    splitKeys(5) = Bytes.toBytes("10")
    splitKeys(6) = Bytes.toBytes("12")

    partitioner = new BulkLoadPartitioner(splitKeys)

    assert(0 == partitioner.getPartition(Bytes.toBytes("")))
    assert(0 == partitioner.getPartition(Bytes.toBytes("01")))
    assert(1 == partitioner.getPartition(Bytes.toBytes("02")))
    assert(1 == partitioner.getPartition(Bytes.toBytes("03")))
    assert(2 == partitioner.getPartition(Bytes.toBytes("04")))
    assert(2 == partitioner.getPartition(Bytes.toBytes("05")))
    assert(3 == partitioner.getPartition(Bytes.toBytes("06")))
    assert(3 == partitioner.getPartition(Bytes.toBytes("07")))
    assert(4 == partitioner.getPartition(Bytes.toBytes("08")))
    assert(4 == partitioner.getPartition(Bytes.toBytes("09")))
    assert(5 == partitioner.getPartition(Bytes.toBytes("10")))
    assert(5 == partitioner.getPartition(Bytes.toBytes("11")))
    assert(6 == partitioner.getPartition(Bytes.toBytes("12")))
    assert(6 == partitioner.getPartition(Bytes.toBytes("13")))
  }

  test(
    "Thin Row Bulk Load: Test multi family and multi column tests " +
      "with all default HFile Configs") {
    val config = TEST_UTIL.getConfiguration

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)))

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc
      .parallelize(
        Array[(String, (Array[Byte], Array[Byte], Array[Byte]))](
          ("1", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
          ("3", (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo2.a"))),
          ("3", (Bytes.toBytes(columnFamily2), Bytes.toBytes("a"), Bytes.toBytes("foo2.b"))),
          ("3", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.c"))),
          ("5", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
          ("4", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
          ("4", (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))
      .groupByKey()

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    hbaseContext.bulkLoadThinRows[(String, Iterable[(Array[Byte], Array[Byte], Array[Byte])])](
      rdd,
      TableName.valueOf(tableName),
      t => {
        val rowKey = Bytes.toBytes(t._1)

        val familyQualifiersValues = new FamiliesQualifiersValues
        t._2.foreach(
          f => {
            val family: Array[Byte] = f._1
            val qualifier = f._2
            val value: Array[Byte] = f._3

            familyQualifiersValues += (family, qualifier, value)
          })
        (new ByteArrayWrapper(rowKey), familyQualifiersValues)
      },
      stagingFolder.getPath)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 2)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("b"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()

    }
  }

  test(
    "Thin Row Bulk Load: Test HBase client: Test Roll Over and " +
      "using an implicit call to bulk load") {
    val config = TEST_UTIL.getConfiguration

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)))

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc
      .parallelize(
        Array[(String, (Array[Byte], Array[Byte], Array[Byte]))](
          ("1", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
          ("3", (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("foo2.b"))),
          ("3", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.a"))),
          ("3", (Bytes.toBytes(columnFamily1), Bytes.toBytes("c"), Bytes.toBytes("foo2.c"))),
          ("5", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
          ("4", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
          ("4", (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))
      .groupByKey()

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    rdd.hbaseBulkLoadThinRows(
      hbaseContext,
      TableName.valueOf(tableName),
      t => {
        val rowKey = t._1

        val familyQualifiersValues = new FamiliesQualifiersValues
        t._2.foreach(
          f => {
            val family: Array[Byte] = f._1
            val qualifier = f._2
            val value: Array[Byte] = f._3

            familyQualifiersValues += (family, qualifier, value)
          })
        (new ByteArrayWrapper(Bytes.toBytes(rowKey)), familyQualifiersValues)
      },
      stagingFolder.getPath,
      new java.util.HashMap[Array[Byte], FamilyHFileWriteOptions],
      compactionExclude = false,
      20)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 1)

    assert(fs.listStatus(new Path(stagingFolder.getPath + "/f1")).length == 5)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("b"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("c"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()
    }
  }

  test(
    "Thin Row Bulk Load: Test multi family and multi column tests" +
      " with one column family with custom configs plus multi region") {
    val config = TEST_UTIL.getConfiguration

    val splitKeys: Array[Array[Byte]] = new Array[Array[Byte]](2)
    splitKeys(0) = Bytes.toBytes("2")
    splitKeys(1) = Bytes.toBytes("4")

    logInfo(" - creating table " + tableName)
    TEST_UTIL.createTable(
      TableName.valueOf(tableName),
      Array(Bytes.toBytes(columnFamily1), Bytes.toBytes(columnFamily2)),
      splitKeys)

    // There are a number of tests in here.
    // 1. Row keys are not in order
    // 2. Qualifiers are not in order
    // 3. Column Families are not in order
    // 4. There are tests for records in one column family and some in two column families
    // 5. There are records will a single qualifier and some with two
    val rdd = sc
      .parallelize(
        Array[(String, (Array[Byte], Array[Byte], Array[Byte]))](
          ("1", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo1"))),
          ("3", (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo2.a"))),
          ("3", (Bytes.toBytes(columnFamily2), Bytes.toBytes("a"), Bytes.toBytes("foo2.b"))),
          ("3", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo2.c"))),
          ("5", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo3"))),
          ("4", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("foo.1"))),
          ("4", (Bytes.toBytes(columnFamily2), Bytes.toBytes("b"), Bytes.toBytes("foo.2"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("a"), Bytes.toBytes("bar.1"))),
          ("2", (Bytes.toBytes(columnFamily1), Bytes.toBytes("b"), Bytes.toBytes("bar.2")))))
      .groupByKey()

    val hbaseContext = new HBaseContext(sc, config)

    testFolder.create()
    val stagingFolder = testFolder.newFolder()

    val familyHBaseWriterOptions = new java.util.HashMap[Array[Byte], FamilyHFileWriteOptions]

    val f1Options = new FamilyHFileWriteOptions("GZ", "ROW", 128, "PREFIX")

    familyHBaseWriterOptions.put(Bytes.toBytes(columnFamily1), f1Options)

    hbaseContext.bulkLoadThinRows[(String, Iterable[(Array[Byte], Array[Byte], Array[Byte])])](
      rdd,
      TableName.valueOf(tableName),
      t => {
        val rowKey = t._1

        val familyQualifiersValues = new FamiliesQualifiersValues
        t._2.foreach(
          f => {
            val family: Array[Byte] = f._1
            val qualifier = f._2
            val value: Array[Byte] = f._3

            familyQualifiersValues += (family, qualifier, value)
          })
        (new ByteArrayWrapper(Bytes.toBytes(rowKey)), familyQualifiersValues)
      },
      stagingFolder.getPath,
      familyHBaseWriterOptions,
      compactionExclude = false,
      HConstants.DEFAULT_MAX_FILE_SIZE)

    val fs = FileSystem.get(config)
    assert(fs.listStatus(new Path(stagingFolder.getPath)).length == 2)

    val f1FileList = fs.listStatus(new Path(stagingFolder.getPath + "/f1"))
    for (i <- 0 until f1FileList.length) {
      val reader =
        HFile.createReader(fs, f1FileList(i).getPath, new CacheConfig(config), true, config)
      assert(reader.getTrailer.getCompressionCodec().getName.equals("gz"))
      assert(reader.getDataBlockEncoding.name().equals("PREFIX"))
    }

    assert(3 == f1FileList.length)

    val f2FileList = fs.listStatus(new Path(stagingFolder.getPath + "/f2"))
    for (i <- 0 until f2FileList.length) {
      val reader =
        HFile.createReader(fs, f2FileList(i).getPath, new CacheConfig(config), true, config)
      assert(reader.getTrailer.getCompressionCodec().getName.equals("none"))
      assert(reader.getDataBlockEncoding.name().equals("NONE"))
    }

    assert(2 == f2FileList.length)

    val conn = ConnectionFactory.createConnection(config)

    val load = new LoadIncrementalHFiles(config)
    val admin = conn.getAdmin
    val table = conn.getTable(TableName.valueOf(tableName))
    val regionLocator = conn.getRegionLocator(TableName.valueOf(tableName))
    try {
      load.doBulkLoad(new Path(stagingFolder.getPath), admin, table, regionLocator)

      val cells5 = table.get(new Get(Bytes.toBytes("5"))).listCells()
      assert(cells5.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells5.get(0))).equals("foo3"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells5.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells5.get(0))).equals("a"))

      val cells4 = table.get(new Get(Bytes.toBytes("4"))).listCells()
      assert(cells4.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(0))).equals("foo.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells4.get(1))).equals("foo.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells4.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells4.get(1))).equals("b"))

      val cells3 = table.get(new Get(Bytes.toBytes("3"))).listCells()
      assert(cells3.size == 3)
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(0))).equals("foo2.c"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(1))).equals("foo2.b"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(1))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(1))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells3.get(2))).equals("foo2.a"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells3.get(2))).equals("f2"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells3.get(2))).equals("b"))

      val cells2 = table.get(new Get(Bytes.toBytes("2"))).listCells()
      assert(cells2.size == 2)
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(0))).equals("bar.1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(0))).equals("a"))
      assert(Bytes.toString(CellUtil.cloneValue(cells2.get(1))).equals("bar.2"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells2.get(1))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells2.get(1))).equals("b"))

      val cells1 = table.get(new Get(Bytes.toBytes("1"))).listCells()
      assert(cells1.size == 1)
      assert(Bytes.toString(CellUtil.cloneValue(cells1.get(0))).equals("foo1"))
      assert(Bytes.toString(CellUtil.cloneFamily(cells1.get(0))).equals("f1"))
      assert(Bytes.toString(CellUtil.cloneQualifier(cells1.get(0))).equals("a"))

    } finally {
      try {
        table.close()
        regionLocator.close()
        admin.disableTable(TableName.valueOf(tableName))
        admin.deleteTable(TableName.valueOf(tableName))
      } finally {
        try {
          admin.close()
        } finally {
          conn.close()
        }
      }
      fs.delete(new Path(stagingFolder.getPath), true)

      testFolder.delete()

    }
  }
}
