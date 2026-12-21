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

import org.apache.hadoop.hbase.filter.{ColumnPaginationFilter, Filter => HBaseFilter, FilterList}
import org.apache.hadoop.hbase.spark.{DynamicLogicExpression, GreaterThanOrEqualLogicExpression, LessThanLogicExpression}
import org.apache.spark.sql.sources._
import org.apache.spark.sql.types._
import org.apache.yetus.audience.InterfaceAudience

@InterfaceAudience.Private
private[spark] object PredicatePushdownSupport {

  // Inspect the original filters, including residual predicates. Restricting a Scan/Get to
  // requested qualifiers can hide rows whose only cells are in other columns.
  def containsNullCheck(filter: Filter): Boolean = filter match {
    case IsNull(_) | IsNotNull(_) | EqualNullSafe(_, _) => true
    case And(left, right) => containsNullCheck(left) || containsNullCheck(right)
    case Or(left, right) => containsNullCheck(left) || containsNullCheck(right)
    case Not(child) => containsNullCheck(child)
    case _ => false
  }

  def isSupported(
      filter: Filter,
      dataTypeOf: String => Option[DataType],
      isNaiveEncoder: Boolean,
      allowBoolean: Boolean): Boolean = {
    def hasSafeLiteral(attr: String, value: Any): Boolean = {
      (dataTypeOf(attr), value) match {
        case (Some(ByteType), _: Byte) => true
        case (Some(ShortType), _: Short) => true
        case (Some(IntegerType), _: Int) => true
        case (Some(LongType), _: Long) => true
        case (Some(StringType), _: String) => true
        case (Some(BinaryType), _: Array[Byte]) => true
        // shortcut: temporal, decimal and floating point comparisons stay in Spark until
        // encoding, SQL comparison semantics and row-key pruning are all supported.
        case _ => false
      }
    }

    // Only the exact built-in NaiveEncoder has validated comparison tags and row-key ranges.
    // Subclasses and custom encoders may override either operation, so their ranges stay in Spark.
    // Byte has no comparison tag, and its ranges do not split signed values at zero.
    def supportsRange(attr: String, value: Any): Boolean =
      isNaiveEncoder && hasSafeLiteral(attr, value) && !dataTypeOf(attr).contains(ByteType)

    // Check the whole predicate because IS NULL can refer to a different column.
    // For flag = false OR note IS NULL, Spark keeps (true, "") because the reader
    // decodes the empty note as null. The server sees a present cell (HBASE-30575).
    lazy val referencesBoolean = filter.references.exists(a => dataTypeOf(a).contains(BooleanType))

    def supported(f: Filter): Boolean = f match {
      case BooleanComparison(attr, _) =>
        isNaiveEncoder && allowBoolean && dataTypeOf(attr).contains(BooleanType)
      case EqualTo(attr, value) => hasSafeLiteral(attr, value)
      case LessThan(attr, value) => supportsRange(attr, value)
      case LessThanOrEqual(attr, value) => supportsRange(attr, value)
      case GreaterThan(attr, value) => supportsRange(attr, value)
      case GreaterThanOrEqual(attr, value) => supportsRange(attr, value)
      case StringStartsWith(attr, value) => value != null && dataTypeOf(attr).contains(StringType)
      case IsNull(attr) => dataTypeOf(attr).isDefined && !referencesBoolean
      case IsNotNull(attr) => dataTypeOf(attr).isDefined
      case And(left, right) => supported(left) && supported(right)
      case Or(left, right) => supported(left) && supported(right)
      case _ => false
    }
    supported(filter)
  }
}

@InterfaceAudience.Private
private[spark] object BooleanComparison {
  def contains(filter: Filter): Boolean = filter match {
    case And(left, right) => contains(left) || contains(right)
    case Or(left, right) => contains(left) || contains(right)
    case _ => unapply(filter).isDefined
  }

  // HBase applies the scan's version limit *after* filterCell. Even a single-version
  // read can otherwise overwrite a matching value with an older version. Include
  // every qualifier, but skip its older cells via INCLUDE_AND_NEXT_COL.
  def latestVersionOnly(filter: HBaseFilter): HBaseFilter =
    new FilterList(new ColumnPaginationFilter(Int.MaxValue, 0), filter)

  // Only comparisons that select exactly one of the two non-null Boolean values.
  def unapply(filter: Filter): Option[(String, Boolean)] = filter match {
    case EqualTo(attr, value: Boolean) => Some(attr -> value)
    // Catalyst can express flag = false as NOT (flag = true).
    case Not(EqualTo(attr, value: Boolean)) => Some(attr -> !value)
    case GreaterThan(attr, false) => Some(attr -> true)
    case GreaterThanOrEqual(attr, true) => Some(attr -> true)
    case LessThan(attr, true) => Some(attr -> false)
    case LessThanOrEqual(attr, false) => Some(attr -> false)
    case _ => None
  }

  // Readers test the first byte for zero. In unsigned byte order 0x01 is the first
  // true value, even when the cell contains more than one byte.
  def boundary(encoder: BytesEncoder): Array[Byte] =
    encoder.encode(BinaryType, Array[Byte](1))

  def expression(attr: String, value: Boolean, index: Int): DynamicLogicExpression =
    if (value) new GreaterThanOrEqualLogicExpression(attr, index)
    else new LessThanLogicExpression(attr, index)
}
