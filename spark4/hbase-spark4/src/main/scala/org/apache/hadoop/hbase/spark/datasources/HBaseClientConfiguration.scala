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

import java.io.File
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.hbase.HBaseConfiguration
import org.apache.hadoop.hbase.spark.LatestHBaseContextCache
import org.apache.spark.SparkContext

private[datasources] object HBaseClientConfiguration {

  def resolve(
      properties: Map[String, String],
      sparkContext: SparkContext): SerializableConfiguration = {
    val useHBaseContext = properties
      .get(HBaseSparkConf.USE_HBASECONTEXT)
      .map(_.toBoolean)
      .getOrElse(HBaseSparkConf.DEFAULT_USE_HBASECONTEXT)
    val context = if (useHBaseContext) LatestHBaseContextCache.latest else null
    val conf = if (context != null) {
      new Configuration(context.config)
    } else {
      val sessionConf = HBaseConfiguration.create(sparkContext.hadoopConfiguration)
      properties.get(HBaseSparkConf.HBASE_CONFIG_LOCATION).foreach {
        resources =>
          resources.split(",").foreach {
            resource =>
              val path = new Path(resource)
              // Keep local files working while accepting Spark 3's classpath resource names.
              if (path.isAbsolute || path.toUri.getScheme != null ||
                resource.startsWith("./") || resource.startsWith("../") || new File(
                  path.toUri.getPath).isFile) {
                sessionConf.addResource(path)
              } else {
                sessionConf.addResource(resource)
              }
          }
      }
      sessionConf
    }
    // Hadoop loads XML lazily. Load it on the driver before handing the configuration to Spark.
    conf.size()
    new SerializableConfiguration(conf)
  }
}
