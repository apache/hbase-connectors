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

import org.apache.avro.Schema
import org.apache.hadoop.hbase.spark.{Logging, SchemaConverters}
import org.apache.hadoop.hbase.util.Bytes
import org.apache.spark.sql.types._
import org.apache.yetus.audience.InterfaceAudience
import org.json4s.DefaultFormats
import org.json4s.Formats
import org.json4s.jackson.JsonMethods
import scala.collection.mutable
import scala.jdk.CollectionConverters._

@InterfaceAudience.Private
case class Field(
    colName: String,
    cf: String,
    col: String,
    sType: Option[String] = None,
    avroSchema: Option[String] = None,
    serdes: Option[SerDes] = None,
    len: Int = -1)
    extends Logging {
  override def toString: String = s"$colName $cf $col"
  val isRowKey: Boolean = cf == HBaseTableCatalog.rowKey
  var start: Int = _
  def schema: Option[Schema] = avroSchema.map {
    x =>
      logDebug(s"avro: $x")
      val p = new Schema.Parser
      p.parse(x)
  }

  lazy val exeSchema: Option[Schema] = schema

  lazy val avroToCatalyst: Option[Any => Any] = {
    schema.map(SchemaConverters.createConverterToSQL(_))
  }

  lazy val catalystToAvro: (Any) => Any = {
    SchemaConverters.createConverterToAvro(dt, colName, "recordNamespace")
  }

  lazy val catalystToAvroFromInternalRow: (Any) => Any = {
    SchemaConverters.createConverterToAvroFromInternalRow(dt, exeSchema.get)
  }

  def cfBytes: Array[Byte] = {
    if (isRowKey) {
      Bytes.toBytes("")
    } else {
      Bytes.toBytes(cf)
    }
  }
  def colBytes: Array[Byte] = {
    if (isRowKey) {
      Bytes.toBytes("key")
    } else {
      Bytes.toBytes(col)
    }
  }

  val dt: DataType = {
    sType.map(DataTypeParserWrapper.parse(_)).getOrElse {
      schema.map { x => SchemaConverters.toSqlType(x).dataType }.get
    }
  }

  var length: Int = {
    if (len == -1) {
      dt match {
        case BinaryType | StringType => -1
        case BooleanType => Bytes.SIZEOF_BOOLEAN
        case ByteType => 1
        case DoubleType => Bytes.SIZEOF_DOUBLE
        case FloatType => Bytes.SIZEOF_FLOAT
        case IntegerType => Bytes.SIZEOF_INT
        case LongType => Bytes.SIZEOF_LONG
        case ShortType => Bytes.SIZEOF_SHORT
        case _ => -1
      }
    } else {
      len
    }
  }

  override def equals(other: Any): Boolean = other match {
    case that: Field =>
      colName == that.colName && cf == that.cf && col == that.col
    case _ => false
  }
}

@InterfaceAudience.Private
case class RowKey(k: String) {
  val keys: Array[String] = k.split(":")
  var fields: Seq[Field] = _
  var varLength = false
  def length: Int = {
    if (varLength) {
      -1
    } else {
      fields.foldLeft(0) { case (x, y) => x + y.length }
    }
  }
}

@InterfaceAudience.Private
case class SchemaMap(map: mutable.HashMap[String, Field]) {
  def toFields: Seq[StructField] = map.map {
    case (name, field) =>
      StructField(name, field.dt)
  }.toSeq

  def fields: Iterable[Field] = map.values

  def getField(name: String): Field = map(name)
}

