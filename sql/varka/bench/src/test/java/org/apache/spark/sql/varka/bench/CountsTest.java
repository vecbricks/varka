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

import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.storage.StorageLevel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MathsTest}'s twin for the count surface: its entry parses and runs as the driver's
 * counted filter on the stock release the module compiles against, over a thousand rows of
 * {@code varka_unit}, so a predicate the stock arm lacks, or a table the entry does not match,
 * is found here and not by the first runner dispatch.
 */
public class CountsTest {
  private static SparkSession spark;
  private static final DateSurfaceBenchmark.TableShape UNIT =
      DateSurfaceBenchmark.TableShape.UNIT;

  @BeforeAll
  public static void start() {
    spark = BenchSession.start("CountsTest");
    DateSurfaceBenchmark.buildTable(spark, 1_000L, 2, StorageLevel.MEMORY_ONLY(), UNIT);
  }

  @AfterAll
  public static void stop() {
    // The session is shared across the module's suites through getOrCreate, and the date
    // suites' residency check counts every cached partition in it; the unit table leaves.
    spark.catalog().uncacheTable("varka_unit");
    spark.catalog().dropTempView("varka_unit");
    BenchSession.stop(spark);
  }

  /** The entry runs as the driver's counted filter over a thousand rows on a stock release. */
  @Test
  public void everyEntryRunsAsACountedFilter() {
    for (Surface.Entry e : Counts.ENTRIES) {
      assertEquals(null, e.projection(), e.label());
      String q = DateSurfaceBenchmark.filterQuery(e, UNIT);
      List<Row> rows = spark.sql(q).collectAsList();
      assertEquals(1, rows.size(), q);
      assertEquals(DataTypes.LongType, spark.sql(q).schema().fields()[0].dataType(), q);
      long selected = rows.get(0).getLong(0);
      assertTrue(selected > 0 && selected <= 1_000L, q + " selected " + selected);
      // The predicate selects a point of the unit square with the quarter circle's
      // probability, so four times this share estimates pi. The range checks below would also
      // pass over a degenerate table (a constant, or y = x), whose estimate would not be pi.
      double share = selected / 1_000.0;
      assertTrue(share > 0.70 && share < 0.87,
          q + " selected " + share + " of the rows, not the quarter circle");
      assertEquals(DateSurfaceBenchmark.Fusion.PLAIN,
          DateSurfaceBenchmark.plansVarka(spark, q), q);
      // The driver times the columnar-consumer shape too, and it selects the filter column
      // TableShape.UNIT names; planning it here catches a wrong column before the dispatch.
      String qc = DateSurfaceBenchmark.filterColumnarQuery(e, UNIT);
      assertEquals(DataTypes.DoubleType, spark.sql(qc).schema().fields()[0].dataType(), qc);
      assertTrue(spark.sql(qc).count() <= 1_000L, qc);
      assertEquals(DateSurfaceBenchmark.Fusion.PLAIN,
          DateSurfaceBenchmark.plansVarka(spark, qc), qc);
    }
  }

  /**
   * The shape the estimate assumes: two {@code DOUBLE} columns, no null in either, and every
   * value in {@code [0, 1)} so a point is inside the unit square and not on its far edge.
   */
  @Test
  public void theTableHasTheShapeTheEntryAssumes() {
    Row r = spark.sql("SELECT count(*), count(x), count(y), min(x), max(x), min(y), max(y) "
        + "FROM varka_unit").first();
    assertEquals(1_000L, r.getLong(0));
    assertEquals(1_000L, r.getLong(1), "x has no null");
    assertEquals(1_000L, r.getLong(2), "y has no null");
    assertTrue(r.getDouble(3) >= 0.0 && r.getDouble(3) < 1.0, "x is in [0, 1)");
    assertTrue(r.getDouble(4) >= 0.0 && r.getDouble(4) < 1.0, "x is in [0, 1)");
    assertTrue(r.getDouble(5) >= 0.0 && r.getDouble(5) < 1.0, "y is in [0, 1)");
    assertTrue(r.getDouble(6) >= 0.0 && r.getDouble(6) < 1.0, "y is in [0, 1)");
    assertEquals(DataTypes.DoubleType, spark.table("varka_unit").schema().fields()[0].dataType());
    assertEquals(DataTypes.DoubleType, spark.table("varka_unit").schema().fields()[1].dataType());
    Row finite = spark.sql("SELECT count(*) FROM varka_unit "
        + "WHERE isnan(x) OR isnan(y) OR abs(x) = double('inf') OR abs(y) = double('inf')")
        .first();
    assertEquals(0L, finite.getLong(0));
  }

  @Test
  public void labelsAreUniqueAndNotSharedWithTheOtherSurfaces() {
    long distinct = Counts.ENTRIES.stream().map(Surface.Entry::label).distinct().count();
    assertEquals(Counts.ENTRIES.size(), distinct);
    for (Surface.Entry e : Counts.ENTRIES) {
      assertTrue(Surface.ENTRIES.stream().noneMatch(d -> d.label().equals(e.label())),
          e.label());
      assertTrue(Times.ENTRIES.stream().noneMatch(t -> t.label().equals(e.label())),
          e.label());
      assertTrue(Maths.ENTRIES.stream().noneMatch(m -> m.label().equals(e.label())),
          e.label());
    }
  }

  /** The entry reads the unit table's columns and nothing of the full date table's. */
  @Test
  public void everyEntryIsSatisfiedByTheUnitTableAndRefusedByTheFullOne() {
    for (Surface.Entry e : Counts.ENTRIES) {
      DateSurfaceBenchmark.requireColumns(e, UNIT);
      assertThrows(IllegalArgumentException.class,
          () -> DateSurfaceBenchmark.requireColumns(e, DateSurfaceBenchmark.TableShape.ALL),
          e.label());
    }
  }

  @Test
  public void theUnitShapeBuildsTheColumnsItClaims() {
    List<String> built = List.of(spark.table("varka_unit").schema().fieldNames());
    assertEquals(UNIT.columns(), built);
    assertEquals("varka_unit", UNIT.tableName());
    assertEquals("x", UNIT.filterColumn());
    assertEquals(UNIT, DateSurfaceBenchmark.TableShape.of("unit"));
  }

  @Test
  public void theCountSurfaceIsMeasuredOverTheCacheOnly() throws Exception {
    Path dir = Files.createTempDirectory("counts-test");
    assertThrows(IllegalArgumentException.class, () -> DateSurfaceBenchmark.buildParquetTable(
        spark, 1_000L, 2, UNIT, dir));
    Files.delete(dir);
  }
}
