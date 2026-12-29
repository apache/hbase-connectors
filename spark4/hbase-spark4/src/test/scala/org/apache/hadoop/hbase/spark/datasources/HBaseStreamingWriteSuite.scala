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

import org.apache.spark.sql.types._
import org.scalatest.funsuite.AnyFunSuite

class HBaseStreamingWriteSuite extends AnyFunSuite {

  private val schema = new StructType().add("key", StringType).add("name", StringType)

  test("HBASE-30753 keys and values only allow lossless numeric assignments") {
    val types = Seq(ByteType, ShortType, IntegerType, LongType, FloatType, DoubleType)
    val allowed = Map[DataType, Set[DataType]](
      ByteType -> types.toSet,
      ShortType -> Set(ShortType, IntegerType, LongType, FloatType, DoubleType),
      IntegerType -> Set(IntegerType, LongType, DoubleType),
      LongType -> Set(LongType),
      FloatType -> Set(FloatType, DoubleType),
      DoubleType -> Set(DoubleType))
    for (from <- types; to <- types; column <- Seq("key", "name")) {
      val options = Map(
        HBaseTableCatalog.TABLE_KEY -> "writertable",
        HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY -> s"key ${to.sql} :key, name ${to.sql} cf:name")
      val input = StructType(schema.fields.map {
        field => field.copy(dataType = if (field.name == column) from else to)
      })
      withClue(s"$column: ${from.sql} to ${to.sql}: ") {
        if (allowed(from).contains(to)) {
          new HBaseStreamingWrite(input, options)
        } else {
          val error = intercept[IllegalArgumentException](new HBaseStreamingWrite(input, options))
          assert(error.getMessage.contains(s"'$column' of type ${to.sql}"))
        }
      }
    }
  }

  test("HBASE-30753 checks names and preserves partial updates and null cells") {
    val options = Map(
      HBaseTableCatalog.TABLE_KEY -> "writertable",
      HBaseTableCatalog.SCHEMA_COLUMNS_MAPPING_KEY ->
        "key STRING :key, name STRING cf:name, age INT cf:age")
    def check(input: StructType): Unit = {
      new HBaseStreamingWrite(input, options)
    }

    check(schema)
    check(schema.add("age", NullType))
    intercept[IllegalArgumentException](check(new StructType().add("name", StringType)))
    intercept[IllegalArgumentException](check(new StructType().add("key", NullType)))
    intercept[IllegalArgumentException](check(schema.add("name", StringType)))
    intercept[IllegalArgumentException](check(schema.add("unknown", StringType)))
  }

  test("HBASE-30753 rejects different logical types with the same storage width") {
    for ((from, to) <- Seq(
        (IntegerType, DateType),
        (TimestampType, LongType),
        (DecimalType(10, 2), DecimalType(10, 3)))) {
      val input = new StructType().add("key", StringType).add("v", from)
      val json = s"""{"table":{"name":"writertable"},"rowkey":"key","columns":{
        |"key":{"cf":"rowkey","col":"key","type":"string"},
        |"v":{"cf":"cf","col":"v","type":"${to.sql}"}}}""".stripMargin
      val error = intercept[IllegalArgumentException] {
        new HBaseStreamingWrite(input, Map("catalog" -> json))
      }
      assert(error.getMessage.contains(s"Cannot write ${from.sql} to column 'v' of type ${to.sql}"))
    }
  }

  test("HBASE-30753 checks nested Avro fields by name, order and type") {
    val avro = """{"type":"record","name":"person","fields":[
      |{"name":"first","type":"int"},{"name":"second","type":"int"}]}""".stripMargin
    val json = """{"table":{"name":"writertable"},"rowkey":"key","columns":{
      |"key":{"cf":"rowkey","col":"key","type":"string"},
      |"name":{"cf":"cf","col":"name","avro":"person"}}}""".stripMargin
    val options = Map("catalog" -> json, "person" -> avro)
    def check(valueType: String): Unit = {
      val input = new StructType().add("key", StringType).add("name", valueType)
      new HBaseStreamingWrite(input, options)
    }

    check("struct<first:int,second:int>")
    intercept[IllegalArgumentException](check("struct<second:int,first:int>"))
    intercept[IllegalArgumentException](check("struct<first:float,second:int>"))
  }
}