@InterfaceAudience.Private
case class HBaseTableCatalog(
    namespace: String,
    name: String,
    row: RowKey,
    sMap: SchemaMap,
    @transient params: Map[String, String])
    extends Logging {
  def toDataType: StructType = StructType(sMap.toFields)
  def getField(name: String): Field = sMap.getField(name)
  def getRowKey: Seq[Field] = row.fields
  def getPrimaryKey: String = row.keys(0)
  def getColumnFamilies: Seq[String] = {
    sMap.fields.map(_.cf).filter(_ != HBaseTableCatalog.rowKey).toSeq.distinct
  }

  def get(key: String): Option[String] = params.get(key)

  // Setup the start and length for each dimension of row key at runtime.
  def dynSetupRowKey(rowKey: Array[Byte]): Unit = {
    logDebug(s"length: ${rowKey.length}")
    if (row.varLength) {
      var start = 0
      row.fields.foreach {
        f =>
          logDebug(s"start: $start")
          f.start = start
          f.length = {
            // If the length is not defined
            if (f.length == -1) {
              f.dt match {
                case StringType =>
                  var pos = rowKey.indexOf(HBaseTableCatalog.delimiter, start)
                  if (pos == -1 || pos > rowKey.length) {
                    pos = rowKey.length
                  }
                  pos - start
                // We don't know the length, assume it extend to the end of the rowkey.
                case _ => rowKey.length - start
              }
            } else {
              f.length
            }
          }
          start += f.length
      }
    }
  }

  def initRowKey: Unit = {
    val fieldsByCol = sMap.fields.iterator.filter(_.isRowKey).toVector.groupBy(_.col)
    row.fields = row.keys.iterator.map {
      component =>
        fieldsByCol.get(component) match {
          case Some(Vector(field)) => field
          case None =>
            throw new IllegalArgumentException(
              s"Row-key component '$component' in '$namespace:$name' " +
                "has no matching field with cf='rowkey'")
          case Some(fields) =>
            val names = fields.map(_.colName).sorted.mkString(", ")
            throw new IllegalArgumentException(
              s"Row-key component '$component' in '$namespace:$name' " +
                s"matches multiple row-key fields: $names")
        }
    }.toVector
    // The length is determined at run time if it is string or binary and the length is undefined.
    if (row.fields.filter(_.length == -1).isEmpty) {
      var start = 0
      row.fields.foreach {
        f =>
          f.start = start
          start += f.length
      }
    } else {
      row.varLength = true
    }
  }
  initRowKey
}

/**
 * Directly ported from spark3 compatible module, this is intended for internal use in spark 4.
 * With DataSource V2, the entry point is always a TableProvider — that's the class Spark instantiates
 * when you call .format(...). It's the V2 equivalent of what DefaultSource (a RelationProvider) was in V1.
 *
 * The flow is:
 *  1. .format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider") — Spark instantiates this class
 *  2. HBaseTableProvider reads the "catalog" option and parses it via HBaseTableCatalog(properties) internally
 *  3. It returns an HBaseTable, which returns an HBaseScanBuilder, and so on down the chain
 *
 *  For example, in spark 3, client code looks like:
 *  <code>
 *    val catalog = "..." // The actual json catalog string
 *    ...
 *    val df = spark.read.option(HBaseTableCatalog.tableCatalog, catalog)
 *      .format("org.apache.hadoop.hbase.spark")
 *      .load()
 *    ...
 *  </code>
 *
 *  Whilst in spark 4, client code looks like:
 *  <code>
 *    val catalog = "..." // The actual json catalog string
 *    ...
 *    val df = spark.read.format("org.apache.hadoop.hbase.spark.datasources.HBaseTableProvider")
 *    .option("catalog", catalog)
 *    ...
 *  </code>
 */
@InterfaceAudience.Public
object HBaseTableCatalog {
  val newTable = "newtable"
  val regionStart = "regionStart"
  val defaultRegionStart = "aaaaaaa"
  val regionEnd = "regionEnd"
  val defaultRegionEnd = "zzzzzzz"
  val tableCatalog = "catalog"
  val rowKey = "rowkey"
  val table = "table"
  val nameSpace = "namespace"
  val tableName = "name"
  val columns = "columns"
  val cf = "cf"
  val col = "col"
  val `type` = "type"
  val avro = "avro"
  val delimiter: Byte = 0
  val serdes = "serdes"
  val length = "length"

  /**
   * User provide table schema definition
   * {"tablename":"name", "rowkey":"key1:key2",
   * "columns":{"col1":{"cf":"cf1", "col":"col1", "type":"type1"},
   * "col2":{"cf":"cf2", "col":"col2", "type":"type2"}}}
   * Note that any col in the rowKey, there has to be one corresponding col defined in columns
   */
  def apply(params: Map[String, String]): HBaseTableCatalog = {
    val parameters = convert(params)
    val jString = parameters(tableCatalog)
    implicit val formats: Formats = DefaultFormats
    val map = JsonMethods.parse(jString)
    val tableMeta = map \ table
    val nSpace = (tableMeta \ nameSpace).extractOrElse("default")
    val tName = (tableMeta \ tableName).extract[String]
    val cIter = (map \ columns).extract[Map[String, Map[String, String]]]
    val schemaMap = mutable.HashMap.empty[String, Field]
    cIter.foreach {
      case (name, column) =>
        val sd = {
          column
            .get(serdes)
            .asInstanceOf[Option[String]]
            .map(n => Class.forName(n).getDeclaredConstructor().newInstance().asInstanceOf[SerDes])
        }
        val len = column.get(length).map(_.toInt).getOrElse(-1)
        val sAvro = column.get(avro).map(parameters(_))
        val f = Field(
          name,
          column.getOrElse(cf, rowKey),
          column.get(col).get,
          column.get(`type`),
          sAvro,
          sd,
          len)
        schemaMap.+=((name, f))
    }
    val rKey = RowKey((map \ rowKey).extract[String])
    HBaseTableCatalog(nSpace, tName, rKey, SchemaMap(schemaMap), parameters)
  }

