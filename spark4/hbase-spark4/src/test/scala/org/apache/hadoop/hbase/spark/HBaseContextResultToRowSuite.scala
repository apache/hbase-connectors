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

import org.apache.hadoop.hbase.{Cell, KeyValue}
import org.apache.hadoop.hbase.client.{ClientUtil, Result}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.Row
import org.scalatest.funsuite.AnyFunSuite

class HBaseContextResultToRowSuite extends AnyFunSuite {

  private val row = Bytes.toBytes("row1")

  private def cell(family: String, qualifier: String, ts: Long, value: String): Cell =
    new KeyValue(row, Bytes.toBytes(family), Bytes.toBytes(qualifier), ts, Bytes.toBytes(value))

  test("empty results produce no row") {
    val project = HBaseContextRows.resultToRow(Seq("a"))
    assert(project(Result.EMPTY_RESULT).isEmpty)
    assert(project(Result.create(Array.empty[Cell])).isEmpty)
  }

  test("cursor results produce no row") {
    val cursor = Result.createCursorResult(ClientUtil.createCursor(row))
    assert(cursor.isCursor)
    assert(HBaseContextRows.resultToRow(Seq("a"))(cursor).isEmpty)
  }

  test("columns are returned in the requested order with nulls for missing ones") {
    val result = Result.create(Array(cell("c", "a", 1L, "va"), cell("c", "b", 1L, "vb")))
    assert(
      HBaseContextRows.resultToRow(Seq("b", "missing", "a"))(result) ==
        Some(Row("vb", null, "va")))
  }

  test("the latest version of a multi-version column is returned") {
    // Result cells are ordered newest version first.
    val result = Result.create(
      Array(cell("c", "a", 3L, "newest"), cell("c", "a", 2L, "middle"), cell("c", "a", 1L, "old")))
    assert(HBaseContextRows.resultToRow(Seq("a"))(result) == Some(Row("newest")))
  }

  test("a requested qualifier in several families is ambiguous") {
    val result = Result.create(
      Array(cell("c1", "a", 1L, "fromC1"), cell("c1", "b", 1L, "b"), cell("c2", "a", 5L, "fromC2")))
    val project = HBaseContextRows.resultToRow(Seq("a", "b"))
    val error = intercept[IllegalArgumentException](project(result))
    assert(error.getMessage.contains("Ambiguous qualifier 'a' in families 'c1' and 'c2'"))
  }
}
