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
package org.apache.spark.sql;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import jdk.incubator.vector.DoubleVector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link VarkaTableLookupBenchmark} times, checked in every build at a small scale: each of
 * its kernels (2, 3, 4 and 20 lookups a lane) in both forms, at every lane count the host runs,
 * over both of its input classes, against the Java table read, bit for bit; and a planted wrong
 * table the same comparison must catch. The benchmark makes the check before it times; this
 * fails a pull request rather than a runner dispatch.
 *
 * <p>Its kernels are emitted from the matrix base ({@code VarkaMatrixRuns.BASE}), so the option
 * matrix reruns them under each configuration, with two options put back ({@code base()}): the
 * benchmark emits directly, past the compiler's decline, and these two make the emit refuse its
 * kernels by design. In its own JVM, as the table-lookup emitter suite is.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTableLookupBenchmarkSuite {

  /** Rows enough for several vectors at the widest lane count and a partial last chunk. */
  private static final int ROWS = VarkaTableLookupBenchmark.CHUNK + 357;

  /**
   * The matrix's configuration with what the benchmark's kernels need put back. {@code
   * methodByteBudget} 0 caps a kernel at {@code MAX_FUSED_NODES} distinct ops, and the 20-lookup
   * kernel is over it; the compiler declines such a kernel before it emits, but this emits
   * directly. {@code validityByWidth} off bakes no lane count, and the per-lane form, unrolled
   * over the lanes, refuses to emit without one. A query reaches neither: it is declined.
   */
  private static VarkaEmitOptions base() {
    return VarkaMatrixRuns.BASE
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withValidityByWidth(VarkaEmitOptions.DEFAULTS.validityByWidth());
  }

  /** The lane counts of 64-bit species this host has: 2, 4 and 8 up to its widest vector. */
  private static List<Integer> lanes() {
    var out = new ArrayList<Integer>();
    for (int l = 2; l <= DoubleVector.SPECIES_MAX.length(); l *= 2) {
      out.add(l);
    }
    return out;
  }

  /** Rows that differ from {@code reference}'s table read, for {@code shape}'s kernel. */
  private static int differing(VarkaTableLookupBenchmark.Shape shape,
      VarkaTableLookupBenchmark.Shape reference, TableLookupForm form, int lanes,
      VarkaTableLookupBenchmark.Inputs in, String name) {
    var loader = new VarkaGeneratedClassLoader(
        VarkaTableLookupBenchmarkSuite.class.getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var in64 = arena.allocate(ROWS * 8L, 64);
      var out = arena.allocate(ROWS * 8L, 64);
      var validity = arena.allocate(ROWS / 8 + 8, 64);
      for (int i = 0; i < ROWS; i++) {
        in64.set(ValueLayout.JAVA_LONG, i * 8L, in.words()[i]);
      }
      byte[] bytes = VarkaTableLookupBenchmark.emit(name, shape, VarkaTableLookupBenchmark
          .options(base(), form, lanes));
      var drive = new VarkaTableLookupBenchmark.Drive(
          VarkaBenchmarkBase.defineKernel(loader, name, bytes), in64, out, validity, ROWS);
      // The option is a request: the class must hold the lowering that was asked for.
      assertEquals(form == TableLookupForm.GATHER,
          new String(bytes, StandardCharsets.ISO_8859_1).contains("fromArray"),
          name + " lowered to the other form");
      assertEquals(0, drive.drive(), name + " declined a batch");
      return VarkaTableLookupBenchmark.differing(reference, in.words(), out);
    } finally {
      loader.release();
    }
  }

  @Test
  @DisplayName("every kernel of the benchmark gives the Java table read in both forms, at every "
      + "lane count, over both input classes")
  void kernelsAgreeWithTheTableRead() {
    var classes = VarkaTableLookupBenchmark.inputs(ROWS);
    int k = 0;
    for (int n : VarkaTableLookupBenchmark.LOOKUP_COUNTS) {
      var shape = VarkaTableLookupBenchmark.shape(n);
      for (int lanes : lanes()) {
        for (var form : List.of(TableLookupForm.GATHER, TableLookupForm.LANES)) {
          for (var in : classes) {
            String name = "org.apache.spark.sql.varka.execution.VarkaTableLookupCheck" + k++;
            assertEquals(0, differing(shape, shape, form, lanes, in, name),
                n + " lookups, " + form + ", " + lanes + " lanes, " + in.label());
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a kernel over a table with one entry changed is caught by the same comparison")
  void plantedWrongTableIsCaught() {
    var shape = VarkaTableLookupBenchmark.shape(2);
    double[][] tables = {shape.tables()[0].clone(), shape.tables()[1].clone()};
    // Every index of the 64-entry table is read by the uniform class over 4k rows.
    tables[0][5] += 1.0;
    var wrong = new VarkaTableLookupBenchmark.Shape(2, shape.root(), tables, shape.shifts());
    var in = VarkaTableLookupBenchmark.inputs(ROWS).get(0);
    int differ = differing(shape, wrong, TableLookupForm.GATHER, lanes().get(0), in,
        "org.apache.spark.sql.varka.execution.VarkaTableLookupPlanted");
    assertTrue(differ > 0, "the comparison missed a changed table entry");
  }
}
