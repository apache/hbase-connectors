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

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File, ObjectInputStream, ObjectOutputStream}
import java.nio.file.{Files, Path}
import java.util.UUID
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.hbase.{Cell, HBaseConfiguration, HConstants, HRegionLocation, KeyValue, ServerName, TableName}
import org.apache.hadoop.hbase.client.{Admin, Put, RegionInfoBuilder, RegionLocator, Result, ResultScanner, Table, TableDescriptor}
import org.apache.hadoop.hbase.spark.{ConnectionMocker, HBaseConnectionCache, HBaseConnectionKey, HBaseContext, LatestHBaseContextCache}
import org.apache.hadoop.hbase.util.{Bytes, Pair}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow
import org.apache.spark.sql.connector.write.LogicalWriteInfo
import org.apache.spark.sql.types.StructType
import org.apache.spark.sql.util.CaseInsensitiveStringMap
import org.apache.spark.unsafe.types.UTF8String
import org.scalatest.funsuite.AnyFunSuite
import scala.jdk.CollectionConverters._

class HBaseClientConfigurationSuite extends AnyFunSuite {

  private val useContext = HBaseSparkConf.USE_HBASECONTEXT
  private val configLocation = HBaseSparkConf.HBASE_CONFIG_LOCATION
  private val instanceId = HConstants.HBASE_CLIENT_INSTANCE_ID
  private val targetProperties = Seq(instanceId, HConstants.CLIENT_ZOOKEEPER_QUORUM)
  private val marker = "hbase.spark.test.config.marker"
  private val resource = "hbase-client-config-test.xml"
  private val splitKey = Bytes.toBytes("m")
  private val rowKey = Bytes.toBytes("row")
  private val family = Bytes.toBytes("cf")
  private val qualifier = Bytes.toBytes("value")
  private val tableName = TableName.valueOf("default:config_test")
  private val properties = Map(HBaseTableCatalog.tableCatalog -> """{
    |"table":{"namespace":"default","name":"config_test"},
    |"rowkey":"key",
    |"columns":{
    |  "key":{"cf":"rowkey","col":"key","type":"string"},
    |  "value":{"cf":"cf","col":"value","type":"string"}
    |}}""".stripMargin)
  private val catalog = HBaseTableCatalog(properties)
  private val schema = catalog.toDataType
  private val providerTable = new HBaseTable(schema, properties)

  test("use the latest application configuration by default and honor explicit opt-out") {
    withSpark {
      spark =>
        val sc = spark.sparkContext
        val sessionConf = sc.hadoopConfiguration
        sessionConf.set(marker, "session")
        def resolve(options: (String, String)*): String =
          HBaseClientConfiguration.resolve(options.toMap, sc).value.get(marker)

        assert(resolve(useContext -> "true") == "session")
        val contextConf = HBaseConfiguration.create(sessionConf)
        contextConf.set(marker, "context")
        val context = new HBaseContext(sc, contextConf)
        assert(resolve() == "context")
        assert(resolve(useContext -> "false") == "session")
        assert(LatestHBaseContextCache.latest eq context)
        assert(resolve(useContext -> "true") == "context")
    }
  }

  test("explicit XML overrides both the cached context and the session quorum") {
    withSpark {
      spark =>
        val sc = spark.sparkContext
        val quorum = HConstants.ZOOKEEPER_QUORUM
        sc.hadoopConfiguration.set(quorum, "session")
        sc.hadoopConfiguration.set(marker, "session-only")
        val contextConf = HBaseConfiguration.create(sc.hadoopConfiguration)
        contextConf.set(quorum, "context")
        val context = new HBaseContext(sc, contextConf)

        withLocalXml(quorum, "xml") {
          xml =>
            val options = Map(configLocation -> xml.toString)
            for (properties <- Seq(
                options,
                options + (useContext -> "true"),
                options + (useContext -> "false"))) {
              val conf = roundTrip(HBaseClientConfiguration.resolve(properties, sc)).value
              assert(conf.get(quorum) == "xml")
              assert(conf.get(marker) == "session-only")
            }
        }
        assert(sc.hadoopConfiguration.get(quorum) == "session")
        assert(context.config.get(quorum) == "context")
        assert(LatestHBaseContextCache.latest eq context)
    }
  }

