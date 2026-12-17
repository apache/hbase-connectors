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

import org.apache.hadoop.hbase.util.Bytes
import org.scalatest.funsuite.AnyFunSuite

class KeyFamilyQualifierSuite extends AnyFunSuite {
  test("Sort versions of the same cell by descending timestamp") {
    val row = Bytes.toBytes("row")
    val family = Bytes.toBytes("family")
    val qualifier = Bytes.toBytes("qualifier")
    val oldest = new KeyFamilyQualifier(row, family, qualifier, 0L)
    val middle = new KeyFamilyQualifier(row, family, qualifier, 1L << 32)
    val newest = new KeyFamilyQualifier(row, family, qualifier, (1L << 32) + 1)
    val otherColumn = new KeyFamilyQualifier(row, family, Bytes.toBytes("another"), 0L)

    assert(
      Seq(middle, oldest, newest, otherColumn).sorted ==
        Seq(otherColumn, newest, middle, oldest))
    assert(middle.compareTo(oldest) < 0)
    assert(oldest.compareTo(middle) > 0)
  }

  test("Sort keys without an explicit timestamp using the bulk load default") {
    val row = Bytes.toBytes("row")
    val family = Bytes.toBytes("family")
    val qualifier = Bytes.toBytes("qualifier")
    val defaultKey = new KeyFamilyQualifier(row, family, qualifier)
    val explicitZero = new KeyFamilyQualifier(row, family, qualifier, 0L)
    val newest = new KeyFamilyQualifier(row, family, qualifier, 1L << 32)
    val ordering = KeyFamilyQualifier.bulkLoadOrdering(123L)

    assert(
      Seq(explicitZero, newest, defaultKey).sorted(ordering) ==
        Seq(newest, defaultKey, explicitZero))
    assert(ordering.compare(defaultKey, new KeyFamilyQualifier(row, family, qualifier, 123L)) == 0)
  }
}
