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
package org.apache.hadoop.hbase.spark.datasources

import java.io.{File, FileOutputStream}
import java.nio.file.Files
import java.sql.{Date, Timestamp}
import java.util.{TimeZone, UUID}
import org.apache.avro.Schema
import org.apache.avro.generic.GenericData
import org.apache.hadoop.hbase.{HBaseTestingUtility, TableName}
import org.apache.hadoop.hbase.client.{ColumnFamilyDescriptorBuilder, ConnectionFactory, Delete, Get, Put, Scan, Table, TableDescriptorBuilder}
import org.apache.hadoop.hbase.spark.{AvroSerdes, HBaseContext, LatestHBaseContextCache, Logging}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.execution.streaming.MemoryStream
import org.apache.spark.sql.sources.{And, EqualTo, Filter, Not, Or}
import org.apache.spark.sql.streaming.{StreamingQueryException, Trigger}
import org.apache.spark.sql.types.{BinaryType, BooleanType, DateType, IntegerType, StringType, StructField}
import org.apache.spark.sql.types.StructType
import org.apache.spark.sql.types.TimestampType
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scala.util.Using

class HBaseTableProviderSuite extends AnyFunSuite with BeforeAndAfterAll with Logging {

  val TEST_UTIL = new HBaseTestingUtility
  var spark: SparkSession = _
  var configFile: File = _
  private var previousContext: HBaseContext = _

  val tableName = "test_provider"
  val writeTableName = "test_write"
  val columnFamily = "cf"
  val numRows = 20
  val numRowsWithoutName = 3

  val catalog: String = s"""{
    |"table":{"namespace":"default", "name":"$tableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"name":{"cf":"$columnFamily", "col":"name", "type":"string"},
    |"age":{"cf":"$columnFamily", "col":"age", "type":"string"},
    |"salary":{"cf":"$columnFamily", "col":"salary", "type":"string"}
    |}
    |}""".stripMargin

