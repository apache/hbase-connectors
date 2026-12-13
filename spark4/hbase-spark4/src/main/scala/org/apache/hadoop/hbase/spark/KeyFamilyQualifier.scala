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

import java.io.Serializable
import org.apache.hadoop.hbase.util.Bytes
import org.apache.yetus.audience.InterfaceAudience

/**
 * This is the key to be used for sorting and shuffling.
 *
 * Partitioning uses the row key. Sorting uses the row key, family, qualifier,
 * and then the timestamp in descending order.
 *
 * @param rowKey    Record RowKey
 * @param family    Record ColumnFamily
 * @param qualifier Cell Qualifier
 * @param timestamp Cell version, if specified
 */
@InterfaceAudience.Public
class KeyFamilyQualifier private (
    val rowKey: Array[Byte],
    val family: Array[Byte],
    val qualifier: Array[Byte],
    private[spark] val timestamp: Option[Long])
    extends Comparable[KeyFamilyQualifier]
    with Serializable {

  /** Use the bulk load's default timestamp. */
  def this(rowKey: Array[Byte], family: Array[Byte], qualifier: Array[Byte]) =
    this(rowKey, family, qualifier, None)

  /** Use the given cell timestamp, including zero. */
  def this(rowKey: Array[Byte], family: Array[Byte], qualifier: Array[Byte], timestamp: Long) =
    this(rowKey, family, qualifier, Some(timestamp))

  private def compareColumn(o: KeyFamilyQualifier): Int = {
    var result = Bytes.compareTo(rowKey, o.rowKey)
    if (result == 0) {
      result = Bytes.compareTo(family, o.family)
      if (result == 0) result = Bytes.compareTo(qualifier, o.qualifier)
    }
    result
  }

  override def compareTo(o: KeyFamilyQualifier): Int = {
    val result = compareColumn(o)
    if (result == 0) KeyFamilyQualifier.timestampOrdering.compare(timestamp, o.timestamp)
    else result
  }

  override def toString: String = {
    Bytes.toString(rowKey) + ":" + Bytes.toString(family) + ":" + Bytes.toString(qualifier)
  }
}

object KeyFamilyQualifier {
  private val timestampOrdering = Ordering.Option(Ordering.Long).reverse

  private[spark] def bulkLoadOrdering(defaultTimestamp: Long): Ordering[KeyFamilyQualifier] =
    new Ordering[KeyFamilyQualifier] with Serializable {
      override def compare(left: KeyFamilyQualifier, right: KeyFamilyQualifier): Int = {
        val result = left.compareColumn(right)
        if (result == 0) {
          // HFiles require newer versions of the same column first.
          java.lang.Long.compare(
            right.timestamp.getOrElse(defaultTimestamp),
            left.timestamp.getOrElse(defaultTimestamp))
        } else result
      }
    }
}