  val TABLE_KEY: String = "hbase.table"
  val SCHEMA_COLUMNS_MAPPING_KEY: String = "hbase.columns.mapping"

  // Directly ported from spark 3 compatible module, which was marking it as deprecated, but since this is
  // used by apply(), had made it private access.
  private def convert(parameters: Map[String, String]): Map[String, String] = {
    val nsTableName = parameters.get(TABLE_KEY).orNull
    // if the hbase.table is not defined, we assume it is json format already.
    if (nsTableName == null) return parameters
    val tableParts = nsTableName.trim.split(':')
    val tableNamespace = if (tableParts.length == 1) {
      "default"
    } else if (tableParts.length == 2) {
      tableParts(0)
    } else {
      throw new IllegalArgumentException(
        "Invalid table name '" + nsTableName +
          "' should be '<namespace>:<name>' or '<name>' ")
    }
    val tblName = tableParts(tableParts.length - 1)
    val schemaMappingString = parameters.getOrElse(SCHEMA_COLUMNS_MAPPING_KEY, "")
    val definitions = generateSchemaMappingMap(schemaMappingString).values().asScala.toVector

    val rowkey = definitions
      .filter(_.columnFamily == rowKey)
      .map(_.columnName)
    val cols = definitions.map {
      x =>
        s""""${x.columnName}":{"cf":"${x.columnFamily}", "col":"${x.qualifier}", "type":"${x.colType}"}""".stripMargin
    }
    val jsonCatalog =
      s"""{
         |"table":{"namespace":"${tableNamespace}", "name":"${tblName}"},
         |"rowkey":"${rowkey.mkString(":")}",
         |"columns":{
         |${cols.mkString(",")}
         |}
         |}
       """.stripMargin
    parameters ++ Map(HBaseTableCatalog.tableCatalog -> jsonCatalog)
  }

  /**
   * Reads the SCHEMA_COLUMNS_MAPPING_KEY and converts it to a map of
   * SchemaQualifierDefinitions with the original sql column name as the key
   *
   * @param schemaMappingString The schema mapping string from the SparkSQL map
   * @return A map of definitions keyed by the SparkSQL column name
   */
  @InterfaceAudience.Private
  def generateSchemaMappingMap(
      schemaMappingString: String): java.util.HashMap[String, SchemaQualifierDefinition] = {
    try {
      val columnDefinitions = schemaMappingString.split(',')
      // The legacy catalog uses declaration order for the row-key fields.
      val resultingMap = new java.util.LinkedHashMap[String, SchemaQualifierDefinition]()
      columnDefinitions.map {
        cd =>
          val parts = cd.trim.split(' ')
          // Make sure we get three parts
          // <ColumnName> <ColumnType> <ColumnFamily:Qualifier>
          if (parts.length == 3) {
            val hbaseDefinitionParts = if (parts(2).charAt(0) == ':') {
              Array[String]("rowkey", parts(0))
            } else {
              parts(2).split(':')
            }
            resultingMap.put(
              parts(0),
              new SchemaQualifierDefinition(
                parts(0),
                parts(1),
                hbaseDefinitionParts(0),
                hbaseDefinitionParts(1)))
          } else {
            throw new IllegalArgumentException(
              "Invalid value for schema mapping '" + cd +
                "' should be '<columnName> <columnType> <columnFamily>:<qualifier>' " +
                "for columns and '<columnName> <columnType> :<qualifier>' for rowKeys")
          }
      }
      resultingMap
    } catch {
      case e: Exception =>
        throw new IllegalArgumentException(
          "Invalid value for " + SCHEMA_COLUMNS_MAPPING_KEY +
            " '" +
            schemaMappingString + "'",
          e)
    }
  }
}

/**
 * Construct to contains column data that spend SparkSQL and HBase
 *
 * @param columnName   SparkSQL column name
 * @param colType      SparkSQL column type
 * @param columnFamily HBase column family
 * @param qualifier    HBase qualifier name
 */
@InterfaceAudience.Private
case class SchemaQualifierDefinition(
    columnName: String,
    colType: String,
    columnFamily: String,
    qualifier: String)