  test("reject missing explicit XML on the driver even with a cached context") {
    withSpark {
      spark =>
        val sc = spark.sparkContext
        new HBaseContext(sc, HBaseConfiguration.create(sc.hadoopConfiguration))
        val missingResource = s"${UUID.randomUUID()}.xml"
        val missingFile = new File(System.getProperty("java.io.tmpdir"), missingResource)
        for ((location, missing) <- Seq(
            missingFile.getAbsolutePath -> missingFile.getAbsolutePath,
            missingResource -> missingResource,
            s"$resource, $missingResource" -> missingResource)) {
          val error = intercept[IllegalArgumentException] {
            HBaseClientConfiguration.resolve(Map(configLocation -> location), sc)
          }
          assert(error.getMessage.contains(configLocation))
          assert(error.getMessage.contains(missing))
        }
    }
  }

  test("load a classpath-only XML and local XML in the declared order on the driver") {
    withSpark {
      spark =>
        assert(!new File(resource).exists())
        val sc = spark.sparkContext
        withLocalXml(marker, "local") {
          localXml =>
            def resolve(resources: String): String = {
              val wrapped = HBaseClientConfiguration.resolve(Map(configLocation -> resources), sc)
              roundTrip(wrapped).value.get(marker)
            }

            assert(resolve(resource) == "classpath")
            assert(resolve(s"$resource, $localXml") == "local")
            assert(resolve(s"$localXml,$resource") == "classpath")
            assert(resolve(localXml.toUri.toString) == "local")

            val wrapped =
              HBaseClientConfiguration.resolve(Map(configLocation -> localXml.toString), sc)
            Files.delete(localXml)
            assert(roundTrip(wrapped).value.get(marker) == "local")
        }
    }
  }

  for (property <- targetProperties) {
    test(s"plan regions and read rows using the same application configuration ($property)") {
      withTargets(property) {
        (context, session) =>
          val scan = providerTable
            .newScanBuilder(new CaseInsensitiveStringMap(Map(useContext -> "true").asJava))
            .build()
          val batch = scan.toBatch
          val partitions = batch.planInputPartitions()
          assert(partitions.length == 2)
          assert(partitions.forall(_.preferredLocations().toSeq == Seq("context")))
          val firstRange = partitions.head.asInstanceOf[HBaseInputPartition].scanRanges.head
          assert(firstRange.upper.exists(bound => Bytes.equals(bound.b, splitKey) && !bound.inc))

          changeContext(property, context, session)
          val reader = roundTrip(scan.toBatch.createReaderFactory()).createReader(partitions.last)
          try {
            assert(reader.next())
            assert(reader.get().getUTF8String(schema.fieldIndex("value")).toString == "context")
            assert(!reader.next())
          } finally {
            reader.close()
          }
      }
    }
  }

  for (streaming <- Seq(false, true); property <- targetProperties) {
    val mode = if (streaming) "streaming" else "batch"
    test(s"$mode write creates the table and puts rows using the same configuration ($property)") {
      withTargets(property) {
        (context, session) =>
          val builder = providerTable.newWriteBuilder(new LogicalWriteInfo {
            override def options(): CaseInsensitiveStringMap =
              new CaseInsensitiveStringMap(Map(HBaseTableCatalog.newTable -> "4").asJava)
            override def queryId(): String = "config_test"
            override def schema(): StructType = HBaseClientConfigurationSuite.this.schema
          })
          val writer = if (streaming) {
            val write = builder.buildForStreaming()
            changeContext(property, context, session)
            roundTrip(write.createStreamingWriterFactory(() => 1)).createWriter(0, 0L, 0L)
          } else {
            val write = builder.buildForBatch()
            changeContext(property, context, session)
            roundTrip(write.createBatchWriterFactory(() => 1)).createWriter(0, 0L)
          }
          try {
            val record = new GenericInternalRow(schema.length)
            record.update(schema.fieldIndex("key"), UTF8String.fromString("row"))
            record.update(schema.fieldIndex("value"), UTF8String.fromString(mode))
            writer.write(record)
            writer.commit()
          } finally {
            writer.close()
          }
          assert(context.created == Seq(tableName))
          assert(context.values == Seq(mode))
          assert(session.created.isEmpty)
          assert(session.values.isEmpty)
      }
    }
  }

  private def withLocalXml(key: String, value: String)(test: Path => Unit): Unit = {
    val xml = Files.createTempFile("hbase-client-config-test", ".xml")
    try {
      val conf = new Configuration(false)
      conf.set(key, value)
      val out = Files.newOutputStream(xml)
      try conf.writeXml(out)
      finally out.close()
      test(xml)
    } finally {
      Files.deleteIfExists(xml)
    }
  }

