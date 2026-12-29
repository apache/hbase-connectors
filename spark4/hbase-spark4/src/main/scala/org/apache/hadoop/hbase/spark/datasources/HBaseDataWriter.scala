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

import java.util.ArrayList
import org.apache.hadoop.hbase.TableName
import org.apache.hadoop.hbase.client.{Put, Table}
import org.apache.hadoop.hbase.spark.{AvroSerdes, HBaseConnectionCache, Logging, SmartConnection}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.util.DateTimeUtils
import org.apache.spark.sql.connector.write.{DataWriter, WriterCommitMessage}
import org.apache.spark.sql.types._
import org.apache.yetus.audience.InterfaceAudience
import scala.collection.immutable.BitSet

/**
 * This is a new class in the spark4 module. Implements DataWriter[InternalRow] for the DS V2 write path.
 * Each instance handles one Spark partition on an executor. Converts InternalRow to HBase Put operations
 * and writes them via Table.put(List[Put]) with client-side batching.
 *
 * In the spark 3 DS V1 model, this logic was inside DefaultSource.insert() which used
 * rdd.map(convertToPut).saveAsHadoopDataset() with the old mapred TableOutputFormat.
 *
 * @param schema
 * @param properties
 * @param catalog
 * @param wrappedConf
 * @param widenings input ordinals validated for numeric widening by the streaming sink
 */
@InterfaceAudience.Private
class HBaseDataWriter(
    schema: StructType,
    properties: Map[String, String],
    catalog: HBaseTableCatalog,
    wrappedConf: SerializableConfiguration,
    widenings: BitSet = BitSet.empty)
    extends DataWriter[InternalRow]
    with Logging {

  private val tableName = TableName.valueOf(s"${catalog.namespace}:${catalog.name}")

  private val timestamp = properties.get(HBaseSparkConf.TIMESTAMP).map(_.toLong)
  private val hasWidenings = widenings.nonEmpty

  private val rkFields = catalog.getRowKey
  private val rkIdxedFields = rkFields.map { f => (schema.fieldIndex(f.colName), f) }
  private val isCompositeKey = rkIdxedFields.length > 1
  private val colIdxedFields = schema.fieldNames
    .filter(name => !rkFields.map(_.colName).contains(name))
    .map(name => (schema.fieldIndex(name), catalog.sMap.getField(name)))

  private val batchSize = properties
    .get(HBaseSparkConf.BULKGET_SIZE)
    .map(_.toInt)
    .getOrElse(HBaseSparkConf.DEFAULT_BULKGET_SIZE)

  private val putBuffer = new ArrayList[Put](batchSize)

  // Spark calls createWriter outside its failure handling, so nothing releases resources taken
  // by a constructor that throws. Validate above first, then take the connection and table last.
  private val connection: SmartConnection = HBaseConnectionCache.getConnection(wrappedConf.value)
  private val table: Table =
    try {
      connection.getTable(tableName)
    } catch {
      case e: Throwable =>
        connection.close()
        throw e
    }
  private var closed = false

  override def write(record: InternalRow): Unit = {
    val rowKeyBytes = buildRowKey(record)
    val put = timestamp.fold(new Put(rowKeyBytes))(new Put(rowKeyBytes, _))

    colIdxedFields.foreach {
      case (idx, field) =>
        if (!record.isNullAt(idx)) {
          val valueBytes = getValueBytes(record, idx, field)
          put.addColumn(field.cfBytes, field.colBytes, valueBytes)
        }
    }

    putBuffer.add(put)
    if (putBuffer.size() >= batchSize) {
      flushPuts()
    }
  }

  override def commit(): WriterCommitMessage = {
    flushPuts()
    HBaseWriterCommitMessage()
  }

  override def abort(): Unit = putBuffer.clear()

  // Spark always calls close() after commit() or abort(), including when commit() throws and
  // abort() follows, so resources are released here exactly once.
  override def close(): Unit = {
    if (!closed) {
      closed = true
      try {
        table.close()
      } finally {
        connection.close()
      }
    }
  }

  private def flushPuts(): Unit = {
    if (!putBuffer.isEmpty) {
      table.put(putBuffer)
      putBuffer.clear()
    }
  }

  private def buildRowKey(record: InternalRow): Array[Byte] = {
    val rowBytes = rkIdxedFields.zipWithIndex.map {
      case ((idx, field), index) =>
        require(!record.isNullAt(idx), s"Row key column '${field.colName}' must not be null")
        val bytes = getValueBytes(record, idx, field)
        if (isCompositeKey && field.length != -1) {
          require(
            bytes.length == field.length,
            s"Row key column '${field.colName}' expected ${field.length} bytes but got ${bytes.length}")
        }
        if (field.length == -1 && field.dt == StringType && index < rkIdxedFields.length - 1) {
          require(
            !bytes.contains(HBaseTableCatalog.delimiter),
            s"Row key column '${field.colName}' cannot contain the delimiter")
          bytes :+ HBaseTableCatalog.delimiter
        } else {
          require(
            field.length != -1 || index == rkIdxedFields.length - 1,
            s"Variable-length row key column '${field.colName}' must be last or a string")
          bytes
        }
    }
    val totalLen = rowBytes.foldLeft(0)(_ + _.length)
    val result = new Array[Byte](totalLen)
    var offset = 0
    rowBytes.foreach {
      bytes =>
        System.arraycopy(bytes, 0, result, offset, bytes.length)
        offset += bytes.length
    }
    result
  }

  private def getValueBytes(row: InternalRow, idx: Int, field: Field): Array[Byte] = {
    if (hasWidenings && widenings.contains(idx)) {
      // InternalRow getters interpret the stored bits. Read the source type before converting.
      Utils.toBytes(row.get(idx, schema(idx).dataType), field)
    } else if (field.exeSchema.isDefined) {
      val value = field.dt match {
        case st: StructType => row.getStruct(idx, st.length)
        case _ => row.get(idx, field.dt)
      }
      val converted = field.catalystToAvroFromInternalRow(value)
      AvroSerdes.serialize(converted, field.exeSchema.get)
    } else {
      field.dt match {
        case BooleanType => Bytes.toBytes(row.getBoolean(idx))
        case ByteType => Array(row.getByte(idx))
        case ShortType => Bytes.toBytes(row.getShort(idx))
        case IntegerType => Bytes.toBytes(row.getInt(idx))
        case LongType => Bytes.toBytes(row.getLong(idx))
        case FloatType => Bytes.toBytes(row.getFloat(idx))
        case DoubleType => Bytes.toBytes(row.getDouble(idx))
        case StringType => Bytes.toBytes(row.getUTF8String(idx).toString)
        case BinaryType => row.getBinary(idx)
        // Same millis as Spark 3's java.sql.Date/Timestamp.getTime, which the read path expects:
        // local midnight for dates, and microseconds floored to milliseconds for timestamps.
        case DateType => Bytes.toBytes(DateTimeUtils.toJavaDate(row.getInt(idx)).getTime)
        case TimestampType =>
          Bytes.toBytes(DateTimeUtils.toJavaTimestamp(row.getLong(idx)).getTime)
        case dt: DecimalType =>
          Bytes.toBytes(row.getDecimal(idx, dt.precision, dt.scale).toJavaBigDecimal)
        case _ => throw new UnsupportedOperationException(s"unsupported data type ${field.dt}")
      }
    }
  }
}
