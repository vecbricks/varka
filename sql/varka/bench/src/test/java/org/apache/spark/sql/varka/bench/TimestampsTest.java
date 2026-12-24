/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.varka.bench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.storage.StorageLevel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MathsTest}'s twin for the timestamp surface: every entry parses and runs on the stock
 * release the module compiles against, over a thousand rows of {@code varka_timestamps}, so a
 * function the stock arm lacks, or a table the entries do not match, is found here and not by
 * the first runner dispatch.
 */
public class TimestampsTest {
  private static SparkSession spark;
  private static final DateSurfaceBenchmark.TableShape TIMESTAMPS =
      DateSurfaceBenchmark.TableShape.TIMESTAMPS;

  @BeforeAll
  public static void start() {
    spark = BenchSession.start("TimestampsTest");
    DateSurfaceBenchmark.buildTable(spark, 1_000L, 2, StorageLevel.MEMORY_ONLY(), TIMESTAMPS);
  }

  @AfterAll
  public static void stop() {
    // The session is shared across the module's suites through getOrCreate, so the table
    // leaves, and so does the zone, whether or not the table could be dropped.
    try {
      spark.catalog().uncacheTable("varka_timestamps");
      spark.catalog().dropTempView("varka_timestamps");
    } finally {
      spark.conf().unset("spark.sql.session.timeZone");
      BenchSession.stop(spark);
    }
  }

  @Test
  public void everyEntryRunsOnTheStockRelease() {
    for (Surface.Entry e : Timestamps.ENTRIES) {
      if (e.filter() == null) {
        String q = DateSurfaceBenchmark.projectionQuery(e, TIMESTAMPS);
        Dataset<Row> df = spark.sql(q);
        assertEquals(1, df.schema().fields().length, q);
        assertEquals(1_000L, df.count(), q);
        assertPlain(q);
      } else {
        for (String q : List.of(DateSurfaceBenchmark.filterColumnarQuery(e, TIMESTAMPS),
            DateSurfaceBenchmark.filterQuery(e, TIMESTAMPS))) {
          assertTrue(spark.sql(q).collectAsList().size() > 0, q);
          assertPlain(q);
        }
      }
    }
  }

  private static void assertPlain(String q) {
    assertEquals(DateSurfaceBenchmark.Fusion.PLAIN, DateSurfaceBenchmark.plansVarka(spark, q), q);
  }

  /** A year in one zone with both of its offsets, and the two null patterns apart. */
  @Test
  public void theTableHasTheShapeTheEntriesAssume() {
    Row r = spark.sql("SELECT count(*), count(ts), count(ts2), min(unix_micros(ts)), "
        + "max(unix_micros(ts)), count(CASE WHEN ts IS NULL AND ts2 IS NULL THEN 1 END), "
        + "count(DISTINCT unix_micros(from_utc_timestamp(ts, 'America/Los_Angeles')) "
        + "- unix_micros(ts)) FROM varka_timestamps").first();
    assertEquals(1_000L, r.getLong(0));
    assertEquals(967L, r.getLong(1), "every 31st ts is null: ids 0, 31, ..., 992");
    assertEquals(968L, r.getLong(2), "every 31st ts2 is null: ids 15, 46, ..., 976");
    assertTrue(r.getLong(3) >= 1_704_067_200_000_000L, "ts starts in 2024");
    assertTrue(r.getLong(4) < 1_735_603_200_000_000L, "ts ends 365 days later");
    assertEquals(0L, r.getLong(5), "no row has both columns null");
    assertEquals(2L, r.getLong(6), "the year holds both of the zone's offsets");
    assertEquals("America/Los_Angeles", spark.conf().get("spark.sql.session.timeZone"));
  }

  /** An entry held to a kernel before there is one would fail the Varka arm. */
  @Test
  public void noEntryIsHeldToAKernelYet() {
    assertEquals(16, Timestamps.ENTRIES.size());
    for (Surface.Entry e : Timestamps.ENTRIES) {
      assertFalse(e.expectFused(), e.label());
    }
  }

  @Test
  public void labelsAreUniqueAndNotSharedWithTheOtherSurfaces() {
    long distinct = Timestamps.ENTRIES.stream().map(Surface.Entry::label).distinct().count();
    assertEquals(Timestamps.ENTRIES.size(), distinct);
    for (Surface.Entry e : Timestamps.ENTRIES) {
      for (List<Surface.Entry> others : List.of(
          Surface.ENTRIES, Times.ENTRIES, Maths.ENTRIES, Counts.ENTRIES)) {
        assertTrue(others.stream().noneMatch(o -> o.label().equals(e.label())), e.label());
      }
    }
  }

  /** The entries read the timestamps table's columns and nothing of the date table's. */
  @Test
  public void everyEntryIsSatisfiedByTheTimestampsTableAndRefusedByTheDateOne() {
    for (Surface.Entry e : Timestamps.ENTRIES) {
      DateSurfaceBenchmark.requireColumns(e, TIMESTAMPS);
      assertThrows(IllegalArgumentException.class,
          () -> DateSurfaceBenchmark.requireColumns(e, DateSurfaceBenchmark.TableShape.ALL),
          e.label());
    }
  }

  @Test
  public void theTimestampsShapeBuildsTheColumnsItClaims() {
    List<String> built = List.of(spark.table("varka_timestamps").schema().fieldNames());
    assertEquals(TIMESTAMPS.columns(), built);
    assertEquals("varka_timestamps", TIMESTAMPS.tableName());
    assertEquals("ts", TIMESTAMPS.filterColumn());
    assertEquals(TIMESTAMPS, DateSurfaceBenchmark.TableShape.of("timestamps"));
  }

  @Test
  public void theTimestampSurfaceIsMeasuredOverTheCacheOnly() throws Exception {
    Path dir = Files.createTempDirectory("timestamps-test");
    assertThrows(IllegalArgumentException.class, () -> DateSurfaceBenchmark.buildParquetTable(
        spark, 1_000L, 2, TIMESTAMPS, dir));
    Files.delete(dir);
  }
}
