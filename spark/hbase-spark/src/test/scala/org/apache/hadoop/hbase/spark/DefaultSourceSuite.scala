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

import java.sql.{Date, Timestamp}
import org.apache.avro.Schema
import org.apache.avro.generic.GenericData
import org.apache.hadoop.hbase.{HBaseTestingUtility, TableName}
import org.apache.hadoop.hbase.client.{ColumnFamilyDescriptorBuilder, ConnectionFactory, Get, Put, TableDescriptorBuilder}
import org.apache.hadoop.hbase.spark.datasources.{HBaseSparkConf, HBaseTableCatalog, Utils}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.{SparkConf, SparkContext}
import org.apache.spark.sql.{DataFrame, Row, SQLContext}
import org.apache.spark.sql.functions._
import org.apache.spark.sql.sources.{And, EqualTo, Filter, GreaterThan, Not, Or}
import org.apache.spark.sql.types.{BooleanType, IntegerType, StringType, StructField, StructType}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach, FunSuite}
import org.xml.sax.SAXParseException

case class HBaseRecord(
    col0: String,
    col1: Boolean,
    col2: Double,
    col3: Float,
    col4: Int,
    col5: Long,
    col6: Short,
    col7: String,
    col8: Byte)

object HBaseRecord {
  def apply(i: Int, t: String): HBaseRecord = {
    val s = s"""row${"%03d".format(i)}"""
    HBaseRecord(
      s,
      i % 2 == 0,
      i.toDouble,
      i.toFloat,
      i,
      i.toLong,
      i.toShort,
      s"String$i: $t",
      i.toByte)
  }
}

case class AvroHBaseKeyRecord(col0: Array[Byte], col1: Array[Byte])

object AvroHBaseKeyRecord {
  val schemaString =
    s"""{"namespace": "example.avro",
        |   "type": "record",      "name": "User",
        |    "fields": [      {"name": "name", "type": "string"},
        |      {"name": "favorite_number",  "type": ["int", "null"]},
        |        {"name": "favorite_color", "type": ["string", "null"]}      ]    }""".stripMargin

  val avroSchema: Schema = {
    val p = new Schema.Parser
    p.parse(schemaString)
  }

  def apply(i: Int): AvroHBaseKeyRecord = {
    val user = new GenericData.Record(avroSchema);
    user.put("name", s"name${"%03d".format(i)}")
    user.put("favorite_number", i)
    user.put("favorite_color", s"color${"%03d".format(i)}")
    val avroByte = AvroSerdes.serialize(user, avroSchema)
    AvroHBaseKeyRecord(avroByte, avroByte)
  }
}

class UnverifiedQueryEncoder extends datasources.NaiveEncoder

