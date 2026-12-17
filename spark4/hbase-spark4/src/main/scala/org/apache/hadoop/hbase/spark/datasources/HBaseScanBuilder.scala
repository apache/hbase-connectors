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

import org.apache.hadoop.hbase.spark.Logging
import org.apache.spark.sql.connector.read.{Scan, ScanBuilder, SupportsPushDownFilters, SupportsPushDownRequiredColumns}
import org.apache.spark.sql.sources._
import org.apache.spark.sql.types.{BooleanType, DataType, StructType}
import org.apache.yetus.audience.InterfaceAudience

/**
 * This is a new class in the spark4 module.
 * Implements ScanBuilder, SupportsPushDownFilters, and SupportsPushDownRequiredColumns.
 * This is where Catalyst negotiates with the connector. Spark calls pushFilters() with
 * candidate predicates and the builder pushes what it can handle to HBase, but returns all of
 * them so Spark still evaluates every predicate after the scan.
 * Spark calls pruneColumns() to say which columns it actually needs.
 * Then build() produces the final scan plan.
 *
 * In the spark 3 V1 model, this negotiation happened implicitly via
 * PrunedFilteredScan.buildScan(requiredColumns, filters) as a single method call with no back-and-forth.
 *
 * @param schema
 * @param properties
 */
@InterfaceAudience.Private
class HBaseScanBuilder(schema: StructType, properties: Map[String, String])
    extends ScanBuilder
    with SupportsPushDownFilters
    with SupportsPushDownRequiredColumns
    with Logging {

  private val catalog = HBaseTableCatalog(properties)
  private val encoderClsName =
    properties.getOrElse(HBaseSparkConf.QUERY_ENCODER, HBaseSparkConf.DEFAULT_QUERY_ENCODER)
  @transient private val encoder = JavaBytesEncoder.create(encoderClsName)

  private var _pushedFilters: Array[Filter] = Array.empty
  private var _rowKeyFilters: Array[Filter] = Array.empty
  private var requiredSchema: StructType = schema

  override def pushFilters(filters: Array[Filter]): Array[Filter] = {
    val hasCompositeRowKey = catalog.getRowKey.size > 1

    def dataTypeOf(attr: String): Option[DataType] =
      catalog.sMap.map
        .get(attr)
        .filter(
          field =>
            !(field.isRowKey && (hasCompositeRowKey || field.dt == BooleanType)) &&
              field.avroSchema.isEmpty && field.serdes.isEmpty)
        .map(_.dt)

    val naiveEncoder = encoder.getClass == classOf[NaiveEncoder]
    val maxVersions = properties.get(HBaseSparkConf.MAX_VERSIONS).map(_.toInt)
    // A custom encoder may fall back to NaiveEncoder on the client alone.
    val allowBoolean = encoderClsName == HBaseSparkConf.DEFAULT_QUERY_ENCODER &&
      maxVersions.forall(_ == 1)
    val supported =
      filters.filter(
        PredicatePushdownSupport.isSupported(_, dataTypeOf, naiveEncoder, allowBoolean))

    _rowKeyFilters = supported

    val usePushDown = properties
      .get(HBaseSparkConf.PUSHDOWN_COLUMN_FILTER)
      .map(_.toBoolean)
      .getOrElse(HBaseSparkConf.DEFAULT_PUSHDOWN_COLUMN_FILTER)

    _pushedFilters = if (usePushDown) supported else Array.empty

    // Pushed filters are best-effort: SparkSQLPushDownFilter keeps rows it fails to evaluate.
    // Return every filter so Spark re-checks them after the scan, as the spark3 V1 relation does.
    filters
  }

  override def pushedFilters(): Array[Filter] = _pushedFilters

  override def pruneColumns(requiredSchema: StructType): Unit = {
    // The reader decodes each Avro cell using its full catalog schema.
    this.requiredSchema = StructType(requiredSchema.fieldNames.map(schema(_)))
  }

  override def build(): Scan = {
    new HBaseScan(
      requiredSchema,
      properties,
      catalog,
      _pushedFilters,
      _rowKeyFilters,
      encoderClsName,
      encoder)
  }
}