  override def beforeAll(): Unit = {
    previousContext = LatestHBaseContextCache.latest
    LatestHBaseContextCache.latest = null
    TEST_UTIL.startMiniCluster()
    logInfo(" - minicluster started")

    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $tableName")
    TEST_UTIL.createTable(TableName.valueOf(writeTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $writeTableName")
    TEST_UTIL.createTable(TableName.valueOf(streamTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $streamTableName")
    TEST_UTIL.createTable(TableName.valueOf(avroTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $avroTableName")
    TEST_UTIL.createTable(TableName.valueOf(avroWriteTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $avroWriteTableName")
    TEST_UTIL.createTable(TableName.valueOf(avroPrimitiveTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $avroPrimitiveTableName")
    TEST_UTIL.createTable(TableName.valueOf(avroComplexTableName), Bytes.toBytes(columnFamily))
    logInfo(s" - created table $avroComplexTableName")

    populateTestData()
    populateAvroTestData()

    val tmpDir = new File("target", "test-tmp")
    tmpDir.mkdirs()
    configFile = File.createTempFile("hbase-site", ".xml", tmpDir)
    configFile.deleteOnExit()
    val out = new FileOutputStream(configFile)
    try {
      TEST_UTIL.getConfiguration.writeXml(out)
    } finally {
      out.close()
    }

    spark = SparkSession
      .builder()
      .master("local[2]")
      .appName("HBaseTableProviderSuite")
      .config("spark.hadoopRDD.ignoreEmptySplits", "false")
      .config("spark.sql.optimizer.nestedSchemaPruning.enabled", "true")
      .getOrCreate()
  }

  override def afterAll(): Unit = {
    LatestHBaseContextCache.latest = previousContext
    if (spark != null) {
      spark.stop()
    }
    if (configFile != null) {
      configFile.delete()
    }
    TEST_UTIL.shutdownMiniCluster()
    TEST_UTIL.cleanupTestDir()
  }

  private def populateTestData(): Unit = {
    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    val table = connection.getTable(TableName.valueOf(tableName))
    try {
      for (i <- 0 until numRows) {
        val key = f"row$i%03d"
        val put = new Put(Bytes.toBytes(key))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("name"), Bytes.toBytes(s"Name$i"))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("age"),
          Bytes.toBytes(s"${20 + i}"))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("salary"),
          Bytes.toBytes(s"${30000 + i * 1000}"))
        table.put(put)
      }
      for (i <- 0 until numRowsWithoutName) {
        val key = f"noname$i%03d"
        val put = new Put(Bytes.toBytes(key))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("age"),
          Bytes.toBytes(s"${50 + i}"))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("salary"),
          Bytes.toBytes(s"${60000 + i * 1000}"))
        table.put(put)
      }
    } finally {
      table.close()
      connection.close()
    }
  }

  private def loadTable() = {
    spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", catalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
  }

  test("full table scan returns all rows") {
    val df = loadTable()
    assert(df.count() == numRows + numRowsWithoutName)
  }

  test("select subset of columns") {
    val df = loadTable().select("key", "name").filter("key LIKE 'row%'")
    assert(df.columns.length == 2)
    assert(df.count() == numRows)
    val firstRow = df.orderBy("key").first()
    assert(firstRow.getString(0) == "row000")
    assert(firstRow.getString(1) == "Name0")
  }

  private def withSparseTable(test: Map[String, String] => Unit): Unit = {
    val sparseTable = TableName.valueOf("sparse_projection")
    val table =
      TEST_UTIL.createTable(sparseTable, Array(Bytes.toBytes(columnFamily), Bytes.toBytes("other")))
    try {
      val cells = Seq(
        ("r1", columnFamily, "name", "Alice", 1000L),
        ("r2", columnFamily, "age", "20", 2000L),
        ("r3", columnFamily, "unmapped", "exists", 2000L),
        ("r4", "other", "unmapped", "exists", 2000L),
        ("rw", columnFamily, "name", "Bob", 2000L),
        ("rw", columnFamily, "age", "30", 2000L),
        ("rw", columnFamily, "u0", "wide", 2000L),
        ("rw", columnFamily, "u1", "wide", 2000L),
        ("deleted", "other", "unmapped", "deleted", 2000L))
      cells.foreach {
        case (key, family, qualifier, value, timestamp) =>
          val put = new Put(Bytes.toBytes(key))
          put.addColumn(
            Bytes.toBytes(family),
            Bytes.toBytes(qualifier),
            timestamp,
            Bytes.toBytes(value))
          table.put(put)
      }
      table.delete(new Delete(Bytes.toBytes("deleted")))
      val json = s"""{
        |"table":{"namespace":"default", "name":"${sparseTable.getNameAsString}"},
        |"rowkey":"key",
        |"columns":{
        |"key":{"cf":"rowkey", "col":"key", "type":"string"},
        |"name":{"cf":"$columnFamily", "col":"name", "type":"string"},
        |"age":{"cf":"$columnFamily", "col":"age", "type":"string"}
        |}}""".stripMargin
      test(
        Map(
          HBaseTableCatalog.tableCatalog -> json,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath,
          HBaseSparkConf.BULKGET_SIZE -> "2"))
    } finally {
      table.close()
      TEST_UTIL.deleteTable(sparseTable)
    }
  }

  test("HBASE-30512 projections preserve sparse rows and complete wide rows") {
    withSparseTable {
      options =>
        val expected = Seq(
          Row("r1", "Alice"),
          Row("r2", null),
          Row("r3", null),
          Row("r4", null),
          Row("rw", "Bob"))
        for (enabled <- Seq(true, false); batchSize <- Seq(None, Some(1), Some(2))) {
          withClue(s"pushdown=$enabled batchSize=$batchSize: ") {
            val reader = spark.read
              .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
              .options(options)
              .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
            batchSize.foreach(size => reader.option(HBaseSparkConf.QUERY_BATCHSIZE, size.toString))
            val frame = reader.load()
            val projected = frame.select("key", "name")
            val rows = projected.collect().toSeq.sortBy(_.getString(0))
            assert(rows == expected)
            assert(projected.count() == rows.size)
            assert(
              frame.select("key").collect().map(_.getString(0)).sorted.toSeq ==
                expected.map(_.getString(0)))
            assert(
              frame.select("name").collect().toSeq.groupBy(identity).view.mapValues(_.size).toMap ==
                expected.map(row => Row(row.get(1))).groupBy(identity).view.mapValues(_.size).toMap)
            assert(frame.selectExpr("1 AS marker").collect().toSeq == Seq.fill(5)(Row(1)))
            assert(
              frame.select("key", "name", "age").collect().toSeq.sortBy(_.getString(0)) == Seq(
                Row("r1", "Alice", null),
                Row("r2", null, "20"),
                Row("r3", null, null),
                Row("r4", null, null),
                Row("rw", "Bob", "30")))
            assert(
              frame
                .filter("name IS NULL")
                .select("key", "name")
                .collect()
                .toSeq
                .sortBy(_.getString(0)) == expected.slice(1, 4))
            assert(
              frame
                .filter("key = 'r2' OR name = 'Alice'")
                .select("key", "name")
                .collect()
                .toSeq
                .sortBy(_.getString(0)) == expected.take(2))
            assert(frame.filter("name = 'Bob'").select("key").collect().toSeq == Seq(Row("rw")))
          }
        }
    }
  }

  test("HBASE-30512 Get batches preserve sparse rows without implicit NULL predicates") {
    withSparseTable {
      options =>
        val required =
          StructType(Seq(StructField("key", StringType), StructField("name", StringType)))
        val points = Seq("r1", "r2", "r3", "r4", "rw", "missing")
          .map(key => EqualTo("key", key))
          .reduce[org.apache.spark.sql.sources.Filter]((left, right) => Or(left, right))
        for (enabled <- Seq(true, false)) {
          val readOptions = options + (HBaseSparkConf.PUSHDOWN_COLUMN_FILTER -> enabled.toString)
          val builder = new HBaseScanBuilder(HBaseTableCatalog(readOptions).toDataType, readOptions)
          builder.pushFilters(Array(points))
          builder.pruneColumns(required)
          val batch = builder.build().toBatch
          val partitions = batch.planInputPartitions()
          assert(partitions.nonEmpty)
          assert(partitions.forall(_.asInstanceOf[HBaseInputPartition].scanRanges.isEmpty))
          assert(partitions.map(_.asInstanceOf[HBaseInputPartition].points.size).sum == 6)
          val factory = batch.createReaderFactory()
          val rows = partitions.toSeq.flatMap {
            partition =>
              val reader = factory.createReader(partition)
              val result = scala.collection.mutable.ArrayBuffer.empty[Row]
              try {
                while (reader.next()) {
                  val row = reader.get()
                  val name = if (row.isNullAt(1)) null else row.getUTF8String(1).toString
                  result += Row(row.getUTF8String(0).toString, name)
                }
                result.toSeq
              } finally {
                reader.close()
              }
          }
          assert(
            rows.sortBy(_.getString(0)) == Seq(
              Row("r1", "Alice"),
              Row("r2", null),
              Row("r3", null),
              Row("r4", null),
              Row("rw", "Bob")),
            s"pushdown=$enabled")
        }
    }
  }

  test("HBASE-30512 row existence respects timestamps and time ranges") {
    withSparseTable {
      options =>
        for (enabled <- Seq(true, false)) {
          val reader = spark.read
            .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
            .options(options)
            .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
          val atTimestamp = reader.option(HBaseSparkConf.TIMESTAMP, "1000").load()
          assert(atTimestamp.select("key", "name").collect().toSeq == Seq(Row("r1", "Alice")))
          assert(atTimestamp.filter("key = 'r2'").select("key", "name").collect().isEmpty)
          val inRange = spark.read
            .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
            .options(options)
            .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
            .option(HBaseSparkConf.TIMERANGE_START, "1500")
            .option(HBaseSparkConf.TIMERANGE_END, "2500")
            .load()
          assert(
            inRange.select("key", "name").collect().toSeq.sortBy(_.getString(0)) == Seq(
              Row("r2", null),
              Row("r3", null),
              Row("r4", null),
              Row("rw", "Bob")))
          assert(inRange.filter("key = 'r1'").select("key", "name").collect().isEmpty)
          assert(
            inRange.filter("key = 'r2'").select("key", "name").collect().toSeq ==
              Seq(Row("r2", null)))
        }
    }
  }

  test("filter with EqualTo on non-row-key column") {
    val df = loadTable().filter("name = 'Name5'")
    assert(df.count() == 1)
    val row = df.first()
    assert(row.getAs[String]("key") == "row005")
  }

  test("HBASE-30586 row-key intersection retains points from either side") {
    val frame = loadTable()
    val left = "(key < 'row004' OR key = 'row010')"
    val right = "(key > 'row008' OR key = 'row002')"
    Seq(s"$left AND $right", s"$right AND $left").foreach {
      predicate =>
        val keys = frame.filter(predicate).select("key").collect().map(_.getString(0)).sorted
        assert(keys.toSeq == Seq("row002", "row010"), predicate)
    }
  }

  test("HBASE-30509 row-key unions read each row once across regions and Get batches") {

    val rowKeyTable = TableName.valueOf("row_key_union")
    val successor = "m" + 0.toChar
    val table = TEST_UTIL.createTable(
      rowKeyTable,
      Bytes.toBytes(columnFamily),
      Array(Bytes.toBytes("m"), Bytes.toBytes(successor)))
    val keys = Seq("a", "b", "l", "m", successor, "ma", "n", "z")
    try {
      keys.foreach {
        key =>
          val put = new Put(Bytes.toBytes(key))
          put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("value"), Bytes.toBytes("same"))
          table.put(put)
      }
    } finally {
      table.close()
    }
    try {
      val rowKeyCatalog = s"""{
        |"table":{"namespace":"default", "name":"${rowKeyTable.getNameAsString}"},
        |"rowkey":"key",
        |"columns":{
        |"key":{"cf":"rowkey", "col":"key", "type":"string"},
        |"value":{"cf":"$columnFamily", "col":"value", "type":"string"}
        |}}""".stripMargin
      val options = Map(
        HBaseTableCatalog.tableCatalog -> rowKeyCatalog,
        HBaseSparkConf.BULKGET_SIZE -> "1",
        HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
      val frame = spark.read
        .options(options)
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .load()
      val cases = Seq(
        ("key < '' OR key = 'a'", Seq("a")),
        ("key <= '' OR key = 'a'", Seq("a")),
        ("key < 'm' OR key = 'a'", Seq("a", "b", "l")),
        ("key = 'a' OR key < 'm'", Seq("a", "b", "l")),
        ("key < 'm' OR key = 'm'", Seq("a", "b", "l", "m")),
        ("key <= 'm' OR key = 'm'", Seq("a", "b", "l", "m")),
        ("key > 'm' OR key = 'm'", Seq("m", successor, "ma", "n", "z")),
        ("(key > 'm' AND key < 'z') OR key = 'm'", Seq("m", successor, "ma", "n")),
        ("key < 'b' OR key = 'z'", Seq("a", "z")),
        (
          "key < 'b' OR (key > 'm' AND key < 'z') OR key = 'l' OR " +
            "key = 'm' OR key = 'z' OR key = 'a'",
          Seq("a", "l", "m", successor, "ma", "n", "z")),
        (
          "(key >= 'a' AND key <= 'b') OR (key >= 'n' AND key <= 'z') OR " +
            "(key >= 'b' AND key <= 'n')",
          keys))
      cases.foreach {
        case (predicate, expected) =>
          val actual = frame.filter(predicate).select("key").collect().map(_.getString(0)).sorted
          assert(actual.toSeq == expected, predicate)
      }
      val prefixBoundary = frame
        .filter((frame("key") <= "m") || (frame("key") === successor))
        .select("key")
        .collect()
        .map(_.getString(0))
        .sorted
      assert(prefixBoundary.toSeq == Seq("a", "b", "l", "m", successor))
      val values = frame.filter("key < 'm' OR key = 'a'").select("value").collect()
      assert(values.map(_.getString(0)).toSeq == Seq.fill(3)("same"))

      // Pass repeated points directly so Catalyst cannot simplify them before Get batching.
      val repeatedPoints = Or(
        Or(Or(EqualTo("key", "a"), EqualTo("key", "b")), EqualTo("key", "a")),
        EqualTo("key", "z"))
      val schema = HBaseTableCatalog(options).toDataType
      val builder = new HBaseScanBuilder(schema, options)
      assert(builder.pushFilters(Array(repeatedPoints)).toSeq == Seq(repeatedPoints))
      assert(builder.pushedFilters().toSeq == Seq(repeatedPoints))
      val batch = builder.build().toBatch
      val partitions = batch.planInputPartitions()
      assert(partitions.length == 2)
      assert(partitions.map(_.asInstanceOf[HBaseInputPartition].points.size).sum == 3)
      val factory = batch.createReaderFactory()
      val actual = partitions.toSeq.flatMap {
        partition =>
          val reader = factory.createReader(partition)
          val rows = scala.collection.mutable.ArrayBuffer.empty[String]
          try {
            while (reader.next()) {
              rows += reader.get().getUTF8String(schema.fieldIndex("key")).toString
            }
            rows.toSeq
          } finally {
            reader.close()
          }
      }
      assert(actual.sorted == Seq("a", "b", "z"))
    } finally {
      TEST_UTIL.deleteTable(rowKeyTable)
    }
  }

  test("filter with row key EqualTo narrows scan") {
    val df = loadTable().filter("key = 'row010'")
    assert(df.count() == 1)
    val row = df.first()
    assert(row.getAs[String]("name") == "Name10")
  }

  test("filter with row key range predicates") {
    val df = loadTable().filter("key >= 'row005' AND key < 'row010'")
    assert(df.count() == 5)
  }

  test("filter with inclusive row key range includes upper bound") {
    val df = loadTable().filter("key >= 'row005' AND key <= 'row010'")
    assert(df.count() == 6)
  }

  test("filter with row key GTE AND LTE on same value returns one row") {
    val df = loadTable().filter("key >= 'row010' AND key <= 'row010'")
    assert(df.count() == 1)
    assert(df.first().getAs[String]("name") == "Name10")
  }

  test("count with filter on non-output columns") {
    val df = loadTable().filter("name = 'Name3' AND age = '23'")
    assert(df.count() == 1)
  }

  test("StringStartsWith filter") {
    val df = loadTable().filter("name LIKE 'Name1%'")
    assert(df.count() == 11)
  }

  test("SQL query via temp view") {
    val df = loadTable()
    df.createOrReplaceTempView("hbase_test")
    val result = spark.sql("SELECT COUNT(*) as cnt FROM hbase_test WHERE age = '25'")
    assert(result.first().getLong(0) == 1)
  }

  test("select all columns preserves schema") {
    val df = loadTable()
    assert(df.schema.fieldNames.sorted.sameElements(Array("age", "key", "name", "salary")))
  }

  test("empty result for non-matching filter") {
    val df = loadTable().filter("name = 'NonExistent'")
    assert(df.count() == 0)
  }

  test("IS NULL filter returns rows missing the column") {
    val df = loadTable().select("key").filter("name IS NULL")
    assert(df.count() == numRowsWithoutName)
    val keys = df.orderBy("key").collect().map(_.getString(0))
    assert(keys.sameElements(Array("noname000", "noname001", "noname002")))
  }

  test("IS NOT NULL filter excludes rows missing the column") {
    val df = loadTable().select("key").filter("name IS NOT NULL")
    assert(df.count() == numRows)
  }

  test("short name 'hbase' alias resolves via ServiceLoader") {
    val df = spark.read
      .format("hbase")
      .option("catalog", catalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
    assert(df.count() == numRows + numRowsWithoutName)
  }

  // --- Write path tests ---

  val writeCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$writeTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"name":{"cf":"$columnFamily", "col":"name", "type":"string"},
    |"age":{"cf":"$columnFamily", "col":"age", "type":"string"},
    |"salary":{"cf":"$columnFamily", "col":"salary", "type":"string"}
    |}
    |}""".stripMargin

  private def loadWriteTable() = {
    spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", writeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
  }

  test("write DataFrame and read back") {
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("name", StringType),
        StructField("age", StringType),
        StructField("salary", StringType)))
    val data = Seq(
      Row("wrow000", "Alice", "30", "50000"),
      Row("wrow001", "Bob", "25", "45000"),
      Row("wrow002", "Carol", "35", "60000"))
    val df = spark.createDataFrame(spark.sparkContext.parallelize(data), writeSchema)

    df.write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", writeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .mode("append")
      .save()

    val result = loadWriteTable()
    assert(result.count() == 3)
    val rows = result.orderBy("key").collect()
    assert(rows(0).getAs[String]("key") == "wrow000")
    assert(rows(0).getAs[String]("name") == "Alice")
    assert(rows(1).getAs[String]("key") == "wrow001")
    assert(rows(1).getAs[String]("age") == "25")
    assert(rows(2).getAs[String]("salary") == "60000")
  }

  test("reject an incomplete composite row key before writing") {
    val testTableName = "test_incomplete_composite_key"
    val table = TEST_UTIL.createTable(TableName.valueOf(testTableName), Bytes.toBytes(columnFamily))
    def compositeCatalog(bFamily: String): String = s"""{
      |"table":{"name":"$testTableName"},
      |"rowkey":"a:b",
      |"columns":{
      |"a":{"cf":"rowkey","col":"a","type":"string"},
      |"b":{"cf":"$bFamily","col":"b","type":"string"},
      |"v":{"cf":"$columnFamily","col":"v","type":"string"}
      |}
      |}""".stripMargin
    val session = spark
    import session.implicits._
    val rows = Seq(("x", "one", "first"), ("x", "two", "second"))
    val provider = classOf[HBaseTableProvider].getName

    def write(row: (String, String, String), catalog: String): Unit = {
      Seq(row)
        .toDF("a", "b", "v")
        .write
        .format(provider)
        .option("catalog", catalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .mode("append")
        .save()
    }

    try {
      val invalidCatalog = compositeCatalog(columnFamily)
      rows.foreach {
        row =>
          val error = intercept[IllegalArgumentException] {
            write(row, invalidCatalog)
          }
          assert(error.getMessage.contains("Row-key component 'b'"))
      }
      val scanner = table.getScanner(new Scan())
      try {
        assert(scanner.next() == null)
      } finally {
        scanner.close()
      }

      val validCatalog = compositeCatalog("rowkey")
      rows.foreach(row => write(row, validCatalog))
      val result = spark.read
        .format(provider)
        .option("catalog", validCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .load()
        .select("a", "b", "v")
        .as[(String, String, String)]
        .collect()
      assert(result.toSeq.sorted == rows.sorted)
    } finally {
      table.close()
    }
  }

  test("write and read composite row keys with variable-length strings") {
    val tableName = "test_composite_keys"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val compositeCatalog = s"""{
      |"table":{"namespace":"default", "name":"$tableName"},
      |"rowkey":"key1:key2:key3:key4",
      |"columns":{
      |"key1":{"cf":"rowkey", "col":"key1", "type":"string"},
      |"key2":{"cf":"rowkey", "col":"key2", "type":"string"},
      |"key3":{"cf":"rowkey", "col":"key3", "type":"int"},
      |"key4":{"cf":"rowkey", "col":"key4", "type":"string"},
      |"value":{"cf":"$columnFamily", "col":"value", "type":"string"}
      |}
      |}""".stripMargin
    val schema = StructType(
      Seq(
        StructField("key1", StringType),
        StructField("key2", StringType),
        StructField("key3", IntegerType),
        StructField("key4", StringType),
        StructField("value", StringType)))
    val data = Seq(
      Row("ab", "c", 7, "tail", "first"),
      Row("a", "bc", 7, "tail", "second"),
      Row("", "x", 0, "末", "empty"),
      Row("é", "猫", -1, "", "unicode"),
      Row("n", "k", 1, "tail\u0000part", "nul in final key"))
    spark
      .createDataFrame(spark.sparkContext.parallelize(data), schema)
      .write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", compositeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .mode("append")
      .save()

    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    val table = connection.getTable(TableName.valueOf(tableName))
    try {
      val firstKey = Bytes.toBytes("ab\u0000c\u0000") ++ Bytes.toBytes(7) ++ Bytes.toBytes("tail")
      val secondKey = Bytes.toBytes("a\u0000bc\u0000") ++ Bytes.toBytes(7) ++ Bytes.toBytes("tail")
      val finalNulKey = Bytes.toBytes("n\u0000k\u0000") ++ Bytes.toBytes(1) ++
        Bytes.toBytes("tail\u0000part")
      assert(!table.get(new Get(firstKey)).isEmpty)
      assert(!table.get(new Get(secondKey)).isEmpty)
      assert(!table.get(new Get(finalNulKey)).isEmpty)
    } finally {
      table.close()
      connection.close()
    }

    val rows = spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", compositeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
      .select("key1", "key2", "key3", "key4", "value")
      .collect()
      .map(r => (r.getString(0), r.getString(1), r.getInt(2), r.getString(3), r.getString(4)))
      .toSet
    assert(
      rows == data
        .map(r => (r.getString(0), r.getString(1), r.getInt(2), r.getString(3), r.getString(4)))
        .toSet)
  }

  test("adding a legacy mapping column preserves the composite row key") {
    val tableName = "test_legacy_composite_keys"
    val keyColumns = Seq("p", "a")
    val valueColumns = (1 to 11).map(i => s"v$i")

    def options(columns: Seq[String]): Map[String, String] = {
      val mapping = keyColumns.map(name => s"$name STRING :$name") ++
        columns.map(name => s"$name STRING $columnFamily:$name")
      Map(
        "hbase.table" -> tableName,
        "hbase.columns.mapping" -> mapping.mkString(", "),
        HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    }

    def write(columns: Seq[String]): Unit = {
      val schema = StructType((keyColumns ++ columns).map(StructField(_, StringType)))
      val row = Row.fromSeq(Seq("left", "right") ++ columns.map(name => s"value-$name"))
      spark
        .createDataFrame(spark.sparkContext.parallelize(Seq(row)), schema)
        .write
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .options(options(columns))
        .mode("append")
        .save()
    }

    Using.resource(
      TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))) {
      table =>
        write(valueColumns.take(10))
        val rows = spark.read
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .options(options(valueColumns))
          .load()
          .select("p", "a")
          .collect()
        assert(rows.toSeq == Seq(Row("left", "right")))

        write(valueColumns)
        assertSingleRow(table, Bytes.toBytes("left\u0000right"), "v11", "value-v11")
    }
  }

  test("an explicit catalog reads and updates an existing row with a different key order") {
    val tableName = "test_existing_composite_key_order"
    val existingKey = Bytes.toBytes("right\u0000left")
    val catalog = s"""{
      |"table":{"namespace":"default", "name":"$tableName"},
      |"rowkey":"a:p",
      |"columns":{
      |"p":{"cf":"rowkey", "col":"p", "type":"string"},
      |"a":{"cf":"rowkey", "col":"a", "type":"string"},
      |"v":{"cf":"$columnFamily", "col":"v", "type":"string"}
      |}
      |}""".stripMargin
    val options =
      Map("catalog" -> catalog, HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)

    Using.resource(
      TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))) {
      table =>
        table.put(
          new Put(existingKey)
            .addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("v"), Bytes.toBytes("before")))
        val rows = spark.read
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .options(options)
          .load()
          .select("p", "a", "v")
          .collect()
        assert(rows.toSeq == Seq(Row("left", "right", "before")))

        spark
          .createDataFrame(Seq(("left", "right", "after")))
          .toDF("p", "a", "v")
          .write
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .options(options)
          .mode("append")
          .save()
        assertSingleRow(table, existingKey, "v", "after")
    }
  }

  private def assertSingleRow(
      table: Table,
      key: Array[Byte],
      qualifier: String,
      value: String): Unit = {
    Using.resource(table.getScanner(new Scan())) {
      scanner =>
        val result = scanner.next()
        assert(result != null)
        assert(result.getRow.sameElements(key))
        assert(
          Bytes.toString(result.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes(qualifier))) ==
            value)
        assert(scanner.next() == null)
    }
  }

  for ((scenario, tailLength, first, second, expectedMessage) <- Seq(
      (
        "short first component",
        "",
        Row("ab", "c", "first"),
        Row("a", "bc", "second"),
        "Row key column 'a' expected 2 bytes but got 1"),
      (
        "long final component",
        ", \"length\":\"2\"",
        Row("ab", "é", "first"),
        Row("ab", "猫", "second"),
        "Row key column 'b' expected 2 bytes but got 3"))) {
    test(s"reject invalid fixed-length composite row key ($scenario)") {
      val tableName = "fixed_key_" + scenario.replace(' ', '_')
      val keyCatalog = s"""{
        |"table":{"namespace":"default", "name":"$tableName"},
        |"rowkey":"a:b",
        |"columns":{
        |"a":{"cf":"rowkey", "col":"a", "type":"string", "length":"2"},
        |"b":{"cf":"rowkey", "col":"b", "type":"string"$tailLength},
        |"value":{"cf":"$columnFamily", "col":"value", "type":"string"}
        |}
        |}""".stripMargin
      val schema = StructType(
        Seq(
          StructField("a", StringType),
          StructField("b", StringType),
          StructField("value", StringType)))

      def write(row: Row): Unit = {
        spark
          .createDataFrame(spark.sparkContext.parallelize(Seq(row), 1), schema)
          .write
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .option(HBaseTableCatalog.tableCatalog, keyCatalog)
          .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
          .mode("append")
          .save()
      }

      val family = Bytes.toBytes(columnFamily)
      val qualifier = Bytes.toBytes("value")
      val key = Bytes.toBytes(first.getString(0) + first.getString(1))
      val table = TEST_UTIL.createTable(TableName.valueOf(tableName), family)
      try {
        write(first)
        assert(Bytes.toString(table.get(new Get(key)).getValue(family, qualifier)) == "first")

        val failure = intercept[Exception] {
          write(second)
        }
        val causes = Iterator.iterate[Throwable](failure)(_.getCause).takeWhile(_ != null)
        assert(
          causes.exists {
            cause =>
              cause.isInstanceOf[IllegalArgumentException] &&
              Option(cause.getMessage).exists(_.contains(expectedMessage))
          },
          failure)

        assert(Bytes.toString(table.get(new Get(key)).getValue(family, qualifier)) == "first")
      } finally {
        table.close()
      }

      val rows = spark.read
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .option(HBaseTableCatalog.tableCatalog, keyCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .load()
        .select("a", "b", "value")
        .collect()
      assert(rows.toSeq == Seq(first))
    }
  }

  test("write and read NUL in a single row key") {
    val tableName = "test_single_key_with_nul"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val singleCatalog = s"""{
      |"table":{"namespace":"default", "name":"$tableName"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"value":{"cf":"$columnFamily", "col":"value", "type":"string"}
      |}
      |}""".stripMargin
    val key = "a\u0000b"
    val schema = StructType(Seq(StructField("key", StringType), StructField("value", StringType)))
    spark
      .createDataFrame(spark.sparkContext.parallelize(Seq(Row(key, "value"))), schema)
      .write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", singleCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .mode("append")
      .save()

    val rows = spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", singleCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
      .select("key", "value")
      .collect()
    assert(rows.length == 1)
    assert(rows.head.getString(0) == key)
    assert(rows.head.getString(1) == "value")
  }

  test("write and read DateType keeps the calendar date in a non-UTC time zone") {
    val tableName = "test_date_write"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val dateCatalog = s"""{
      |"table":{"namespace":"default", "name":"$tableName"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"d":{"cf":"$columnFamily", "col":"d", "type":"date"}
      |}
      |}""".stripMargin
    val previousTimeZone = TimeZone.getDefault
    // West of UTC, UTC midnight of a day still falls on the previous local day.
    TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
    try {
      val data = Seq("1960-06-01", "1970-01-01", "2024-01-15").zipWithIndex.map {
        case (d, i) => Row(s"row$i", Date.valueOf(d))
      }
      val schema = StructType(Seq(StructField("key", StringType), StructField("d", DateType)))
      spark
        .createDataFrame(spark.sparkContext.parallelize(data), schema)
        .write
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .option("catalog", dateCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .mode("append")
        .save()

      // Spark 3 stores java.sql.Date.getTime, i.e. local midnight in the JVM time zone.
      val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
      val table = connection.getTable(TableName.valueOf(tableName))
      try {
        data.foreach {
          r =>
            val cell = table
              .get(new Get(Bytes.toBytes(r.getString(0))))
              .getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("d"))
            assert(Bytes.toLong(cell) == r.getDate(1).getTime, r.getDate(1).toString)
        }
      } finally {
        table.close()
        connection.close()
      }

      val rows = spark.read
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .option("catalog", dateCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .load()
        .select("key", "d")
        .collect()
        .map(r => (r.getString(0), r.getDate(1).toString))
        .toSet
      assert(rows == data.map(r => (r.getString(0), r.getDate(1).toString)).toSet)
    } finally {
      TimeZone.setDefault(previousTimeZone)
      TEST_UTIL.deleteTable(TableName.valueOf(tableName))
    }
  }

  test("write and read TimestampType floors pre-epoch microseconds to milliseconds") {
    val tableName = "test_timestamp_write"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val timestampCatalog = s"""{
      |"table":{"namespace":"default", "name":"$tableName"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"ts":{"cf":"$columnFamily", "col":"ts", "type":"timestamp"}
      |}
      |}""".stripMargin
    try {
      // 1969-12-31 23:59:59.9985 UTC: -1500 microseconds, getTime == -2.
      val preEpoch = new Timestamp(-2L)
      preEpoch.setNanos(998500000)
      // 1970-01-01 00:00:01.5005 UTC: 1500500 microseconds, getTime == 1500.
      val postEpoch = new Timestamp(1500L)
      postEpoch.setNanos(500500000)
      val data = Seq(Row("pre", preEpoch), Row("post", postEpoch))
      val schema =
        StructType(Seq(StructField("key", StringType), StructField("ts", TimestampType)))
      spark
        .createDataFrame(spark.sparkContext.parallelize(data), schema)
        .write
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .option("catalog", timestampCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .mode("append")
        .save()

      // Spark 3 stores java.sql.Timestamp.getTime, which floors microseconds to milliseconds.
      val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
      val table = connection.getTable(TableName.valueOf(tableName))
      try {
        data.foreach {
          r =>
            val cell = table
              .get(new Get(Bytes.toBytes(r.getString(0))))
              .getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("ts"))
            assert(Bytes.toLong(cell) == r.getTimestamp(1).getTime, r.getString(0))
        }
      } finally {
        table.close()
        connection.close()
      }

      val rows = spark.read
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .option("catalog", timestampCatalog)
        .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
        .load()
        .select("key", "ts")
        .collect()
        .map(r => (r.getString(0), r.getTimestamp(1).getTime))
        .toSet
      assert(rows == data.map(r => (r.getString(0), r.getTimestamp(1).getTime)).toSet)
    } finally {
      TEST_UTIL.deleteTable(TableName.valueOf(tableName))
    }
  }

  test("write preserves null columns") {
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("name", StringType),
        StructField("age", StringType),
        StructField("salary", StringType)))
    val data = Seq(Row("wnull000", null, "40", "70000"), Row("wnull001", "Dave", null, null))
    val df = spark.createDataFrame(spark.sparkContext.parallelize(data), writeSchema)

    df.write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", writeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .mode("append")
      .save()

    val result = loadWriteTable().filter("key LIKE 'wnull%'").orderBy("key")
    assert(result.count() == 2)
    val rows = result.collect()
    assert(rows(0).getAs[String]("key") == "wnull000")
    assert(rows(0).getAs[String]("name") == null)
    assert(rows(0).getAs[String]("age") == "40")
    assert(rows(1).getAs[String]("key") == "wnull001")
    assert(rows(1).getAs[String]("name") == "Dave")
    assert(rows(1).getAs[String]("salary") == null)
  }

  test("write with short name 'hbase' alias") {
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("name", StringType),
        StructField("age", StringType),
        StructField("salary", StringType)))
    val data = Seq(Row("wshort000", "Eve", "28", "55000"))
    val df = spark.createDataFrame(spark.sparkContext.parallelize(data), writeSchema)

    df.write
      .format("hbase")
      .option("catalog", writeCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .mode("append")
      .save()

    val result = loadWriteTable().filter("key = 'wshort000'")
    assert(result.count() == 1)
    assert(result.first().getAs[String]("name") == "Eve")
  }

  // --- Streaming sink tests ---

  val streamTableName = "test_stream_sink"

  val streamCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$streamTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"name":{"cf":"$columnFamily", "col":"name", "type":"string"},
    |"age":{"cf":"$columnFamily", "col":"age", "type":"string"}
    |}
    |}""".stripMargin

  private def loadStreamTable() = {
    spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .load()
  }

  test("streaming sink writes and reads back") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData(("srow000", "Frank", "32"), ("srow001", "Grace", "27"))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query.awaitTermination()

    val result = loadStreamTable().orderBy("key").collect()
    assert(result.length == 2)
    assert(result(0).getAs[String]("key") == "srow000")
    assert(result(0).getAs[String]("name") == "Frank")
    assert(result(1).getAs[String]("key") == "srow001")
    assert(result(1).getAs[String]("age") == "27")
  }

  test("streaming sink with short name 'hbase' alias") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-alias-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData(("salias000", "Heidi", "41"))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("hbase")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query.awaitTermination()

    val result = loadStreamTable().filter("key = 'salias000'")
    assert(result.count() == 1)
    assert(result.first().getAs[String]("name") == "Heidi")
  }

  test("streaming sink handles multiple micro-batches") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-multi-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData(("smulti000", "Ivy", "33"))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query.awaitTermination()

    source.addData(("smulti001", "Jack", "29"), ("smulti002", "Kate", "36"))

    val query2 = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query2.awaitTermination()

    val result = loadStreamTable()
      .filter("key LIKE 'smulti%'")
      .orderBy("key")
      .collect()
    assert(result.length == 3)
    assert(result(0).getAs[String]("name") == "Ivy")
    assert(result(1).getAs[String]("name") == "Jack")
    assert(result(2).getAs[String]("name") == "Kate")
  }

  test("streaming sink preserves null columns") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-null-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData(("snull000", null, "40"), ("snull001", "Leo", null))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query.awaitTermination()

    val result = loadStreamTable()
      .filter("key LIKE 'snull%'")
      .orderBy("key")
      .collect()
    assert(result.length == 2)
    assert(result(0).getAs[String]("key") == "snull000")
    assert(result(0).getAs[String]("name") == null)
    assert(result(0).getAs[String]("age") == "40")
    assert(result(1).getAs[String]("key") == "snull001")
    assert(result(1).getAs[String]("name") == "Leo")
    assert(result(1).getAs[String]("age") == null)
  }

