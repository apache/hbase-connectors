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

import java.io.{DataInput, DataOutput}
import java.util
import org.apache.hadoop.hbase.client.Result
import org.apache.hadoop.hbase.io.ImmutableBytesWritable
import org.apache.hadoop.hbase.mapreduce.TableSnapshotInputFormat
import org.apache.hadoop.hbase.mapreduce.TableSnapshotInputFormat.TableSnapshotRegionSplit
import org.apache.hadoop.io.Writable
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.yetus.audience.InterfaceAudience

@InterfaceAudience.Private
private[spark] class SnapshotInputFormat extends TableSnapshotInputFormat {
  override def getSplits(context: JobContext): util.List[InputSplit] = {
    val splits = super.getSplits(context)
    val iterator = splits.listIterator()
    while (iterator.hasNext) {
      val split = iterator.next()
      if (split.getLength == 0L) {
        iterator.set(new SnapshotInputSplit(split.asInstanceOf[TableSnapshotRegionSplit]))
      }
    }
    splits
  }

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext): RecordReader[ImmutableBytesWritable, Result] = split match {
    case snapshotSplit: SnapshotInputSplit =>
      val reader = super.createRecordReader(snapshotSplit.delegate, context)
      new RecordReader[ImmutableBytesWritable, Result] {
        override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
          reader.initialize(split.asInstanceOf[SnapshotInputSplit].delegate, context)

        override def nextKeyValue(): Boolean = reader.nextKeyValue()
        override def getCurrentKey: ImmutableBytesWritable = reader.getCurrentKey
        override def getCurrentValue: Result = reader.getCurrentValue
        override def getProgress: Float = reader.getProgress
        override def close(): Unit = reader.close()
      }
    case _ => super.createRecordReader(split, context)
  }
}

/**
 * HBASE-29272: HBase can report zero for a valid split. Give Spark a positive length so it
 * schedules that split even when spark.hadoopRDD.ignoreEmptySplits is enabled.
 */
@InterfaceAudience.Private
private[spark] class SnapshotInputSplit(val delegate: TableSnapshotRegionSplit)
    extends InputSplit
    with Writable {
  def this() = this(new TableSnapshotRegionSplit)

  override def getLength: Long = 1L
  override def getLocations: Array[String] = delegate.getLocations
  override def write(out: DataOutput): Unit = delegate.write(out)
  override def readFields(in: DataInput): Unit = delegate.readFields(in)
}