class DefaultSourceSuite
    extends FunSuite
    with BeforeAndAfterEach
    with BeforeAndAfterAll
    with Logging {
  @transient var sc: SparkContext = null
  private var suiteHBaseContext: HBaseContext = _
  var TEST_UTIL: HBaseTestingUtility = new HBaseTestingUtility

  val t1TableName = "t1"
  val t2TableName = "t2"
  val t3TableName = "t3"
  val columnFamily = "c"

  val timestamp = 1234567890000L
  val decimal = new java.math.BigDecimal("1234.56")

  var sqlContext: SQLContext = null
  var df: DataFrame = null

  override def beforeAll() {

    TEST_UTIL.startMiniCluster

    logInfo(" - minicluster started")
    try
      TEST_UTIL.deleteTable(TableName.valueOf(t1TableName))
    catch {
      case e: Exception => logInfo(" - no table " + t1TableName + " found")
    }
    try
      TEST_UTIL.deleteTable(TableName.valueOf(t2TableName))
    catch {
      case e: Exception => logInfo(" - no table " + t2TableName + " found")
    }
    try
      TEST_UTIL.deleteTable(TableName.valueOf(t3TableName))
    catch {
      case e: Exception => logInfo(" - no table " + t3TableName + " found")
    }

    logInfo(" - creating table " + t1TableName)
    TEST_UTIL.createTable(TableName.valueOf(t1TableName), Bytes.toBytes(columnFamily))
    logInfo(" - created table")
    logInfo(" - creating table " + t2TableName)
    TEST_UTIL.createTable(TableName.valueOf(t2TableName), Bytes.toBytes(columnFamily))
    logInfo(" - created table")
    logInfo(" - creating table " + t3TableName)
    TEST_UTIL.createTable(TableName.valueOf(t3TableName), Bytes.toBytes(columnFamily))
    logInfo(" - created table")

    val sparkConf = new SparkConf
    sparkConf.set(HBaseSparkConf.QUERY_CACHEBLOCKS, "true")
    sparkConf.set(HBaseSparkConf.QUERY_BATCHSIZE, "100")
    sparkConf.set(HBaseSparkConf.QUERY_CACHEDROWS, "100")

    sc = new SparkContext("local", "test", sparkConf)

    val connection = ConnectionFactory.createConnection(TEST_UTIL.getConfiguration)
    try {
      val t1Table = connection.getTable(TableName.valueOf(t1TableName))

      try {
        var put = new Put(Bytes.toBytes("get1"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo1"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("1"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(1))
        t1Table.put(put)
        put = new Put(Bytes.toBytes("get2"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo2"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("4"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(4))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("z"), Bytes.toBytes("FOO"))
        t1Table.put(put)
        put = new Put(Bytes.toBytes("get3"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo3"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("8"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(8))
        t1Table.put(put)
        put = new Put(Bytes.toBytes("get4"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo4"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("10"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(10))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("z"), Bytes.toBytes("BAR"))
        t1Table.put(put)
        put = new Put(Bytes.toBytes("get5"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo5"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("8"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(8))
        t1Table.put(put)
      } finally {
        t1Table.close()
      }

      val t2Table = connection.getTable(TableName.valueOf(t2TableName))

      try {
        var put = new Put(Bytes.toBytes(1))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo1"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("1"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(1))
        t2Table.put(put)
        put = new Put(Bytes.toBytes(2))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo2"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("4"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(4))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("z"), Bytes.toBytes("FOO"))
        t2Table.put(put)
        put = new Put(Bytes.toBytes(3))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo3"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("8"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(8))
        t2Table.put(put)
        put = new Put(Bytes.toBytes(4))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo4"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("10"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(10))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("z"), Bytes.toBytes("BAR"))
        t2Table.put(put)
        put = new Put(Bytes.toBytes(5))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("a"), Bytes.toBytes("foo5"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("b"), Bytes.toBytes("8"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("i"), Bytes.toBytes(8))
        t2Table.put(put)
      } finally {
        t2Table.close()
      }

      val t3Table = connection.getTable(TableName.valueOf(t3TableName))

      try {
        val put = new Put(Bytes.toBytes("row"))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("binary"),
          Array(1.toByte, 2.toByte, 3.toByte))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("boolean"), Bytes.toBytes(true))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("byte"), Array(127.toByte))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("short"),
          Bytes.toBytes(32767.toShort))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("int"), Bytes.toBytes(1000000))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("long"),
          Bytes.toBytes(10000000000L))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("float"), Bytes.toBytes(0.5f))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("double"), Bytes.toBytes(0.125))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("date"), Bytes.toBytes(timestamp))
        put.addColumn(
          Bytes.toBytes(columnFamily),
          Bytes.toBytes("timestamp"),
          Bytes.toBytes(timestamp))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("string"), Bytes.toBytes("string"))
        put.addColumn(Bytes.toBytes(columnFamily), Bytes.toBytes("decimal"), Bytes.toBytes(decimal))
        t3Table.put(put)
      } finally {
        t3Table.close()
      }
    } finally {
      connection.close()
    }

    def hbaseTable1Catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"}
            |}
          |}""".stripMargin

    suiteHBaseContext = new HBaseContext(sc, TEST_UTIL.getConfiguration)
    sqlContext = new SQLContext(sc)

    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> hbaseTable1Catalog))

    df.registerTempTable("hbaseTable1")

    def hbaseTable2Catalog = s"""{
            |"table":{"namespace":"default", "name":"t2"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"int"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"}
            |}
          |}""".stripMargin

    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> hbaseTable2Catalog))

    df.registerTempTable("hbaseTable2")
  }

  override def afterAll() {
    TEST_UTIL.deleteTable(TableName.valueOf(t1TableName))
    logInfo("shuting down minicluster")
    TEST_UTIL.shutdownMiniCluster()

    sc.stop()
  }

  override def beforeEach(): Unit = {
    DefaultSourceStaticUtils.lastFiveExecutionRules.clear()
  }

  test("HBASE-30586 row-key intersection retains points from either side") {
    val left = "(KEY_FIELD < 'get2' OR KEY_FIELD = 'get5')"
    val right = "(KEY_FIELD > 'get4' OR KEY_FIELD = 'get1')"
    Seq(s"$left AND $right", s"$right AND $left").foreach {
      predicate =>
        val keys = sqlContext
          .sql(s"SELECT KEY_FIELD FROM hbaseTable1 WHERE $predicate")
          .collect()
          .map(_.getString(0))
          .sorted
        assert(keys.toSeq == Seq("get1", "get5"), predicate)
    }
  }

  test("HBASE-30586 a disjoint row-key intersection returns no rows") {
    val result = sqlContext
      .sql("SELECT KEY_FIELD FROM hbaseTable1 WHERE KEY_FIELD = 'get1' AND KEY_FIELD > 'get4'")
    assert(result.rdd.getNumPartitions == 0)
    assert(result.collect().isEmpty)
    val filter = DefaultSourceStaticUtils.lastFiveExecutionRules.poll().rowKeyFilter
    assert(filter.points.isEmpty && filter.ranges.isEmpty)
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
      val options =
        Map(HBaseTableCatalog.tableCatalog -> rowKeyCatalog, HBaseSparkConf.BULKGET_SIZE -> "1")
      val frame = sqlContext.read.options(options).format("org.apache.hadoop.hbase.spark").load()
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
      val relation = HBaseRelation(options, None)(sqlContext)
      val actual = relation
        .buildScan(Array("key", "value"), Array(repeatedPoints))
        .collect()
        .map(_.getString(0))
        .sorted
      assert(actual.toSeq == Seq("a", "b", "z"))
    } finally {
      TEST_UTIL.deleteTable(rowKeyTable)
    }
  }

  /**
   * A example of query three fields and also only using rowkey points for the filter
   */
  test("Test rowKey point only rowKey query") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "(KEY_FIELD = 'get1' or KEY_FIELD = 'get2' or KEY_FIELD = 'get3')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 3)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( KEY_FIELD == 0 OR KEY_FIELD == 1 ) OR KEY_FIELD == 2 )"))

    assert(executionRules.rowKeyFilter.points.size == 3)
    assert(executionRules.rowKeyFilter.ranges.size == 0)
  }

  /**
   * A example of query three fields and also only using rowkey points for the filter,
   * some rowkey points are duplicate.
   */
  test("Test rowKey point only rowKey query, which contains duplicate rowkey") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "(KEY_FIELD = 'get1' or KEY_FIELD = 'get2' or KEY_FIELD = 'get1')")
      .take(10)
    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(results.length == 2)
    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( KEY_FIELD == 0 OR KEY_FIELD == 1 )"))
    assert(executionRules.rowKeyFilter.points.size == 2)
    assert(executionRules.rowKeyFilter.ranges.size == 0)
  }

  /**
   * A example of query three fields and also only using cell points for the filter
   */
  test("Test cell point only rowKey query") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "(B_FIELD = '4' or B_FIELD = '10' or A_FIELD = 'foo1')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 3)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( B_FIELD == 0 OR B_FIELD == 1 ) OR A_FIELD == 2 )"))
  }

  /**
   * A example of a OR merge between to ranges the result is one range
   * Also an example of less then and greater then
   */
  test("Test two range rowKey query") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( KEY_FIELD < 'get2' or KEY_FIELD > 'get3')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 3)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( KEY_FIELD < 0 OR KEY_FIELD > 1 )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 2)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("")))
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes("get2")))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(!scanRange1.isUpperBoundEqualTo)

    val scanRange2 = executionRules.rowKeyFilter.ranges.get(1).get
    assert(Bytes.equals(scanRange2.lowerBound, Bytes.toBytes("get3")))
    assert(scanRange2.upperBound == null)
    assert(!scanRange2.isLowerBoundEqualTo)
    assert(scanRange2.isUpperBoundEqualTo)
  }

  /**
   * A example of a OR merge between to ranges the result is one range
   * Also an example of less then and greater then
   *
   * This example makes sure the code works for a int rowKey
   */
  test("Test two range rowKey query where the rowKey is Int and there is a range over lap") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable2 " +
          "WHERE " +
          "( KEY_FIELD < 4 or KEY_FIELD > 2)")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( KEY_FIELD < 0 OR KEY_FIELD > 1 )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 2)
    assert(results.length == 5)
  }

  /**
   * A example of a OR merge between to ranges the result is two ranges
   * Also an example of less then and greater then
   *
   * This example makes sure the code works for a int rowKey
   */
  test("Test two range rowKey query where the rowKey is Int and the ranges don't over lap") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable2 " +
          "WHERE " +
          "( KEY_FIELD < 2 or KEY_FIELD > 4)")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( KEY_FIELD < 0 OR KEY_FIELD > 1 )"))

    assert(executionRules.rowKeyFilter.points.size == 0)

    assert(executionRules.rowKeyFilter.ranges.size == 3)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes(2)))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(!scanRange1.isUpperBoundEqualTo)

    val scanRange2 = executionRules.rowKeyFilter.ranges.get(1).get
    assert(scanRange2.isUpperBoundEqualTo)

    assert(results.length == 2)
  }

  /**
   * A example of a AND merge between to ranges the result is one range
   * Also an example of less then and equal to and greater then and equal to
   */
  test("Test one combined range rowKey query") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "(KEY_FIELD <= 'get3' and KEY_FIELD >= 'get2')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 2)

    val expr = executionRules.dynamicLogicExpression.toExpressionString
    assert(expr.equals("( ( KEY_FIELD isNotNull AND KEY_FIELD <= 0 ) AND KEY_FIELD >= 1 )"), expr)

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("get2")))
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes("get3")))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)

  }

  /**
   * Do a select with no filters
   */
  test("Test select only query") {

    val results = df.select("KEY_FIELD").take(10)
    assert(results.length == 5)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(executionRules.dynamicLogicExpression == null)

  }

  /**
   * A complex query with one point and one range for both the
   * rowKey and the a column
   */
  test("Test SQL point and range combo") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "(KEY_FIELD = 'get1' and B_FIELD < '3') or " +
          "(KEY_FIELD >= 'get3' and B_FIELD = '8')")
      .take(5)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( KEY_FIELD == 0 AND B_FIELD < 1 ) OR " +
          "( KEY_FIELD >= 2 AND B_FIELD == 3 ) )"))

    assert(executionRules.rowKeyFilter.points.size == 1)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("get3")))
    assert(scanRange1.upperBound == null)
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)

    assert(results.length == 3)
  }

  /**
   * A complex query with two complex ranges that doesn't merge into one
   */
  test("Test two complete range non merge rowKey query") {

    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable2 " +
          "WHERE " +
          "( KEY_FIELD >= 1 and KEY_FIELD <= 2) or" +
          "( KEY_FIELD > 3 and KEY_FIELD <= 5)")
      .take(10)

    assert(results.length == 4)
    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( KEY_FIELD >= 0 AND KEY_FIELD <= 1 ) OR " +
          "( KEY_FIELD > 2 AND KEY_FIELD <= 3 ) )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 2)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes(1)))
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes(2)))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)

    val scanRange2 = executionRules.rowKeyFilter.ranges.get(1).get
    assert(Bytes.equals(scanRange2.lowerBound, Bytes.toBytes(3)))
    assert(Bytes.equals(scanRange2.upperBound, Bytes.toBytes(5)))
    assert(!scanRange2.isLowerBoundEqualTo)
    assert(scanRange2.isUpperBoundEqualTo)

  }

  /**
   * A complex query with two complex ranges that does merge into one
   */
  test("Test two complete range merge rowKey query") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( KEY_FIELD >= 'get1' and KEY_FIELD <= 'get2') or" +
          "( KEY_FIELD > 'get3' and KEY_FIELD <= 'get5')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 4)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( KEY_FIELD >= 0 AND KEY_FIELD <= 1 ) OR " +
          "( KEY_FIELD > 2 AND KEY_FIELD <= 3 ) )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 2)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("get1")))
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes("get2")))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)

    val scanRange2 = executionRules.rowKeyFilter.ranges.get(1).get
    assert(Bytes.equals(scanRange2.lowerBound, Bytes.toBytes("get3")))
    assert(Bytes.equals(scanRange2.upperBound, Bytes.toBytes("get5")))
    assert(!scanRange2.isLowerBoundEqualTo)
    assert(scanRange2.isUpperBoundEqualTo)
  }

  test("Test OR logic with a one RowKey and One column") {

    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( KEY_FIELD >= 'get1' or A_FIELD <= 'foo2') or" +
          "( KEY_FIELD > 'get3' or B_FIELD <= '4')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 5)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( KEY_FIELD >= 0 OR A_FIELD <= 1 ) OR " +
          "( KEY_FIELD > 2 OR B_FIELD <= 3 ) )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    // This is the main test for 14406
    // Because the key is joined through a or with a qualifier
    // There is no filter on the rowKey
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("")))
    assert(scanRange1.upperBound == null)
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)
  }

  test("Test OR logic with a two columns") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( B_FIELD > '4' or A_FIELD <= 'foo2') or" +
          "( A_FIELD > 'foo2' or B_FIELD < '4')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 5)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( ( B_FIELD > 0 OR A_FIELD <= 1 ) OR " +
          "( A_FIELD > 2 OR B_FIELD < 3 ) )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("")))
    assert(scanRange1.upperBound == null)
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)

  }

  test("Test single RowKey Or Column logic") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( KEY_FIELD >= 'get4' or A_FIELD <= 'foo2' )")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 4)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString.equals(
        "( KEY_FIELD >= 0 OR A_FIELD <= 1 )"))

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("")))
    assert(scanRange1.upperBound == null)
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)
  }

  test("Test Rowkey And with complex logic (HBASE-26863)") {
    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseTable1 " +
          "WHERE " +
          "( KEY_FIELD >= 'get1' AND KEY_FIELD <= 'get3' ) AND (A_FIELD = 'foo1' OR B_FIELD = '8')")
      .take(10)
    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(results.length == 2)

    assert(
      executionRules.dynamicLogicExpression.toExpressionString
        == "( ( ( KEY_FIELD isNotNull AND KEY_FIELD >= 0 ) AND KEY_FIELD <= 1 ) AND ( A_FIELD == 2 OR B_FIELD == 3 ) )")

    assert(executionRules.rowKeyFilter.points.size == 0)
    assert(executionRules.rowKeyFilter.ranges.size == 1)

    val scanRange1 = executionRules.rowKeyFilter.ranges.get(0).get
    assert(Bytes.equals(scanRange1.lowerBound, Bytes.toBytes("get1")))
    assert(Bytes.equals(scanRange1.upperBound, Bytes.toBytes("get3")))
    assert(scanRange1.isLowerBoundEqualTo)
    assert(scanRange1.isUpperBoundEqualTo)
  }

  test("Test table that doesn't exist") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1NotThere"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"c", "type":"string"}
            |}
          |}""".stripMargin

    intercept[Exception] {
      df = sqlContext.load(
        "org.apache.hadoop.hbase.spark",
        Map(HBaseTableCatalog.tableCatalog -> catalog))

      df.registerTempTable("hbaseNonExistingTmp")

      sqlContext
        .sql(
          "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseNonExistingTmp " +
            "WHERE " +
            "( KEY_FIELD >= 'get1' and KEY_FIELD <= 'get3') or" +
            "( KEY_FIELD > 'get3' and KEY_FIELD <= 'get5')")
        .count()
    }
    DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
  }

  test("Test table with column that doesn't exist") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"},
              |"C_FIELD":{"cf":"c", "col":"c", "type":"string"}
            |}
          |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> catalog))

    df.registerTempTable("hbaseFactColumnTmp")

    val result = sqlContext.sql(
      "SELECT KEY_FIELD, " +
        "B_FIELD, A_FIELD FROM hbaseFactColumnTmp")

    assert(result.count() == 5)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(executionRules.dynamicLogicExpression == null)

  }

  test("Test table with INT column") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"},
              |"I_FIELD":{"cf":"c", "col":"i", "type":"int"}
            |}
          |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> catalog))

    df.registerTempTable("hbaseIntTmp")

    val result = sqlContext.sql(
      "SELECT KEY_FIELD, B_FIELD, I_FIELD FROM hbaseIntTmp" +
        " where I_FIELD > 4 and I_FIELD < 10")

    val localResult = result.take(5)

    assert(localResult.length == 2)
    assert(localResult(0).getInt(2) == 8)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    val expr = executionRules.dynamicLogicExpression.toExpressionString
    logInfo(expr)
    assert(expr.equals("( ( I_FIELD isNotNull AND I_FIELD > 0 ) AND I_FIELD < 1 )"), expr)

  }

  test("Test table with INT column defined at wrong type") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"},
              |"I_FIELD":{"cf":"c", "col":"i", "type":"string"}
            |}
          |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> catalog))

    df.registerTempTable("hbaseIntWrongTypeTmp")

    val result = sqlContext.sql(
      "SELECT KEY_FIELD, " +
        "B_FIELD, I_FIELD FROM hbaseIntWrongTypeTmp")

    val localResult = result.take(10)
    assert(localResult.length == 5)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(executionRules.dynamicLogicExpression == null)

    assert(localResult(0).getString(2).length == 4)
    assert(localResult(0).getString(2).charAt(0).toByte == 0)
    assert(localResult(0).getString(2).charAt(1).toByte == 0)
    assert(localResult(0).getString(2).charAt(2).toByte == 0)
    assert(localResult(0).getString(2).charAt(3).toByte == 1)
  }

  test("Test bad column type") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"FOOBAR"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"I_FIELD":{"cf":"c", "col":"i", "type":"string"}
            |}
          |}""".stripMargin
    intercept[Exception] {
      df = sqlContext.load(
        "org.apache.hadoop.hbase.spark",
        Map(HBaseTableCatalog.tableCatalog -> catalog))

      df.registerTempTable("hbaseIntWrongTypeTmp")

      val result = sqlContext.sql(
        "SELECT KEY_FIELD, " +
          "B_FIELD, I_FIELD FROM hbaseIntWrongTypeTmp")

      val localResult = result.take(10)
      assert(localResult.length == 5)

      val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
      assert(executionRules.dynamicLogicExpression == null)

    }
  }

  test("Test HBaseSparkConf matching") {
    val df = sqlContext.load(
      "org.apache.hadoop.hbase.spark.HBaseTestSource",
      Map(
        "cacheSize" -> "100",
        "batchNum" -> "100",
        "blockCacheingEnable" -> "true",
        "rowNum" -> "10"))
    assert(df.count() == 10)

    val df1 = sqlContext.load(
      "org.apache.hadoop.hbase.spark.HBaseTestSource",
      Map(
        "cacheSize" -> "1000",
        "batchNum" -> "100",
        "blockCacheingEnable" -> "true",
        "rowNum" -> "10"))
    intercept[Exception] {
      assert(df1.count() == 10)
    }

    val df2 = sqlContext.load(
      "org.apache.hadoop.hbase.spark.HBaseTestSource",
      Map(
        "cacheSize" -> "100",
        "batchNum" -> "1000",
        "blockCacheingEnable" -> "true",
        "rowNum" -> "10"))
    intercept[Exception] {
      assert(df2.count() == 10)
    }

    val df3 = sqlContext.load(
      "org.apache.hadoop.hbase.spark.HBaseTestSource",
      Map(
        "cacheSize" -> "100",
        "batchNum" -> "100",
        "blockCacheingEnable" -> "false",
        "rowNum" -> "10"))
    intercept[Exception] {
      assert(df3.count() == 10)
    }
  }

  test("Test table with sparse column") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"},
              |"Z_FIELD":{"cf":"c", "col":"z", "type":"string"}
            |}
          |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> catalog))

    df.registerTempTable("hbaseZTmp")

    val result = sqlContext.sql("SELECT KEY_FIELD, B_FIELD, Z_FIELD FROM hbaseZTmp")

    val localResult = result.take(10)
    assert(localResult.length == 5)

    assert(localResult(0).getString(2) == null)
    assert(localResult(1).getString(2) == "FOO")
    assert(localResult(2).getString(2) == null)
    assert(localResult(3).getString(2) == "BAR")
    assert(localResult(4).getString(2) == null)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()
    assert(executionRules.dynamicLogicExpression == null)
  }

  test("Test with column logic disabled") {
    val catalog = s"""{
            |"table":{"namespace":"default", "name":"t1"},
            |"rowkey":"key",
            |"columns":{
              |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
              |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
              |"B_FIELD":{"cf":"c", "col":"b", "type":"string"},
              |"Z_FIELD":{"cf":"c", "col":"z", "type":"string"}
            |}
          |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(
        HBaseTableCatalog.tableCatalog -> catalog,
        HBaseSparkConf.PUSHDOWN_COLUMN_FILTER -> "false"))

    df.registerTempTable("hbaseNoPushDownTmp")

    val results = sqlContext
      .sql(
        "SELECT KEY_FIELD, B_FIELD, A_FIELD FROM hbaseNoPushDownTmp " +
          "WHERE " +
          "(KEY_FIELD <= 'get3' and KEY_FIELD >= 'get2')")
      .take(10)

    val executionRules = DefaultSourceStaticUtils.lastFiveExecutionRules.poll()

    assert(results.length == 2)

    assert(executionRules.dynamicLogicExpression == null)
  }

  test("Test mapping") {
    val catalog = s"""{
                     |"table":{"namespace":"default", "name":"t3"},
                     |"rowkey":"key",
                     |"columns":{
                     |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
                     |"BINARY_FIELD":{"cf":"c", "col":"binary", "type":"binary"},
                     |"BOOLEAN_FIELD":{"cf":"c", "col":"boolean", "type":"boolean"},
                     |"BYTE_FIELD":{"cf":"c", "col":"byte", "type":"byte"},
                     |"SHORT_FIELD":{"cf":"c", "col":"short", "type":"short"},
                     |"INT_FIELD":{"cf":"c", "col":"int", "type":"int"},
                     |"LONG_FIELD":{"cf":"c", "col":"long", "type":"long"},
                     |"FLOAT_FIELD":{"cf":"c", "col":"float", "type":"float"},
                     |"DOUBLE_FIELD":{"cf":"c", "col":"double", "type":"double"},
                     |"DATE_FIELD":{"cf":"c", "col":"date", "type":"date"},
                     |"TIMESTAMP_FIELD":{"cf":"c", "col":"timestamp", "type":"timestamp"},
                     |"STRING_FIELD":{"cf":"c", "col":"string", "type":"string"},
                     |"DECIMAL_FIELD":{"cf":"c", "col":"decimal", "type":"decimal(10,2)"}
                     |}
                     |}""".stripMargin
    df = sqlContext.load(
      "org.apache.hadoop.hbase.spark",
      Map(HBaseTableCatalog.tableCatalog -> catalog))

    df.registerTempTable("hbaseTestMapping")

    val results = sqlContext
      .sql(
        "SELECT binary_field, boolean_field, " +
          "byte_field, short_field, int_field, long_field, " +
          "float_field, double_field, date_field, timestamp_field, " +
          "string_field, decimal_field FROM hbaseTestMapping")
      .collect()

    assert(results.length == 1)

    val result = results(0)

    System.out.println("row: " + result)
    System.out.println("0: " + result.get(0))
    System.out.println("1: " + result.get(1))
    System.out.println("2: " + result.get(2))
    System.out.println("3: " + result.get(3))

    assert(
      result.get(0).asInstanceOf[Array[Byte]].sameElements(Array(1.toByte, 2.toByte, 3.toByte)))
    assert(result.get(1) == true)
    assert(result.get(2) == 127)
    assert(result.get(3) == 32767)
    assert(result.get(4) == 1000000)
    assert(result.get(5) == 10000000000L)
    assert(result.get(6) == 0.5)
    assert(result.get(7) == 0.125)
    // sql date stores only year, month and day, so checking it is within a day
    assert(Math.abs(result.get(8).asInstanceOf[Date].getTime - timestamp) <= 86400000)
    assert(result.get(9).asInstanceOf[Timestamp].getTime == timestamp)
    assert(result.get(10) == "string")
    assert(result.get(11) == decimal)
  }

  def writeCatalog = s"""{
                    |"table":{"namespace":"default", "name":"table1"},
                    |"rowkey":"key",
                    |"columns":{
                    |"col0":{"cf":"rowkey", "col":"key", "type":"string"},
                    |"col1":{"cf":"cf1", "col":"col1", "type":"boolean"},
                    |"col2":{"cf":"cf1", "col":"col2", "type":"double"},
                    |"col3":{"cf":"cf3", "col":"col3", "type":"float"},
                    |"col4":{"cf":"cf3", "col":"col4", "type":"int"},
                    |"col5":{"cf":"cf5", "col":"col5", "type":"bigint"},
                    |"col6":{"cf":"cf6", "col":"col6", "type":"smallint"},
                    |"col7":{"cf":"cf7", "col":"col7", "type":"string"},
                    |"col8":{"cf":"cf8", "col":"col8", "type":"tinyint"}
                    |}
                    |}""".stripMargin

  def withCatalog(cat: String): DataFrame = {
    sqlContext.read
      .options(Map(HBaseTableCatalog.tableCatalog -> cat))
      .format("org.apache.hadoop.hbase.spark")
      .load()
  }

  test("populate table") {
    val sql = sqlContext
    import sql.implicits._
    val data = (0 to 255).map { i => HBaseRecord(i, "extra") }
    sc.parallelize(data)
      .toDF
      .write
      .options(
        Map(HBaseTableCatalog.tableCatalog -> writeCatalog, HBaseTableCatalog.newTable -> "5"))
      .format("org.apache.hadoop.hbase.spark")
      .save()
  }

  private def regularColumnCatalog: String = s"""{
      |"table":{"name":"$t1TableName"},
      |"rowkey":"key",
      |"columns":{"v":{"cf":"$columnFamily","col":"a","type":"string"}}
      |}""".stripMargin

  test("read regular columns without mapping the row key") {
    val legacy = sqlContext.read
      .format("org.apache.hadoop.hbase.spark")
      .option(HBaseTableCatalog.TABLE_KEY, t1TableName)
      .option(HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY, s"v STRING $columnFamily:a")
      .load()
    val expected = (1 to 5).map(i => s"foo$i")
    for (df <- Seq(withCatalog(regularColumnCatalog), legacy)) {
      assert(df.select("v").collect().map(_.getString(0)).sorted.toSeq == expected)
    }
  }

  test("reject writes without a row key before creating a table or inserting data") {
    val name = "no_row_key"
    val options = Map(
      HBaseTableCatalog.TABLE_KEY -> name,
      HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY -> s"v STRING $columnFamily:a",
      HBaseTableCatalog.newTable -> "5")
    val data = sqlContext.sql("SELECT 'value' AS v")
    val saveError = intercept[IllegalArgumentException] {
      data.write.format("org.apache.hadoop.hbase.spark").options(options).save()
    }
    assert(saveError.getMessage.contains("requires at least one row-key field"))
    assert(!TEST_UTIL.getAdmin.tableExists(TableName.valueOf(name)))

    val relation =
      HBaseRelation(Map(HBaseTableCatalog.tableCatalog -> regularColumnCatalog), None)(sqlContext)
    val insertError = intercept[IllegalArgumentException] {
      relation.insert(data, overwrite = false)
    }
    assert(insertError.getMessage.contains("requires at least one row-key field"))
    assert(TEST_UTIL.countRows(TableName.valueOf(t1TableName)) == 5)
  }

  test("reject partial row-key mappings and read both rows with the complete key") {
    val name = "partial_row_key"
    def catalog(bFamily: String): String = s"""{
      |"table":{"name":"$name"},
      |"rowkey":"a:b",
      |"columns":{
      |"a":{"cf":"rowkey","col":"a","type":"int"},
      |"b":{"cf":"$bFamily","col":"b","type":"int"},
      |"v":{"cf":"$columnFamily","col":"v","type":"string"}
      |}
      |}""".stripMargin
    val sql = sqlContext
    import sql.implicits._
    val rows = Seq((1, 10, "first"), (1, 20, "second"))
    def write(cat: String): Unit = {
      rows
        .toDF("a", "b", "v")
        .write
        .format("org.apache.hadoop.hbase.spark")
        .option(HBaseTableCatalog.tableCatalog, cat)
        .save()
    }

    val table = TEST_UTIL.createTable(TableName.valueOf(name), Bytes.toBytes(columnFamily))
    try {
      val partial = catalog(columnFamily)
      val writeError = intercept[IllegalArgumentException] {
        write(partial)
      }
      assert(writeError.getMessage.contains("Row-key component 'b'"))
      assert(TEST_UTIL.countRows(table) == 0)

      val complete = catalog("rowkey")
      write(complete)
      assert(TEST_UTIL.countRows(table) == 2)
      val readError = intercept[IllegalArgumentException] {
        withCatalog(partial).filter("a = 1").collect()
      }
      assert(readError.getMessage.contains("Row-key component 'b'"))
      val result = withCatalog(complete)
        .filter("a = 1")
        .select("a", "b", "v")
        .as[(Int, Int, String)]
        .collect()
      assert(result.toSeq.sorted == rows)
    } finally {
      table.close()
    }
  }

  test("write and read composite row keys with variable-length strings") {
    val tableName = "composite_keys"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val catalog = s"""{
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
    val sql = sqlContext
    import sql.implicits._
    val data = Seq(
      ("ab", "c", 7, "tail", "first"),
      ("a", "bc", 7, "tail", "second"),
      ("", "x", 0, "末", "empty"),
      ("é", "猫", -1, "", "unicode"),
      ("n", "k", 1, "tail\u0000part", "nul in final key"))
    sc.parallelize(data)
      .toDF("key1", "key2", "key3", "key4", "value")
      .write
      .options(Map(HBaseTableCatalog.tableCatalog -> catalog))
      .format("org.apache.hadoop.hbase.spark")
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

    val rows = withCatalog(catalog)
      .select("key1", "key2", "key3", "key4", "value")
      .collect()
      .map(r => (r.getString(0), r.getString(1), r.getInt(2), r.getString(3), r.getString(4)))
      .toSet
    assert(rows == data.toSet)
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
        sqlContext
          .createDataFrame(sc.parallelize(Seq(row), 1), schema)
          .write
          .format("org.apache.hadoop.hbase.spark")
          .option(HBaseTableCatalog.tableCatalog, keyCatalog)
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

      val rows = withCatalog(keyCatalog).select("a", "b", "value").collect()
      assert(rows.toSeq == Seq(first))
    }
  }

  test("write and read NUL in a single row key") {
    val tableName = "single_key_with_nul"
    TEST_UTIL.createTable(TableName.valueOf(tableName), Bytes.toBytes(columnFamily))
    val catalog = s"""{
                    |"table":{"namespace":"default", "name":"$tableName"},
                    |"rowkey":"key",
                    |"columns":{
                    |"key":{"cf":"rowkey", "col":"key", "type":"string"},
                    |"value":{"cf":"$columnFamily", "col":"value", "type":"string"}
                    |}
                    |}""".stripMargin
    val sql = sqlContext
    import sql.implicits._
    val key = "a\u0000b"
    sc.parallelize(Seq((key, "value")))
      .toDF("key", "value")
      .write
      .options(Map(HBaseTableCatalog.tableCatalog -> catalog))
      .format("org.apache.hadoop.hbase.spark")
      .save()

    val rows = withCatalog(catalog).select("key", "value").collect()
    assert(rows.length == 1)
    assert(rows.head.getString(0) == key)
    assert(rows.head.getString(1) == "value")
  }

  test("empty column") {
    val df = withCatalog(writeCatalog)
    df.registerTempTable("table0")
    val c = sqlContext.sql("select count(1) from table0").rdd.collect()(0)(0).asInstanceOf[Long]
    assert(c == 256)
  }

  test("full query") {
    val df = withCatalog(writeCatalog)
    df.show()
    assert(df.count() == 256)
  }

  test("filtered query0") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter($"col0" <= "row005")
      .select("col0", "col1")
    s.show()
    assert(s.count() == 6)
  }

  test("filtered query01") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter(col("col0").startsWith("row00"))
      .select("col0", "col1")
    s.show()
    assert(s.count() == 10)
  }

  test("startsWith filtered query 1") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter(col("col0").startsWith("row005"))
      .select("col0", "col1")
    s.show()
    assert(s.count() == 1)
  }

  test("startsWith filtered query 2") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter(col("col0").startsWith("row"))
      .select("col0", "col1")
    s.show()
    assert(s.count() == 256)
  }

  test("startsWith filtered query 3") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter(col("col0").startsWith("row19"))
      .select("col0", "col1")
    s.show()
    assert(s.count() == 10)
  }

  test("startsWith filtered query 4") {
    val sql = sqlContext
    import sql.implicits._
    val df = withCatalog(writeCatalog)
    val s = df
      .filter(col("col0").startsWith(""))
      .select("col0", "col1")
    s.show()
    assert(s.count() == 256)
  }

  test("Timestamp semantics") {
    val sql = sqlContext
    import sql.implicits._

    // There's already some data in here from recently. Let's throw something in
    // from 1993 which we can include/exclude and add some data with the implicit (now) timestamp.
    // Then we should be able to cross-section it and only get points in between, get the most recent view
    // and get an old view.
    val oldMs = 754869600000L
    val startMs = System.currentTimeMillis()
    val oldData = (0 to 100).map { i => HBaseRecord(i, "old") }
    val newData = (200 to 255).map { i => HBaseRecord(i, "new") }

    sc.parallelize(oldData)
      .toDF
      .write
      .options(
        Map(
          HBaseTableCatalog.tableCatalog -> writeCatalog,
          HBaseTableCatalog.tableName -> "5",
          HBaseSparkConf.TIMESTAMP -> oldMs.toString))
      .format("org.apache.hadoop.hbase.spark")
      .save()
    sc.parallelize(newData)
      .toDF
      .write
      .options(
        Map(HBaseTableCatalog.tableCatalog -> writeCatalog, HBaseTableCatalog.tableName -> "5"))
      .format("org.apache.hadoop.hbase.spark")
      .save()

    // Test specific timestamp -- Full scan, Timestamp
    val individualTimestamp = sqlContext.read
      .options(
        Map(
          HBaseTableCatalog.tableCatalog -> writeCatalog,
          HBaseSparkConf.TIMESTAMP -> oldMs.toString))
      .format("org.apache.hadoop.hbase.spark")
      .load()
    assert(individualTimestamp.count() == 101)

    // Test getting everything -- Full Scan, No range
    val everything = sqlContext.read
      .options(Map(HBaseTableCatalog.tableCatalog -> writeCatalog))
      .format("org.apache.hadoop.hbase.spark")
      .load()
    assert(everything.count() == 256)
    // Test getting everything -- Pruned Scan, TimeRange
    val element50 = everything.where(col("col0") === lit("row050")).select("col7").collect()(0)(0)
    assert(element50 == "String50: extra")
    val element200 = everything.where(col("col0") === lit("row200")).select("col7").collect()(0)(0)
    assert(element200 == "String200: new")

    // Test Getting old stuff -- Full Scan, TimeRange
    val oldRange = sqlContext.read
      .options(
        Map(
          HBaseTableCatalog.tableCatalog -> writeCatalog,
          HBaseSparkConf.TIMERANGE_START -> "0",
          HBaseSparkConf.TIMERANGE_END -> (oldMs + 100).toString))
      .format("org.apache.hadoop.hbase.spark")
      .load()
    assert(oldRange.count() == 101)
    // Test Getting old stuff -- Pruned Scan, TimeRange
    val oldElement50 = oldRange.where(col("col0") === lit("row050")).select("col7").collect()(0)(0)
    assert(oldElement50 == "String50: old")

    // Test Getting middle stuff -- Full Scan, TimeRange
    val middleRange = sqlContext.read
      .options(
        Map(
          HBaseTableCatalog.tableCatalog -> writeCatalog,
          HBaseSparkConf.TIMERANGE_START -> "0",
          HBaseSparkConf.TIMERANGE_END -> (startMs + 100).toString))
      .format("org.apache.hadoop.hbase.spark")
      .load()
    assert(middleRange.count() == 256)
    // Test Getting middle stuff -- Pruned Scan, TimeRange
    val middleElement200 =
      middleRange.where(col("col0") === lit("row200")).select("col7").collect()(0)(0)
    assert(middleElement200 == "String200: extra")
  }

  // catalog for insertion
  def avroWriteCatalog = s"""{
                             |"table":{"namespace":"default", "name":"avrotable"},
                             |"rowkey":"key",
                             |"columns":{
                             |"col0":{"cf":"rowkey", "col":"key", "type":"binary"},
                             |"col1":{"cf":"cf1", "col":"col1", "type":"binary"}
                             |}
                             |}""".stripMargin

  // catalog for read
  def avroCatalog = s"""{
                        |"table":{"namespace":"default", "name":"avrotable"},
                        |"rowkey":"key",
                        |"columns":{
                        |"col0":{"cf":"rowkey", "col":"key",  "avro":"avroSchema"},
                        |"col1":{"cf":"cf1", "col":"col1", "avro":"avroSchema"}
                        |}
                        |}""".stripMargin

  // for insert to another table
  def avroCatalogInsert = s"""{
                              |"table":{"namespace":"default", "name":"avrotableInsert"},
                              |"rowkey":"key",
                              |"columns":{
                              |"col0":{"cf":"rowkey", "col":"key", "avro":"avroSchema"},
                              |"col1":{"cf":"cf1", "col":"col1", "avro":"avroSchema"}
                              |}
                              |}""".stripMargin

  def withAvroCatalog(cat: String): DataFrame = {
    sqlContext.read
      .options(
        Map(
          "avroSchema" -> AvroHBaseKeyRecord.schemaString,
          HBaseTableCatalog.tableCatalog -> avroCatalog))
      .format("org.apache.hadoop.hbase.spark")
      .load()
  }

  test("populate avro table") {
    val sql = sqlContext
    import sql.implicits._

    val data = (0 to 255).map { i => AvroHBaseKeyRecord(i) }
    sc.parallelize(data)
      .toDF
      .write
      .options(
        Map(HBaseTableCatalog.tableCatalog -> avroWriteCatalog, HBaseTableCatalog.newTable -> "5"))
      .format("org.apache.hadoop.hbase.spark")
      .save()
  }

  test("avro empty column") {
    val df = withAvroCatalog(avroCatalog)
    df.registerTempTable("avrotable")
    val c = sqlContext.sql("select count(1) from avrotable").rdd.collect()(0)(0).asInstanceOf[Long]
    assert(c == 256)
  }

  test("avro full query") {
    val df = withAvroCatalog(avroCatalog)
    df.show()
    df.printSchema()
    assert(df.count() == 256)
  }

  test("avro serialization and deserialization query") {
    val df = withAvroCatalog(avroCatalog)
    df.write
      .options(
        Map(
          "avroSchema" -> AvroHBaseKeyRecord.schemaString,
          HBaseTableCatalog.tableCatalog -> avroCatalogInsert,
          HBaseTableCatalog.newTable -> "5"))
      .format("org.apache.hadoop.hbase.spark")
      .save()
    val newDF = withAvroCatalog(avroCatalogInsert)
    newDF.show()
    newDF.printSchema()
    assert(newDF.count() == 256)
  }

  test("avro filtered query") {
    val sql = sqlContext
    import sql.implicits._
    val df = withAvroCatalog(avroCatalog)
    val r = df
      .filter($"col1.name" === "name005" || $"col1.name" <= "name005")
      .select("col0", "col1.favorite_color", "col1.favorite_number")
    r.show()
    assert(r.count() == 6)
  }

  test("avro Or filter") {
    val sql = sqlContext
    import sql.implicits._
    val df = withAvroCatalog(avroCatalog)
    val s = df
      .filter($"col1.name" <= "name005" || $"col1.name".contains("name007"))
      .select("col0", "col1.favorite_color", "col1.favorite_number")
    s.show()
    assert(s.count() == 7)
  }

  test("test create HBaseRelation with new context throws SAXParseException") {
    val catalog = s"""{
                     |"table":{"namespace":"default", "name":"t1NotThere"},
                     |"rowkey":"key",
                     |"columns":{
                     |"KEY_FIELD":{"cf":"rowkey", "col":"key", "type":"string"},
                     |"A_FIELD":{"cf":"c", "col":"a", "type":"string"},
                     |"B_FIELD":{"cf":"c", "col":"c", "type":"string"}
                     |}
                     |}""".stripMargin
    try {
      HBaseRelation(
        Map(HBaseTableCatalog.tableCatalog -> catalog, HBaseSparkConf.USE_HBASECONTEXT -> "false"),
        None)(sqlContext)
    } catch {
      case e: Throwable =>
        if (e.getCause.isInstanceOf[SAXParseException]) {
          fail("SAXParseException due to configuration loading empty resource")
        } else {
          println("Failed due to some other exception, ignore " + e.getMessage)
        }
    }
  }

  test("NPE should not be thrown even when HBaseContext was never initialized") {
    LatestHBaseContextCache.latest = null
    val catalog = s"""{"table":{"namespace":"default", "name":"table"},
                     | "rowkey":"key",
                     | "columns":{"c1":{"cf":"d", "col":"c1", "type":"string"}}}""".stripMargin
    try {
      HBaseRelation(Map(HBaseTableCatalog.tableCatalog -> catalog), None)(sqlContext)
    } catch {
      case _: NullPointerException => fail("Unexpected NPE thrown")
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
    val options =
      Map(HBaseTableCatalog.tableCatalog -> json, "valueSchema" -> avroSchema.getOrElse(""))
    LatestHBaseContextCache.latest = suiteHBaseContext
    val field = HBaseTableCatalog(options).getField("value")
    val testValues = if (rowKey) values else values :+ null
    val rows = testValues.zipWithIndex.map { case (value, i) => Row(value, s"id$i", i) }
    val expectedSchema = StructType(
      Seq(
        StructField("value", field.dt),
        StructField("id", StringType),
        StructField("safe", IntegerType)))
    // Materialized input prevents the reference predicates from reaching the connector.
    val reference = sqlContext.createDataFrame(sc.parallelize(rows), expectedSchema)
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
          HBaseRelation(settings, None)(sqlContext)
            .buildScan(Array("value", "id"), Array(EqualTo("value", true)))
          val filter = DefaultSourceStaticUtils.lastFiveExecutionRules.poll().rowKeyFilter
          assert(filter.points.isEmpty && filter.ranges.size == 1)
          assert(filter.ranges.head.lowerBound.isEmpty && filter.ranges.head.upperBound == null)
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
            val actual = sqlContext.read
              .format("org.apache.hadoop.hbase.spark")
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
    val provider = "org.apache.hadoop.hbase.spark"
    val options = Map(HBaseTableCatalog.tableCatalog -> json)
    LatestHBaseContextCache.latest = suiteHBaseContext
    val family = Bytes.toBytes(columnFamily)
    val table = TEST_UTIL.createTable(testTable, family)
    try {
      val sql = sqlContext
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
    val options = Map(HBaseTableCatalog.tableCatalog -> json)
    LatestHBaseContextCache.latest = suiteHBaseContext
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
        HBaseRelation(settings, None)(sqlContext)
          .buildScan(Array("key", "flag"), Array(filter))
          .collect()
          .map(_.getString(0))
          .toSeq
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
      assert(scan(yes, versions) == Seq("r0"))
      assert(scan(no, versions).sorted == falseKeys)

      table.put(new Put(Bytes.toBytes("empty")).addColumn(family, flag, Array.empty[Byte]))
      def keys(settings: Map[String, String], predicate: String): Seq[String] =
        sqlContext.read
          .format("org.apache.hadoop.hbase.spark")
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

  test("HBASE-30745 pushed filters compare the newest version on multi-version families") {
    val testTable = TableName.valueOf("multi_version_pushdown")
    val json = s"""{
      |"table":{"namespace":"default", "name":"${testTable.getNameAsString}"},
      |"rowkey":"key",
      |"columns":{
      |"key":{"cf":"rowkey", "col":"key", "type":"string"},
      |"n":{"cf":"$columnFamily", "col":"n", "type":"int"}
      |}}""".stripMargin
    val options = Map(HBaseTableCatalog.tableCatalog -> json)
    LatestHBaseContextCache.latest = suiteHBaseContext
    val family = Bytes.toBytes(columnFamily)
    val n = Bytes.toBytes("n")
    val table = TEST_UTIL.createTable(testTable, family, 2)
    try {
      // Each row holds (oldest, newest) at timestamps 1 and 2.
      val puts = new java.util.ArrayList[Put]()
      for ((key, (oldest, newest)) <- Seq("n5" -> (3, 5), "n3" -> (5, 3))) {
        puts.add(
          new Put(Bytes.toBytes(key))
            .addColumn(family, n, 1L, Bytes.toBytes(oldest))
            .addColumn(family, n, 2L, Bytes.toBytes(newest)))
      }
      table.put(puts)

      // Read the connector output directly. A Spark SQL query would mask a wrong filter.
      def scan(filter: Filter, settings: Map[String, String]): Seq[String] = {
        HBaseRelation(settings, None)(sqlContext)
          .buildScan(Array("key", "n"), Array(filter))
          .collect()
          .map(_.getString(0))
          .sorted
          .toSeq
      }
      for (maxVersions <- Seq(None, Some("1"), Some("2"))) {
        val settings = options ++ maxVersions.map(HBaseSparkConf.MAX_VERSIONS -> _)
        val clue = s"maxVersions=$maxVersions"
        assert(scan(EqualTo("n", 5), settings) == Seq("n5"), clue)
        assert(scan(EqualTo("n", 3), settings) == Seq("n3"), clue)
        assert(scan(GreaterThan("n", 4), settings) == Seq("n5"), clue)
        val point = EqualTo("key", "n5")
        assert(scan(And(point, EqualTo("n", 5)), settings) == Seq("n5"), clue)
        assert(scan(And(point, EqualTo("n", 3)), settings).isEmpty, clue)
      }

      // Versions outside the time range never reach the filter.
      val oldest = options ++ Map(
        HBaseSparkConf.TIMERANGE_START -> "0",
        HBaseSparkConf.TIMERANGE_END -> "2")
      assert(scan(EqualTo("n", 3), oldest) == Seq("n5"))
      assert(scan(EqualTo("n", 5), oldest) == Seq("n3"))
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
    val options = Map(HBaseTableCatalog.tableCatalog -> json)
    LatestHBaseContextCache.latest = suiteHBaseContext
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
        val reader = sqlContext.read
          .format("org.apache.hadoop.hbase.spark")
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
      for (batchSize <- Seq(-1, 0, 1, 2)) {
        val relation = HBaseRelation(
          options +
            (HBaseSparkConf.QUERY_BATCHSIZE -> batchSize.toString),
          None)(sqlContext)
        val actual = relation
          .buildScan(Array("key", "s"), Array(EqualTo("s", "present")))
          .collect()
          .map(_.getString(0))
          .sorted
          .toSeq
        assert(actual == Seq("b", "c"), s"pushed equality batchSize=$batchSize")
      }
    } finally {
      table.close()
      TEST_UTIL.deleteTable(testTable)
    }
  }

}