  private def changeContext(property: String, context: Target, session: Target): Unit = {
    LatestHBaseContextCache.latest = null
    context.conf.set(property, session.conf.get(property))
  }

  private def withSpark(test: SparkSession => Unit): Unit = {
    val previous = LatestHBaseContextCache.latest
    val spark = SparkSession
      .builder()
      .master("local[1]")
      .appName(getClass.getSimpleName)
      .config("spark.ui.enabled", "false")
      .getOrCreate()
    LatestHBaseContextCache.latest = null
    try test(spark)
    finally {
      LatestHBaseContextCache.latest = previous
      spark.stop()
      SparkSession.clearActiveSession()
      SparkSession.clearDefaultSession()
    }
  }

  private def withTargets(property: String)(test: (Target, Target) => Unit): Unit = withSpark {
    spark =>
      val sc = spark.sparkContext
      sc.hadoopConfiguration.set(property, UUID.randomUUID().toString)
      val sessionConf = HBaseConfiguration.create(sc.hadoopConfiguration)
      val contextConf = new Configuration(sessionConf)
      contextConf.set(property, UUID.randomUUID().toString)
      new HBaseContext(sc, contextConf)
      val empty = HConstants.EMPTY_BYTE_ARRAY
      val context =
        new Target(contextConf, "context", Array(empty, splitKey), Array(splitKey, empty))
      val session = new Target(sessionConf, "session", Array(empty), Array(empty))
      session.withCachedConnection {
        context.withCachedConnection {
          test(context, session)
        }
      }
  }

  private class Target(
      val conf: Configuration,
      name: String,
      startKeys: Array[Array[Byte]],
      endKeys: Array[Array[Byte]]) {
    val created = scala.collection.mutable.ArrayBuffer.empty[TableName]
    val values = scala.collection.mutable.ArrayBuffer.empty[String]

    private val regionLocator = TableStub.proxy(classOf[RegionLocator]) {
      case ("getStartEndKeys", _) => new Pair(startKeys, endKeys)
      case ("getRegionLocation", _) =>
        new HRegionLocation(
          RegionInfoBuilder.newBuilder(tableName).build(),
          ServerName.valueOf(name, 16020, 1L))
      case ("close", _) => null
    }
    private val admin = TableStub.proxy(classOf[Admin]) {
      case ("tableExists", _) => Boolean.box(false)
      case ("createTable", args) =>
        created += args(0).asInstanceOf[TableDescriptor].getTableName
        null
      case ("close", _) => null
    }
    private val table = TableStub.proxy(classOf[Table]) {
      case ("getScanner", _) =>
        val result =
          Result.create(Array[Cell](new KeyValue(rowKey, family, qualifier, Bytes.toBytes(name))))
        val rows = Iterator.single(result)
        TableStub.proxy(classOf[ResultScanner]) {
          case ("next", null) => if (rows.hasNext) rows.next() else null
          case ("close", _) => null
        }
      case ("put", args) =>
        args(0).asInstanceOf[java.util.List[Put]].asScala.foreach {
          put =>
            assert(Bytes.equals(put.getRow, rowKey))
            val cell = put.get(family, qualifier).get(0)
            values += Bytes.toString(cell.getValueArray, cell.getValueOffset, cell.getValueLength)
        }
        null
      case ("close", _) => null
    }

    def withCachedConnection(test: => Unit): Unit = {
      val key = new HBaseConnectionKey(conf)
      val connection = new ConnectionMocker {
        override def getRegionLocator(name: TableName): RegionLocator = {
          assert(name == tableName)
          regionLocator
        }
        override def getAdmin: Admin = admin
        override def getTable(name: TableName): Table = {
          assert(name == tableName)
          table
        }
      }
      val handle = HBaseConnectionCache.getConnection(key, connection)
      try {
        test
        assert(TableStub.refCount(handle) == 1)
      } finally {
        HBaseConnectionCache.connectionMap.synchronized {
          HBaseConnectionCache.connectionMap.remove(key)
        }
        connection.close()
      }
    }
  }

  private def roundTrip[T](value: T): T = {
    val bytes = new ByteArrayOutputStream()
    val out = new ObjectOutputStream(bytes)
    try out.writeObject(value)
    finally out.close()
    val in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray))
    try in.readObject().asInstanceOf[T]
    finally in.close()
  }
}