  test("streaming sink rejects null row key") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-nullkey-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData((null, "Mia", "25"))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    val ex = intercept[Exception] {
      query.awaitTermination()
    }
    assert(ex.getMessage != null)
  }

  test("streaming sink overwrites same row key across epochs") {
    val ss = spark
    import ss.implicits._

    val checkpointDir = Files.createTempDirectory("hbase-stream-overwrite-ckpt").toFile
    checkpointDir.deleteOnExit()

    implicit val sqlCtx = spark.sqlContext
    val source = MemoryStream[(String, String, String)]

    source.addData(("sover000", "Nora", "30"))

    val query = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query.awaitTermination()

    source.addData(("sover000", "Nora-Updated", "31"))

    val query2 = source
      .toDF()
      .toDF("key", "name", "age")
      .writeStream
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .option("catalog", streamCatalog)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option("checkpointLocation", checkpointDir.getAbsolutePath)
      .trigger(Trigger.AvailableNow())
      .start()

    query2.awaitTermination()

    val result = loadStreamTable().filter("key = 'sover000'").collect()
    assert(result.length == 1)
    assert(result(0).getAs[String]("name") == "Nora-Updated")
    assert(result(0).getAs[String]("age") == "31")
  }

  private def writeStream(df: DataFrame, options: Map[String, String]): Unit = {
    val checkpoint = TEST_UTIL.getDataTestDir(UUID.randomUUID().toString)
    df.writeStream
      .format("hbase")
      .options(options)
      .option(HBaseSparkConf.HBASE_CONFIG_LOCATION, configFile.getAbsolutePath)
      .option(HBaseSparkConf.BULKGET_SIZE, "1")
      .option("checkpointLocation", checkpoint.toString)
      .trigger(Trigger.AvailableNow())
      .start()
      .awaitTermination()
  }

  test("HBASE-30753 rejects narrowing before a stream can overwrite an existing row") {
    val ss = spark
    import ss.implicits._
    implicit val sqlCtx = spark.sqlContext
    val name = TableName.valueOf("stream_int_key")
    val options = Map(
      HBaseTableCatalog.TABLE_KEY -> name.getNameAsString,
      HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY -> "k INT :key, v STRING cf:v")
    val key = Bytes.toBytes(1)
    val family = Bytes.toBytes(columnFamily)
    val qualifier = Bytes.toBytes("v")
    Using.resource(TEST_UTIL.createTable(name, family)) {
      table =>
        table.put(new Put(key).addColumn(family, qualifier, Bytes.toBytes("one")))
        val region = TEST_UTIL.getMiniHBaseCluster.getRegions(name).get(0)
        val writes = region.getWriteRequestsCount
        assert(writes > 0)
        for (id <- Seq(4294967297L, 1L)) {
          val input = MemoryStream[(Long, String)]
          input.addData((id, "two"), (2L, "extra"))
          val error = intercept[StreamingQueryException] {
            writeStream(input.toDF().toDF("k", "v").repartition(2), options)
          }
          assert(error.getMessage.contains("Cannot write BIGINT to row key 'k' of type INT"))
          assert(region.getWriteRequestsCount == writes)
          val result = table.get(new Get(key))
          assert(Bytes.toString(result.getValue(family, qualifier)) == "one")
          assertSingleRow(table, key, "v", "one")
        }
    }
  }

  test("HBASE-30753 rejects an incompatible value before creating the table") {
    val ss = spark
    import ss.implicits._
    implicit val sqlCtx = spark.sqlContext
    val name = TableName.valueOf("stream_invalid_value")
    val options = Map(
      HBaseTableCatalog.TABLE_KEY -> name.getNameAsString,
      HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY -> "k STRING :key, v INT cf:v",
      HBaseTableCatalog.newTable -> "4")
    val input = MemoryStream[(String, Float)]
    input.addData(("a", 1.5f))
    val error = intercept[StreamingQueryException] {
      writeStream(input.toDF().toDF("k", "v"), options)
    }
    assert(error.getMessage.contains("Cannot write FLOAT to column 'v' of type INT"))
    assert(!TEST_UTIL.getAdmin.tableExists(name))
  }

  test("HBASE-30753 widens reordered numeric fields and preserves the DATE between them") {
    val ss = spark
    import ss.implicits._
    implicit val sqlCtx = spark.sqlContext
    val name = TableName.valueOf("stream_long_key")
    val json = s"""{
      |"table":{"name":"${name.getNameAsString}"},
      |"rowkey":"id",
      |"columns":{
      |"k":{"cf":"rowkey","col":"id","type":"bigint"},
      |"v":{"cf":"cf","col":"v","type":"double"},
      |"day":{"cf":"cf","col":"day","type":"date"},
      |"other":{"cf":"cf","col":"other","type":"string"}
      |}}""".stripMargin
    val day = Date.valueOf("2024-02-29")
    val input = MemoryStream[(Float, Date, Int)]
    input.addData((1.5f, day, -3))
    val family = Bytes.toBytes(columnFamily)
    Using.resource(TEST_UTIL.createTable(name, family)) {
      table =>
        writeStream(input.toDF().toDF("v", "day", "k"), Map("catalog" -> json))
        Using.resource(table.getScanner(new Scan())) {
          scanner =>
            val row = scanner.next()
            assert(row.getRow.sameElements(Bytes.toBytes(-3L)))
            assert(row.getValue(family, Bytes.toBytes("v")).sameElements(Bytes.toBytes(1.5d)))
            val dayBytes = row.getValue(family, Bytes.toBytes("day"))
            assert(dayBytes.sameElements(Bytes.toBytes(day.getTime)))
            assert(scanner.next() == null)
        }
    }
  }

  // --- Avro schema field tests ---

  val avroTableName = "test_avro"
  val avroWriteTableName = "test_avro_write"

  val avroSchemaString: String =
    s"""{"namespace": "example.avro",
       |   "type": "record", "name": "User",
       |    "fields": [
       |      {"name": "name", "type": "string"},
       |      {"name": "favorite_number", "type": ["int", "null"]},
       |      {"name": "favorite_color", "type": ["string", "null"]}
       |    ]
       |}""".stripMargin

  val avroSchema: Schema = new Schema.Parser().parse(avroSchemaString)

  val avroCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$avroTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"col1":{"cf":"$columnFamily", "col":"col1", "avro":"avroSchema"}
    |}
    |}""".stripMargin

  val avroWriteCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$avroWriteTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"col1":{"cf":"$columnFamily", "col":"col1", "avro":"avroSchema"}
    |}
    |}""".stripMargin

  private def populateAvroTestData(): Unit = {
    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    val table = connection.getTable(TableName.valueOf(avroTableName))
    try {
      for (i <- 0 until 10) {
        val key = f"arow$i%03d"
        val user = new GenericData.Record(avroSchema)
        user.put("name", s"name${"%03d".format(i)}")
        user.put("favorite_number", i)
        user.put("favorite_color", s"color${"%03d".format(i)}")
        val avroBytes = AvroSerdes.serialize(user, avroSchema)
        val put = new Put(Bytes.toBytes(key))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("col1"), avroBytes)
        table.put(put)
      }
    } finally {
      table.close()
      connection.close()
    }
  }

  private def loadAvroTable() = {
    spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .options(
        Map(
          "catalog" -> avroCatalog,
          "avroSchema" -> avroSchemaString,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath))
      .load()
  }

  test("read Avro fields from HBase") {
    val df = loadAvroTable()
    assert(df.count() == 10)
    val rows = df.orderBy("key").collect()
    assert(rows(0).getAs[String]("key") == "arow000")
    val struct0 = rows(0).getAs[Row]("col1")
    assert(struct0.getAs[String]("name") == "name000")
    assert(struct0.getAs[Int]("favorite_number") == 0)
    assert(struct0.getAs[String]("favorite_color") == "color000")
  }

  test("read a non-leading Avro string field with nested schema pruning enabled") {
    val colors = loadAvroTable().select("col1.favorite_color").collect().map(_.getString(0))
    assert(colors.sorted.toSeq == (0 until 10).map(i => f"color$i%03d"))
  }

  test("read a non-leading Avro integer field with nested schema pruning enabled") {
    val numbers = loadAvroTable().select("col1.favorite_number").collect().map(_.getInt(0))
    assert(numbers.sorted.toSeq == (0 until 10))
  }

  test("write and read Avro fields round-trip") {
    val df = loadAvroTable()

    df.write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .options(
        Map(
          "catalog" -> avroWriteCatalog,
          "avroSchema" -> avroSchemaString,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath))
      .mode("append")
      .save()

    val result = spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .options(
        Map(
          "catalog" -> avroWriteCatalog,
          "avroSchema" -> avroSchemaString,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath))
      .load()

    assert(result.count() == 10)
    val rows = result.orderBy("key").collect()
    assert(rows(5).getAs[String]("key") == "arow005")
    val struct5 = rows(5).getAs[Row]("col1")
    assert(struct5.getAs[String]("name") == "name005")
    assert(struct5.getAs[Int]("favorite_number") == 5)
    assert(struct5.getAs[String]("favorite_color") == "color005")
  }

  test("Avro filtered query on nested struct field") {
    val df = loadAvroTable()
    val filtered = df.filter("col1.name = 'name005'")
    assert(filtered.count() == 1)
    val row = filtered.first()
    assert(row.getAs[String]("key") == "arow005")
    val struct = row.getAs[Row]("col1")
    assert(struct.getAs[String]("favorite_color") == "color005")
  }

  // --- Avro primitive type tests ---

  val avroPrimitiveTableName = "test_avro_primitive"

  val avroPrimitiveSchemaString: String = """{"type": "int"}"""

  val avroPrimitiveCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$avroPrimitiveTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"col1":{"cf":"$columnFamily", "col":"col1", "avro":"avroPrimitiveSchema"}
    |}
    |}""".stripMargin

  // --- Avro complex type (array/map) tests ---

  val avroComplexTableName = "test_avro_complex"

  val avroComplexSchemaString: String =
    s"""{"namespace": "example.avro",
       |   "type": "record", "name": "ComplexRecord",
       |   "fields": [
       |     {"name": "label", "type": "string"},
       |     {"name": "tags", "type": {"type": "array", "items": "string"}},
       |     {"name": "attrs", "type": {"type": "map", "values": "string"}}
       |   ]
       |}""".stripMargin

  val avroComplexSchema: Schema = new Schema.Parser().parse(avroComplexSchemaString)

  val avroComplexCatalog: String = s"""{
    |"table":{"namespace":"default", "name":"$avroComplexTableName"},
    |"rowkey":"key",
    |"columns":{
    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
    |"col1":{"cf":"$columnFamily", "col":"col1", "avro":"avroComplexSchema"}
    |}
    |}""".stripMargin

  private def populateAvroComplexTestData(): Unit = {
    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    val table = connection.getTable(TableName.valueOf(avroComplexTableName))
    try {
      for (i <- 0 until 5) {
        val key = f"crow$i%03d"
        val record = new GenericData.Record(avroComplexSchema)
        record.put("label", s"label${"%03d".format(i)}")
        val tags = new java.util.ArrayList[String]()
        tags.add(s"tag${i}a")
        tags.add(s"tag${i}b")
        record.put("tags", tags)
        val attrs = new java.util.HashMap[String, String]()
        attrs.put("color", s"color$i")
        attrs.put("size", s"size$i")
        record.put("attrs", attrs)
        val avroBytes = AvroSerdes.serialize(record, avroComplexSchema)
        val put = new Put(Bytes.toBytes(key))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("col1"), avroBytes)
        table.put(put)
      }
    } finally {
      table.close()
      connection.close()
    }
  }

  test("read Avro fields with nested array and map types") {
    populateAvroComplexTestData()
    val df = spark.read
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .options(
        Map(
          "catalog" -> avroComplexCatalog,
          "avroComplexSchema" -> avroComplexSchemaString,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath))
      .load()

    val rows = df.orderBy("key").collect()
    assert(rows.length == 5)

    val struct0 = rows(0).getAs[Row]("col1")
    assert(struct0.getAs[String]("label") == "label000")
    val tags0 = struct0.getSeq[String](struct0.fieldIndex("tags"))
    assert(tags0.toSeq == Seq("tag0a", "tag0b"))
    val attrs0 = struct0.getMap[String, String](struct0.fieldIndex("attrs"))
    assert(attrs0("color") == "color0")
    assert(attrs0("size") == "size0")

    val struct3 = rows(3).getAs[Row]("col1")
    assert(struct3.getAs[String]("label") == "label003")
    val tags3 = struct3.getSeq[String](struct3.fieldIndex("tags"))
    assert(tags3.toSeq == Seq("tag3a", "tag3b"))
    val attrs3 = struct3.getMap[String, String](struct3.fieldIndex("attrs"))
    assert(attrs3("color") == "color3")
    assert(attrs3("size") == "size3")
  }

  test("write Avro primitive type field") {
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("col1", org.apache.spark.sql.types.IntegerType)))
    val rows = (0 until 5).map(i => Row(f"prow$i%03d", 100 + i))
    val writeDF = spark.createDataFrame(spark.sparkContext.parallelize(rows), writeSchema)

    writeDF.write
      .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
      .options(
        Map(
          "catalog" -> avroPrimitiveCatalog,
          "avroPrimitiveSchema" -> avroPrimitiveSchemaString,
          HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath))
      .mode("append")
      .save()

    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    val table = connection.getTable(TableName.valueOf(avroPrimitiveTableName))
    try {
      val result0 = table.get(new Get(Bytes.toBytes("prow000")))
      val value0 = result0.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("col1"))
      assert(Bytes.toInt(value0) == 100)

      val result4 = table.get(new Get(Bytes.toBytes("prow004")))
      val value4 = result4.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("col1"))
      assert(Bytes.toInt(value4) == 104)
    } finally {
      table.close()
      connection.close()
    }
  }

  test("write and read top-level Avro enum and fixed fields") {
    val testTable = TableName.valueOf("test_avro_enum_fixed")
    val catalog = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"color":{"cf":"$columnFamily", "col":"color", "avro":"colorSchema"},
      |"hash":{"cf":"$columnFamily", "col":"hash", "avro":"hashSchema"}
      |}}""".stripMargin
    val options = Map(
      "catalog" -> catalog,
      "colorSchema" ->
        """["null", {"type":"enum","name":"Color","symbols":["RED","GREEN","BLUE"]}]""",
      "hashSchema" -> """{"type":"fixed","name":"Hash","size":2}""",
      HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("color", StringType),
        StructField("hash", BinaryType)))
    val rows = Seq(
      Row("row0", "RED", Array[Byte](0, 1)),
      Row("row1", "BLUE", Array[Byte](-1, 2)),
      Row("row2", null, Array[Byte](3, 4)))
    TEST_UTIL.createTable(testTable, Bytes.toBytes(columnFamily))
    try {
      spark
        .createDataFrame(spark.sparkContext.parallelize(rows), writeSchema)
        .write
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .options(options)
        .mode("append")
        .save()

      val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
      val table = connection.getTable(testTable)
      try {
        val result = table.get(new Get(Bytes.toBytes("row1")))
        val color = result.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("color"))
        val hash = result.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("hash"))
        assert(Bytes.toString(color) == "BLUE")
        assert(hash.sameElements(Array[Byte](-1, 2)))
      } finally {
        table.close()
        connection.close()
      }

      val actual = spark.read
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .options(options)
        .load()
        .select("key", "color", "hash")
        .collect()
        .sortBy(_.getString(0))
      assert(
        actual.map(r => (r.getString(0), r.getString(1))).toSeq ==
          Seq(("row0", "RED"), ("row1", "BLUE"), ("row2", null)))
      actual.zip(rows).foreach {
        case (read, written) =>
          assert(read.getAs[Array[Byte]](2).sameElements(written.getAs[Array[Byte]](2)))
      }
    } finally {
      TEST_UTIL.deleteTable(testTable)
    }
  }

  test("write and read a nullable top-level Avro record field") {
    val testTable = TableName.valueOf("test_avro_nullable_record")
    val catalog = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"id":{"cf":"$columnFamily", "col":"id", "type":"string"},
      |"person":{"cf":"$columnFamily", "col":"person", "avro":"personSchema"}
      |}}""".stripMargin
    val personSchema =
      """{"type":"record","name":"Person","fields":[""" +
        """{"name":"name","type":"string"},{"name":"age","type":"int"}]}"""
    val options = Map(
      "catalog" -> catalog,
      "personSchema" -> s"""["null", $personSchema]""",
      HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val personType = StructType(
      Seq(
        StructField("name", StringType, nullable = false),
        StructField("age", IntegerType, nullable = false)))
    val writeSchema = StructType(
      Seq(
        StructField("key", StringType),
        StructField("id", StringType),
        StructField("person", personType)))
    val rows = Seq(
      Row("row0", "id0", Row("alice", 30)),
      Row("row1", "id1", null),
      Row("row2", "id2", Row("bob", 41)))
    TEST_UTIL.createTable(testTable, Bytes.toBytes(columnFamily))
    try {
      spark
        .createDataFrame(spark.sparkContext.parallelize(rows), writeSchema)
        .write
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .options(options)
        .mode("append")
        .save()

      // The union index is not stored: the cell holds the record's Avro encoding.
      val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
      val table = connection.getTable(testTable)
      try {
        val result = table.get(new Get(Bytes.toBytes("row2")))
        val person = result.getValue(Bytes.toBytes(columnFamily), Bytes.toBytes("person"))
        val record = AvroSerdes.deserialize(person, new Schema.Parser().parse(personSchema))
        assert(record.get("name").toString == "bob")
        assert(record.get("age") == 41)
      } finally {
        table.close()
        connection.close()
      }

      val actual = spark.read
        .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
        .options(options)
        .load()
        .select("key", "id", "person")
        .collect()
        .sortBy(_.getString(0))
      assert(actual.toSeq == rows)
    } finally {
      TEST_UTIL.deleteTable(testTable)
    }
  }

  private def checkTypeAwarePredicates(
      name: String,
      dataType: String,
      values: Seq[Any],
      predicates: Seq[String],
      rowKey: Boolean,
      avroSchema: Option[String] = None,
      encodedValues: Option[Seq[Array[Byte]]] = None): Unit = {
    require(encodedValues.forall(_.size == values.size), "Expected one encoding per input value")
    val testTable = TableName.valueOf(s"type_aware_${name}_${if (rowKey) "key" else "column"}")
    val valueType =
      if (avroSchema.isDefined) "\"avro\":\"valueSchema\"" else s""""type":"$dataType""""
    val valueFamily = if (rowKey) "rowkey" else columnFamily
    val rowKeyName = if (rowKey) "value" else "key"
    val keyColumn = if (rowKey) "" else """"key":{"cf":"rowkey", "col":"key", "type":"string"},"""
    val json = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"$rowKeyName",
      |"columns":{
      |$keyColumn
      |"value":{"cf":"$valueFamily", "col":"value", $valueType},
      |"id":{"cf":"$columnFamily", "col":"id", "type":"string"},
      |"safe":{"cf":"$columnFamily", "col":"safe", "type":"int"}
      |}}""".stripMargin
    val options = Map(
      HBaseTableCatalog.tableCatalog -> json,
      "valueSchema" -> avroSchema.getOrElse(
        "")) + (HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val field = HBaseTableCatalog(options).getField("value")
    val testValues = if (rowKey) values else values :+ null
    val rows = testValues.zipWithIndex.map { case (value, i) => Row(value, s"id$i", i) }
    val expectedSchema = StructType(
      Seq(
        StructField("value", field.dt),
        StructField("id", StringType),
        StructField("safe", IntegerType)))
    // Materialized input prevents the reference predicates from reaching the connector.
    val reference = spark.createDataFrame(spark.sparkContext.parallelize(rows), expectedSchema)
    val table = TEST_UTIL.createTable(testTable, Bytes.toBytes(columnFamily))
    try {
      rows.foreach {
        row =>
          val index = row.getInt(2)
          def valueBytes: Array[Byte] =
            encodedValues.fold(Utils.toBytes(row.get(0), field))(_(index))
          val key = if (rowKey) valueBytes else Bytes.toBytes(s"key$index")
          val put = new Put(key)
          put.addColumn(
            Bytes.toBytes(columnFamily),
            Bytes.toBytes("id"),
            Bytes.toBytes(row.getString(1)))
          put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("safe"), Bytes.toBytes(index))
          if (!rowKey && !row.isNullAt(0)) {
            put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("value"), valueBytes)
          }
          table.put(put)
      }
      if (rowKey && field.dt == BooleanType) {
        for (enabled <- Seq(true, false)) {
          val settings = options + (HBaseSparkConf.PUSHDOWN_COLUMN_FILTER -> enabled.toString)
          val builder = new HBaseScanBuilder(HBaseTableCatalog(settings).toDataType, settings)
          builder.pushFilters(Array(EqualTo("value", true)))
          val partitions = builder.build().toBatch.planInputPartitions()
          assert(partitions.length == 1)
          val partition = partitions.head.asInstanceOf[HBaseInputPartition]
          assert(partition.points.isEmpty && partition.scanRanges.size == 1)
          val range = partition.scanRanges.head
          assert(range.lower.forall(_.b.isEmpty) && range.upper.isEmpty)
        }
      }
      val combined = predicates ++ Seq(
        s"(${predicates.head}) AND safe >= 1",
        s"(${predicates.head}) OR safe = 0",
        s"((${predicates.head}) OR safe = 0) AND safe < 4") ++
        (if (rowKey) Seq.empty else Seq("value IS NULL", "value IS NOT NULL"))
      combined.foreach {
        predicate =>
          val expected =
            reference.filter(predicate).select("id").collect().map(_.getString(0)).sorted.toSeq
          for (enabled <- Seq(true, false)) {
            val actual = spark.read
              .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
              .options(options)
              .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
              .load()
              .filter(predicate)
              .select("id")
              .collect()
              .map(_.getString(0))
              .sorted
              .toSeq
            assert(
              actual == expected,
              s"$name rowKey=$rowKey pushdown=$enabled predicate=$predicate")
          }
      }
    } finally {
      table.close()
      TEST_UTIL.deleteTable(testTable)
    }
  }

  private def readPushedKeys(builder: HBaseScanBuilder): Seq[String] = {
    builder.pruneColumns(StructType(Seq(StructField("key", StringType))))
    val batch = builder.build().toBatch
    val factory = batch.createReaderFactory()
    batch.planInputPartitions().toSeq.flatMap {
      partition =>
        val reader = factory.createReader(partition)
        val keys = scala.collection.mutable.ArrayBuffer.empty[String]
        try {
          while (reader.next()) keys += reader.get().getUTF8String(0).toString
          keys.toSeq
        } finally {
          reader.close()
        }
    }
  }

  test("HBASE-30614 Boolean OR with IS NULL on another column keeps rows with empty strings") {
    val testTable = TableName.valueOf("boolean_or_null")
    val json = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"flag":{"cf":"$columnFamily", "col":"flag", "type":"boolean"},
      |"note":{"cf":"$columnFamily", "col":"note", "type":"string"}
      |}}""".stripMargin
    val provider = "org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider"
    val options = Map(
      HBaseTableCatalog.tableCatalog -> json,
      HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val family = Bytes.toBytes(columnFamily)
    val table = TEST_UTIL.createTable(testTable, family)
    try {
      val sql = spark
      import sql.implicits._
      Seq(
        ("emptyNote", true, ""),
        ("missingNote", true, null),
        ("falseFlag", false, "x"),
        ("neither", true, "x"))
        .toDF("key", "flag", "note")
        .write
        .format(provider)
        .options(options)
        .mode("append")
        .save()

      // The connector reads both notes as null, but only one has a cell in HBase.
      def note(key: String): Array[Byte] =
        table.get(new Get(Bytes.toBytes(key))).getValue(family, Bytes.toBytes("note"))
      val empty = note("emptyNote")
      assert(empty != null && empty.isEmpty)
      assert(note("missingNote") == null)

      for (enabled <- Seq(false, true)) {
        val keys = sql.read
          .format(provider)
          .options(options)
          .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
          .load()
          .filter("flag = false OR note IS NULL")
          .select("key")
          .collect()
          .map(_.getString(0))
          .sorted
          .toSeq
        assert(keys == Seq("emptyNote", "falseFlag", "missingNote"), s"pushdown=$enabled")
      }
    } finally {
      table.close()
      TEST_UTIL.deleteTable(testTable)
    }
  }

  test("HBASE-30614 filter Boolean cells on the server before Spark rechecks them") {
    val testTable = TableName.valueOf("boolean_pushdown")
    val json = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"flag":{"cf":"$columnFamily", "col":"flag", "type":"boolean"}
      |}}""".stripMargin
    val options = Map(
      HBaseTableCatalog.tableCatalog -> json,
      HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val family = Bytes.toBytes(columnFamily)
    val flag = Bytes.toBytes("flag")
    val table = TEST_UTIL.createTable(testTable, family, 2)
    try {
      val puts = new java.util.ArrayList[Put]()
      for (i <- 0 until 100) {
        val put = new Put(Bytes.toBytes(s"r$i"))
        if (i == 0) put.addColumn(family, flag, 1L, Array[Byte](0))
        val bytes = if (i == 0) Array[Byte](1) else Array[Byte](0, 1)
        puts.add(put.addColumn(family, flag, 2L, bytes))
      }
      table.put(puts)

      // Read the connector output directly. A Spark SQL query would mask a missing filter.
      def scan(filter: Filter, settings: Map[String, String] = options): Seq[String] = {
        val builder = new HBaseScanBuilder(HBaseTableCatalog(settings).toDataType, settings)
        builder.pushFilters(Array(filter))
        readPushedKeys(builder)
      }
      val yes = EqualTo("flag", true)
      val no = EqualTo("flag", false)
      val falseKeys = (1 until 100).map(i => s"r$i").sorted
      assert(scan(yes) == Seq("r0"))
      assert(scan(yes, options + (HBaseSparkConf.MAX_VERSIONS -> "1")) == Seq("r0"))
      assert(scan(no).sorted == falseKeys)
      assert(scan(Not(yes)).sorted == falseKeys)
      val point = EqualTo("key", "r0")
      assert(scan(And(point, yes)) == Seq("r0"))
      assert(scan(And(point, no)).isEmpty)
      assert(scan(yes, options + (HBaseSparkConf.PUSHDOWN_COLUMN_FILTER -> "false")).size == 100)
      for (encoder <- Seq(classOf[UnverifiedQueryEncoder].getName, "missing.QueryEncoder")) {
        assert(scan(yes, options + (HBaseSparkConf.QUERY_ENCODER -> encoder)).size == 100)
      }
      val versions = options + (HBaseSparkConf.MAX_VERSIONS -> "2")
      assert(scan(yes, versions).size == 100)

      table.put(new Put(Bytes.toBytes("empty")).addColumn(family, flag, Array.empty[Byte]))
      def keys(settings: Map[String, String], predicate: String): Seq[String] =
        spark.read
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .options(settings)
          .load()
          .filter(predicate)
          .select("key")
          .collect()
          .map(_.getString(0))
          .sorted
          .toSeq
      assert(keys(versions, "flag = true") == Seq("r0"))
      assert(keys(options, "flag = false") == falseKeys)
      assert(keys(options, "flag IS NULL") == Seq("empty"))
      assert(keys(options, "flag = true OR flag IS NULL") == Seq("empty", "r0"))
    } finally {
      table.close()
      TEST_UTIL.deleteTable(testTable)
    }
  }

  for (rowKey <- Seq(false, true)) {
    test(s"HBASE-30614 Boolean comparisons match Spark, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "boolean",
        "boolean",
        Seq(true, true, false, true, true, false, true),
        Seq(
          "value = true",
          "value >= true",
          "value = false",
          "value < true",
          "value > false",
          "value <= false",
          "value >= false",
          "value <= true",
          "value > true",
          "value < false",
          "value = true OR id = 'id2'",
          "id = 'id1' OR NOT value"),
        rowKey,
        // The connector's writer only emits 0xff for true.
        encodedValues = Some(
          Seq(
            Array[Byte](1),
            Array(0xff.toByte),
            Array[Byte](0),
            Array[Byte](2),
            Array(0x80.toByte),
            Array[Byte](0, 1),
            Array[Byte](1, 0))))
    }

    test(s"HBASE-30510 byte comparisons match Spark, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "byte",
        "byte",
        Seq(Byte.MinValue, -1.toByte, 0.toByte, 1.toByte, 2.toByte, Byte.MaxValue),
        Seq("value < 0", "value <= 1", "value > 1", "value >= 127", "value = 2"),
        rowKey)
    }
    test(s"HBASE-30510 date comparisons match Spark, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "date",
        "date",
        Seq("1969-12-31", "1970-01-01", "2026-01-01").map(java.sql.Date.valueOf),
        Seq("value < DATE '1970-01-01'", "value >= DATE '2026-01-01'", "value = DATE '2026-01-01'"),
        rowKey)
    }
    test(s"HBASE-30510 timestamp comparisons match Spark, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "timestamp",
        "timestamp",
        Seq("1969-12-31 23:59:59.999", "1970-01-01 00:00:00", "2026-01-01 00:00:00.123")
          .map(java.sql.Timestamp.valueOf),
        Seq(
          "value < TIMESTAMP '1970-01-01 00:00:00'",
          "value > TIMESTAMP '2026-01-01 00:00:00.122999'",
          "value <= TIMESTAMP '2026-01-01 00:00:00.123'",
          "value = TIMESTAMP '2026-01-01 00:00:00.123456'"),
        rowKey)
    }
    test(s"HBASE-30510 decimal comparisons match Spark, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "decimal",
        "decimal(10,2)",
        Seq("-2.00", "0.00", "1.0", "1.00", "2.00").map(new java.math.BigDecimal(_)),
        Seq("value < 0", "value > 1", "value >= 1", "value = 1.00"),
        rowKey)
    }
    test(s"HBASE-30510 floating point comparisons match Spark, rowKey=$rowKey") {
      val doubles = Seq(
        Double.NegativeInfinity,
        -1.0d,
        -0.0d,
        0.0d,
        1.0d,
        Double.PositiveInfinity,
        Double.NaN,
        java.lang.Double.longBitsToDouble(0x7ff8000000000001L))
      val floats = Seq(
        Float.NegativeInfinity,
        -1.0f,
        -0.0f,
        0.0f,
        1.0f,
        Float.PositiveInfinity,
        Float.NaN,
        java.lang.Float.intBitsToFloat(0x7fc00001))
      for ((name, values) <- Seq[(String, Seq[Any])]("double" -> doubles, "float" -> floats)) {
        checkTypeAwarePredicates(
          name,
          name,
          values,
          Seq(
            "value >= 0",
            "value = 0",
            s"value > CAST('Infinity' AS $name)",
            s"value = CAST('NaN' AS $name)"),
          rowKey)
      }
    }
    test(s"HBASE-30510 safe integer ranges remain correct, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "int",
        "int",
        Seq(Int.MinValue, -1, 0, 1, 2, Int.MaxValue),
        Seq("value < 0", "value <= 1", "value > 1", "value >= 2147483647", "value = -1"),
        rowKey)
    }
  }

  test("HBASE-30510 Avro record comparisons use Spark evaluation") {
    checkTypeAwarePredicates(
      "avro",
      "struct<number:int>",
      Seq(Row(-2), Row(0), Row(2)),
      Seq("value > named_struct('number', 0)", "value = named_struct('number', 2)"),
      rowKey = false,
      avroSchema = Some(
        """{"type":"record","name":"TypeAwareValue","fields":[{"name":"number","type":"int"}]}"""))
  }

  for (rowKey <- Seq(false, true)) {
    test(s"HBASE-30510 primitive Avro comparisons use Spark evaluation, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "avro_int",
        "int",
        Seq(-2, 0, 2, 100),
        Seq("value > 0", "value = 100", "value < 0", "value = 1"),
        rowKey = rowKey,
        avroSchema = Some("\"int\""))
    }

    test(s"HBASE-30510 nullable primitive Avro comparisons use Spark evaluation, rowKey=$rowKey") {
      checkTypeAwarePredicates(
        "avro_nullable_int",
        "int",
        Seq(-2, 0, 2, 100),
        Seq("value > 0", "value = 100", "value < 0", "value = 1"),
        rowKey = rowKey,
        avroSchema = Some("""["null", "int"]"""))
    }
  }

  test("HBASE-30510 filters preserve complete rows across batching and pread switches") {
    val testTable = TableName.valueOf("type_aware_sparse_null")
    val json = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"b":{"cf":"$columnFamily", "col":"b", "type":"byte"},
      |"s":{"cf":"$columnFamily", "col":"a_s", "type":"string"},
      |"late":{"cf":"$columnFamily", "col":"z_s", "type":"string"}
      |}}""".stripMargin
    val options = Map(HBaseTableCatalog.tableCatalog -> json) +
      (HBaseSparkConf.HBASE_CONFIG_LOCATION -> configFile.getAbsolutePath)
    val family = ColumnFamilyDescriptorBuilder
      .newBuilder(Bytes.toBytes(columnFamily))
      .setConfiguration("hbase.storescanner.pread.max.bytes", "1024")
      .build()
    val descriptor = TableDescriptorBuilder.newBuilder(testTable).setColumnFamily(family).build()
    val table = TEST_UTIL.createTable(descriptor, Array(Bytes.toBytes(columnFamily)))
    try {
      // This row exists only through a qualifier absent from the catalog and projection.
      val sparse = new Put(Bytes.toBytes("a"))
      sparse.addColumn(
        Bytes.toBytes(columnFamily),
        Bytes.toBytes("unmapped"),
        Bytes.toBytes("exists"))
      table.put(sparse)
      for ((key, value) <- Seq("b" -> 2.toByte, "c" -> 0.toByte)) {
        val put = new Put(Bytes.toBytes(key))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Array(value))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a_s"), Bytes.toBytes("present"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("z_s"), Bytes.toBytes("present"))
        // Cross the PREAD threshold between the first and last mapped columns.
        for (qualifier <- Seq("u0", "u1")) {
          put.addColumn(
            Bytes.toBytes(columnFamily),
            Bytes.toBytes(qualifier),
            Array.fill[Byte](8192)(7))
        }
        table.put(put)
      }
      // Exercise StoreScanner's disk-read path, not just MemStore reads.
      TEST_UTIL.flush(testTable)
      assert(
        table.getDescriptor
          .getColumnFamily(Bytes.toBytes(columnFamily))
          .getConfiguration
          .get("hbase.storescanner.pread.max.bytes") == "1024")
      val predicates = Seq(
        "b > 1 OR s IS NULL" -> Seq("a", "b"),
        "b > 1 OR NOT (s IS NOT NULL)" -> Seq("a", "b"),
        "NOT (s <=> 'present')" -> Seq("a"),
        "s <=> NULL" -> Seq("a"),
        "s IS NULL" -> Seq("a"),
        "s IS NOT NULL" -> Seq("b", "c"),
        "late IS NULL" -> Seq("a"),
        "late IS NOT NULL" -> Seq("b", "c"),
        "key = 'a' AND (b > 1 OR s IS NULL)" -> Seq("a"),
        "key = 'a' AND NOT (s <=> 'present')" -> Seq("a"),
        "key = 'b' AND (b > 1 OR s IS NULL)" -> Seq("b"),
        "s IS NULL OR key = 'c'" -> Seq("a", "c"),
        "(key = 'a' OR b > 1) AND s IS NULL" -> Seq("a"),
        "key >= 'b' AND (b > 1 OR s IS NULL)" -> Seq("b"))
      for ((predicate, expected) <- predicates;
        enabled <- Seq(true, false);
        batchSize <- Seq(None, Some(1), Some(2))) {
        val reader = spark.read
          .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
          .options(options)
          .option(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER, enabled.toString)
        batchSize.foreach(size => reader.option(HBaseSparkConf.QUERY_BATCHSIZE, size.toString))
        val actual = reader
          .load()
          .filter(predicate)
          .select("key")
          .collect()
          .map(_.getString(0))
          .sorted
          .toSeq
        assert(actual == expected, s"pushdown=$enabled batchSize=$batchSize predicate=$predicate")
      }

      // Bypass Catalyst so inferred IsNotNull filters cannot hide the non-NULL batch guard.
      val directReads = Seq(
        (EqualTo("s", "present"), "-1", Seq("b", "c")),
        (EqualTo("s", "present"), "0", Seq("b", "c")),
        (EqualTo("s", "present"), "1", Seq("b", "c")),
        (EqualTo("s", "present"), "2", Seq("b", "c")),
        // Get-only reads must not parse an unused cell-batch option.
        (EqualTo("key", "b"), "unused", Seq("b")))
      for ((filter, batchSize, expected) <- directReads) {
        val builder = new HBaseScanBuilder(
          HBaseTableCatalog(options).toDataType,
          options + (HBaseSparkConf.QUERY_BATCHSIZE -> batchSize))
        assert(builder.pushFilters(Array(filter)).toSeq == Seq(filter))
        assert(builder.pushedFilters().toSeq == Seq(filter))
        val actual = readPushedKeys(builder)
        assert(actual.sorted == expected, s"pushed filter=$filter batchSize=$batchSize")
      }
    } finally {
      table.close()
      TEST_UTIL.deleteTable(testTable)
    }
  }

}
