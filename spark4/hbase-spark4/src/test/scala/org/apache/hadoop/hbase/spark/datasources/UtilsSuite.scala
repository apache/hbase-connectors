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

import org.apache.hadoop.hbase.spark.AvroSerdes
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.types.StringType
import org.apache.spark.unsafe.types.UTF8String
import org.scalatest.funsuite.AnyFunSuite

class UtilsSuite extends AnyFunSuite {

  private val primitiveValues = Seq[(String, Seq[Any])](
    "boolean" -> Seq(false, true),
    "int" -> Seq(Int.MinValue, -2, 0, 100, Int.MaxValue),
    "long" -> Seq(Long.MinValue, -2L, 0L, 100L, Long.MaxValue),
    "float" -> Seq(Float.NegativeInfinity, -1.0f, -0.0f, 0.0f, Float.PositiveInfinity, Float.NaN),
    "double" -> Seq(
      Double.NegativeInfinity,
      -1.0d,
      -0.0d,
      0.0d,
      Double.PositiveInfinity,
      Double.NaN),
    "string" -> Seq("", "HBase", "中文"))

  for ((name, values) <- primitiveValues) {
    test(s"primitive Avro $name uses the raw HBase encoding") {
      val field = Field("value", "cf", "value", avroSchema = Some("\"" + name + "\""))
      for (value <- values) {
        val bytes = AvroSerdes.serialize(value, field.exeSchema.get)
        val padded = Array(99.toByte) ++ bytes ++ Array(99.toByte)
        val actual = Utils.hbaseFieldToScalaType(field, padded, 1, bytes.length)
        value match {
          case f: Float =>
            assert(
              java.lang.Float.floatToIntBits(actual.asInstanceOf[Float]) ==
                java.lang.Float.floatToIntBits(f))
          case d: Double =>
            assert(
              java.lang.Double.doubleToLongBits(actual.asInstanceOf[Double]) ==
                java.lang.Double.doubleToLongBits(d))
          case _ => assert(actual == value)
        }
      }
    }
  }

  for (schema <- Seq("\"bytes\"", """{"type":"fixed","name":"Value","size":3}""")) {
    test(s"primitive Avro $schema copies the raw byte slice") {
      val field = Field("value", "cf", "value", avroSchema = Some(schema))
      val bytes = AvroSerdes.serialize(Array[Byte](-1, 0, 2), field.exeSchema.get)
      val padded = Array(99.toByte) ++ bytes ++ Array(99.toByte)
      val actual = Utils
        .hbaseFieldToScalaType(field, padded, 1, bytes.length)
        .asInstanceOf[Array[Byte]]
      assert(actual.sameElements(bytes))
      assert(!(actual eq padded))
    }
  }

  test("Avro records retain Avro binary decoding") {
    val field = Field(
      "value",
      "cf",
      "value",
      avroSchema =
        Some("""{"type":"record","name":"Value","fields":[{"name":"number","type":"int"}]}"""))
    val bytes = Utils.toBytes(Row(100), field)
    assert(Utils.hbaseFieldToScalaType(field, bytes, 0, bytes.length) == Row(100))
  }

  for (schema <- Seq("""["null", "int"]""", """["int", "null"]""")) {
    test(s"nullable primitive Avro $schema uses the raw HBase encoding") {
      val field = Field("value", "cf", "value", avroSchema = Some(schema))
      for (value <- Seq(Int.MinValue, -2, 0, 100, Int.MaxValue)) {
        val bytes = Utils.toBytes(value, field)
        assert(Utils.hbaseFieldToScalaType(field, bytes, 0, bytes.length) == value)
      }
    }
  }

  // Mirrors HBaseDataWriter: InternalRow value -> Avro converter -> AvroSerdes.serialize.
  private def writeAsDataWriter(field: Field, value: Any): Array[Byte] =
    AvroSerdes.serialize(field.catalystToAvroFromInternalRow(value), field.exeSchema.get)

  private val fixedSchema = """{"type":"fixed","name":"Value","size":3}"""
  for (schema <- Seq(fixedSchema, s"""["null", $fixedSchema]""")) {
    test(s"top-level Avro $schema written by the data writer reads back") {
      val field = Field("value", "cf", "value", avroSchema = Some(schema))
      val original = Array[Byte](-1, 0, 2)
      val bytes = writeAsDataWriter(field, original)
      val actual = Utils
        .hbaseFieldToScalaType(field, bytes, 0, bytes.length)
        .asInstanceOf[Array[Byte]]
      assert(actual.sameElements(original))
    }
  }

  private val enumSchema = """{"type":"enum","name":"Color","symbols":["RED","GREEN"]}"""
  for (schema <- Seq(enumSchema, s"""["null", $enumSchema]""")) {
    test(s"top-level Avro $schema written by the data writer reads back") {
      val field = Field("value", "cf", "value", avroSchema = Some(schema))
      assert(field.dt == StringType)
      val bytes = writeAsDataWriter(field, UTF8String.fromString("GREEN"))
      assert(bytes.sameElements(Bytes.toBytes("GREEN")))
      assert(Utils.hbaseFieldToScalaType(field, bytes, 0, bytes.length) == "GREEN")
    }
  }

  private val recordSchema =
    """{"type":"record","name":"Value","fields":[{"name":"name","type":"string"}]}"""
  for (schema <- Seq(s"""["null", $recordSchema]""", s"""[$recordSchema, "null"]""")) {
    test(s"nullable Avro record $schema written by the data writer reads back") {
      val field = Field("value", "cf", "value", avroSchema = Some(schema))
      val bytes = writeAsDataWriter(field, InternalRow(UTF8String.fromString("hello")))
      assert(Utils.hbaseFieldToScalaType(field, bytes, 0, bytes.length) == Row("hello"))
    }
  }

  test("single-branch Avro union written by the data writer reads back") {
    // The catalog needs "type": converting ["int"] to a Spark type is not supported.
    val field =
      Field("value", "cf", "value", sType = Some("int"), avroSchema = Some("""["int"]"""))
    val bytes = writeAsDataWriter(field, 100)
    assert(bytes.sameElements(Bytes.toBytes(100)))
    assert(Utils.hbaseFieldToScalaType(field, bytes, 0, bytes.length) == 100)
  }

}
