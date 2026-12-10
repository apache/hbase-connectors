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
import java.net.URL
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.hbase.HBaseConfiguration
import org.apache.hadoop.hbase.spark.LatestHBaseContextCache
import org.apache.spark.SparkContext

private[datasources] object HBaseClientConfiguration {

  def resolve(
      properties: Map[String, String],
      sparkContext: SparkContext): SerializableConfiguration = {
    val conf = properties.get(HBaseSparkConf.HBASE_CONFIG_LOCATION) match {
      case Some(resources) =>
        val sessionConf = HBaseConfiguration.create(sparkContext.hadoopConfiguration)
        val xmlConf = new Configuration(false)
        xmlConf.setQuietMode(false)
        resources.split(",", -1).foreach {
          resource => xmlConf.addResource(resourceUrl(resource.trim, xmlConf))
        }
        // Session values are copied with set(), so adding XML directly cannot override them.
        HBaseConfiguration.merge(sessionConf, xmlConf)
        sessionConf
      case None =>
        val useHBaseContext = properties
          .get(HBaseSparkConf.USE_HBASECONTEXT)
          .map(_.toBoolean)
          .getOrElse(HBaseSparkConf.DEFAULT_USE_HBASECONTEXT)
        val context = if (useHBaseContext) LatestHBaseContextCache.latest else null
        if (context != null) new Configuration(context.config)
        else HBaseConfiguration.create(sparkContext.hadoopConfiguration)
    }
    // Hadoop loads XML lazily. Load it on the driver before handing the configuration to Spark.
    conf.size()
    new SerializableConfiguration(conf)
  }

  private def resourceUrl(resource: String, conf: Configuration): URL = {
    val option = HBaseSparkConf.HBASE_CONFIG_LOCATION
    require(resource.nonEmpty, s"$option contains an empty resource name")
    val path = new Path(resource)
    val uri = path.toUri
    val scheme = uri.getScheme
    val file = new File(uri.getPath)
    val url = if ((scheme == null || scheme == "file") && file.isFile) {
      file.toURI.toURL
    } else if (scheme == null && !path.isAbsolute && !resource.startsWith("./") &&
      !resource.startsWith("../")) {
      conf.getResource(resource)
    } else {
      null
    }
    if (url == null) {
      throw new IllegalArgumentException(
        s"$option resource '$resource' was not found on the driver filesystem or classpath")
    }
    url
  }
}
