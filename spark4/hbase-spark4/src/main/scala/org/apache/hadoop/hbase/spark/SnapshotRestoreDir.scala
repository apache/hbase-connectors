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

import java.util.UUID
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.hbase.HConstants
import org.apache.hadoop.hbase.spark.datasources.HBaseSparkConf
import org.apache.hadoop.hbase.util.CommonFSUtils
import org.apache.spark.scheduler.{SparkListener, SparkListenerApplicationEnd}
import scala.util.control.NonFatal

/** Driver-side restore directory shared by the snapshot reads of one HBaseContext. */
private[spark] final class SnapshotRestoreDir(conf: Configuration, applicationId: String)
    extends SparkListener
    with Logging {
  private val fs = CommonFSUtils.getRootDirFileSystem(conf)
  private val baseDir = Option(conf.getTrimmed(HBaseSparkConf.SNAPSHOT_RESTORE_DIR))
    .map(dir => new Path(dir))
    .getOrElse {
      val staging =
        conf.get(HConstants.TEMPORARY_FS_DIRECTORY_KEY, HConstants.DEFAULT_TEMPORARY_HDFS_DIRECTORY)
      new Path(staging, "snapshot-scan")
    }

  // Multiple contexts can share an application ID. Only delete our own subtree.
  val path: Path = fs.makeQualified(new Path(baseDir, s"$applicationId-${UUID.randomUUID()}"))

  override def onApplicationEnd(event: SparkListenerApplicationEnd): Unit = {
    try {
      if (fs.exists(path) && !fs.delete(path, true)) {
        logWarning(s"Failed to delete snapshot restore directory $path")
      }
    } catch {
      case NonFatal(e) => logWarning(s"Failed to delete snapshot restore directory $path", e)
    }
  }
}
