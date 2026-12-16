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

import org.apache.hadoop.hbase.spark.datasources.{DataTypeParserWrapper, DoubleSerDes, HBaseTableCatalog}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.types._
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach, FunSuite}

class HBaseCatalogSuite
    extends FunSuite
    with BeforeAndAfterEach
    with BeforeAndAfterAll
    with Logging {

  val map = s"""MAP<int, struct<varchar:string>>"""
  val array = s"""array<struct<tinYint:tinyint>>"""
  val arrayMap = s"""MAp<int, ARRAY<double>>"""
  val catalog = s"""{
                    |"table":{"namespace":"default", "name":"htable"},
                    |"rowkey":"key1:key2",
                    |"columns":{
                    |"col1":{"cf":"rowkey", "col":"key1", "type":"string"},
                    |"col2":{"cf":"rowkey", "col":"key2", "type":"double"},
                    |"col3":{"cf":"cf1", "col":"col2", "type":"binary"},
                    |"col4":{"cf":"cf1", "col":"col3", "type":"timestamp"},
                    |"col5":{"cf":"cf1", "col":"col4", "type":"double", "serdes":"${classOf[
                    DoubleSerDes].getName}"},
                    |"col6":{"cf":"cf1", "col":"col5", "type":"$map"},
                    |"col7":{"cf":"cf1", "col":"col6", "type":"$array"},
                    |"col8":{"cf":"cf1", "col":"col7", "type":"$arrayMap"},
                    |"col9":{"cf":"cf1", "col":"col8", "type":"date"},
                    |"col10":{"cf":"cf1", "col":"col9", "type":"timestamp"}
                    |}
                    |}""".stripMargin
  val parameters = Map(HBaseTableCatalog.tableCatalog -> catalog)
  val t = HBaseTableCatalog(parameters)

  private def compositeCatalog(bColumns: String*): HBaseTableCatalog = {
    val aColumn = """ "sparkA":{"cf":"rowkey","col":"a","type":"string"} """
    val columns = (bColumns :+ aColumn).mkString(",")
    val json = s"""{
      |"table":{"name":"composite"},
      |"rowkey":"a:b",
      |"columns":{$columns}
      |}""".stripMargin
    HBaseTableCatalog(Map(HBaseTableCatalog.tableCatalog -> json))
  }

  test("reject a row-key field that does not match any declared component") {
    val json = """{
      |"table":{"name":"mismatched_key"},
      |"rowkey":"key",
      |"columns":{"v":{"cf":"rowkey","col":"other","type":"string"}}
      |}""".stripMargin
    val error = intercept[IllegalArgumentException] {
      HBaseTableCatalog(Map(HBaseTableCatalog.tableCatalog -> json))
    }
    assert(error.getMessage.contains("Row-key component 'key'"))
  }

  test("reject a declared row-key component without a row-key field") {
    val error = intercept[IllegalArgumentException] {
      compositeCatalog()
    }
    assert(error.getMessage.contains("Row-key component 'b'"))
    assert(error.getMessage.contains("no matching field with cf='rowkey'"))
  }

  test("reject a regular column as a declared row-key component") {
    val error = intercept[IllegalArgumentException] {
      compositeCatalog(""" "b":{"cf":"f","col":"b","type":"string"} """)
    }
    assert(error.getMessage.contains("Row-key component 'b'"))
    assert(error.getMessage.contains("no matching field with cf='rowkey'"))
  }

  test("reject multiple row-key fields for one component") {
    val error = intercept[IllegalArgumentException] {
      compositeCatalog(
        """ "sparkB2":{"cf":"rowkey","col":"b","type":"string"} """,
        """ "sparkB1":{"cf":"rowkey","col":"b","type":"string"} """)
    }
    assert(error.getMessage.contains("Row-key component 'b'"))
    assert(error.getMessage.contains("matches multiple row-key fields: sparkB1, sparkB2"))
  }

  test("resolve aliased row-key fields in declared order") {
    val composite = compositeCatalog(
      """ "sparkB":{"col":"b","type":"string"} """,
      """ "regularB":{"cf":"f","col":"b","type":"string"} """)
    assert(composite.getRowKey.map(_.colName) == Seq("sparkA", "sparkB"))
  }

  def checkDataType(dataTypeString: String, expectedDataType: DataType): Unit = {
    test(s"parse ${dataTypeString.replace("\n", "")}") {
      assert(DataTypeParserWrapper.parse(dataTypeString) === expectedDataType)
    }
  }
  test("basic") {
    assert(t.getField("col1").isRowKey == true)
    assert(t.getPrimaryKey == "key1")
    assert(t.getField("col3").dt == BinaryType)
    assert(t.getField("col4").dt == TimestampType)
    assert(t.getField("col5").dt == DoubleType)
    assert(t.getField("col5").serdes != None)
    assert(t.getField("col4").serdes == None)
    assert(t.getField("col1").isRowKey)
    assert(t.getField("col2").isRowKey)
    assert(!t.getField("col3").isRowKey)
    assert(t.getField("col2").length == Bytes.SIZEOF_DOUBLE)
    assert(t.getField("col1").length == -1)
    assert(t.getField("col8").length == -1)
    assert(t.getField("col9").dt == DateType)
    assert(t.getField("col10").dt == TimestampType)
  }

  checkDataType(map, t.getField("col6").dt)

  checkDataType(array, t.getField("col7").dt)

  checkDataType(arrayMap, t.getField("col8").dt)

  test("convert") {
    val m = Map(
      "hbase.columns.mapping" ->
        "KEY_FIELD STRING :key, A_FIELD STRING c:a, B_FIELD DOUBLE c:b, C_FIELD BINARY c:c,",
      "hbase.table" -> "NAMESPACE:TABLE")
    val map = HBaseTableCatalog.convert(m)
    val json = map.get(HBaseTableCatalog.tableCatalog).get
    val parameters = Map(HBaseTableCatalog.tableCatalog -> json)
    val t = HBaseTableCatalog(parameters)
    assert(t.namespace === "NAMESPACE")
    assert(t.name == "TABLE")
    assert(t.getField("KEY_FIELD").isRowKey)
    assert(DataTypeParserWrapper.parse("STRING") === t.getField("A_FIELD").dt)
    assert(!t.getField("A_FIELD").isRowKey)
    assert(DataTypeParserWrapper.parse("DOUBLE") === t.getField("B_FIELD").dt)
    assert(DataTypeParserWrapper.parse("BINARY") === t.getField("C_FIELD").dt)
  }

  test("compatibility") {
    val m = Map(
      "hbase.columns.mapping" ->
        "KEY_FIELD STRING :key, A_FIELD STRING c:a, B_FIELD DOUBLE c:b, C_FIELD BINARY c:c,",
      "hbase.table" -> "t1")
    val t = HBaseTableCatalog(m)
    assert(t.namespace === "default")
    assert(t.name == "t1")
    assert(t.getField("KEY_FIELD").isRowKey)
    assert(DataTypeParserWrapper.parse("STRING") === t.getField("A_FIELD").dt)
    assert(!t.getField("A_FIELD").isRowKey)
    assert(DataTypeParserWrapper.parse("DOUBLE") === t.getField("B_FIELD").dt)
    assert(DataTypeParserWrapper.parse("BINARY") === t.getField("C_FIELD").dt)
  }
}
