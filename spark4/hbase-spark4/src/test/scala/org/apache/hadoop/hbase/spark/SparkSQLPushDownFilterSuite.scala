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

import java.util
import java.util.ArrayList
import org.apache.hadoop.hbase.KeyValue
import org.apache.hadoop.hbase.spark.datasources.NaiveEncoder
import org.apache.hadoop.hbase.util.Bytes
import org.scalatest.funsuite.AnyFunSuite

class SparkSQLPushDownFilterSuite extends AnyFunSuite {
  private val family = Bytes.toBytes("cf")
  private val qualifier = Bytes.toBytes("n")

  private def intFilter(expression: DynamicLogicExpression, value: Int): SparkSQLPushDownFilter = {
    val columns = new ArrayList[PushdownMappedField]()
    columns.add(new PushdownMappedField {
      override def colName(): String = "n"
      override def cfBytes(): Array[Byte] = family
      override def colBytes(): Array[Byte] = qualifier
    })
    new SparkSQLPushDownFilter(
      expression,
      Array[Array[Byte]](Bytes.toBytes(value)),
      columns,
      classOf[NaiveEncoder].getName)
  }

  // Feeds the versions of cf:n newest first, as a RegionServer does, and returns whether the
  // filter keeps the row.
  private def keeps(filter: SparkSQLPushDownFilter, row: String, newestFirst: Int*): Boolean = {
    newestFirst.zipWithIndex.foreach {
      case (value, i) =>
        val ts = (newestFirst.size - i).toLong
        filter.filterCell(
          new KeyValue(Bytes.toBytes(row), family, qualifier, ts, Bytes.toBytes(value)))
    }
    !filter.filterRow()
  }

  test("pushdown filters require complete rows before and after serialization") {
    val filter = new SparkSQLPushDownFilter(
      new IsNullLogicExpression("value", false),
      Array.empty[Array[Byte]],
      new ArrayList[PushdownMappedField](),
      classOf[NaiveEncoder].getName)
    assert(filter.hasFilterRow())
    assert(SparkSQLPushDownFilter.parseFrom(filter.toByteArray).hasFilterRow())
  }

  test("HBASE-30745 pushdown filters compare the newest version of each column") {
    val filter = intFilter(new EqualLogicExpression("n", 0, false), 5)
    for (f <- Seq(filter, SparkSQLPushDownFilter.parseFrom(filter.toByteArray))) {
      assert(keeps(f, "a", 5, 3))
      assert(!keeps(f, "b", 3, 5))
      assert(keeps(f, "c", 5))
      assert(!keeps(f, "d", 3))
    }
  }

  test("HBASE-30745 a row whose evaluation fails does not leak values into the next row") {
    val failOnce = new EqualLogicExpression("n", 0, false) {
      var failed = false
      override def execute(
          columnToCurrentRowValueMap: util.HashMap[String, ByteArrayComparable],
          valueFromQueryValueArray: Array[Array[Byte]]): Boolean = {
        if (!failed) {
          failed = true
          throw new IllegalStateException("expected by the test")
        }
        super.execute(columnToCurrentRowValueMap, valueFromQueryValueArray)
      }
    }
    val filter = intFilter(failOnce, 5)
    // A failed evaluation keeps the row so that Spark can decide.
    assert(keeps(filter, "a", 5))
    assert(!keeps(filter, "b", 3))
  }
}
