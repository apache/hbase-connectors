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
package org.apache.hadoop.hbase.spark;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.DataInput;
import java.io.DataOutput;
import org.apache.hadoop.hbase.HBaseClassTestRule;
import org.apache.hadoop.hbase.mapreduce.TableSnapshotInputFormat.TableSnapshotRegionSplit;
import org.apache.hadoop.hbase.testclassification.MiscTests;
import org.apache.hadoop.hbase.testclassification.SmallTests;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category({ MiscTests.class, SmallTests.class })
public class TestSnapshotInputSplit {
  @ClassRule
  public static final HBaseClassTestRule TIMEOUT =
    HBaseClassTestRule.forClass(TestSnapshotInputSplit.class);

  @Test
  public void usesPositiveLengthAndPreservesLocality() throws Exception {
    TableSnapshotRegionSplit delegate = mock(TableSnapshotRegionSplit.class);
    when(delegate.getLocations()).thenReturn(new String[] { "host1", "host2" });
    SnapshotInputSplit split = new SnapshotInputSplit(delegate);

    assertEquals(1L, split.getLength());
    assertArrayEquals(new String[] { "host1", "host2" }, split.getLocations());
  }

  @Test
  public void delegatesWritableSerialization() throws Exception {
    TableSnapshotRegionSplit delegate = mock(TableSnapshotRegionSplit.class);
    DataOutput output = mock(DataOutput.class);
    DataInput input = mock(DataInput.class);
    SnapshotInputSplit split = new SnapshotInputSplit(delegate);

    split.write(output);
    split.readFields(input);

    verify(delegate).write(output);
    verify(delegate).readFields(input);
  }
}
