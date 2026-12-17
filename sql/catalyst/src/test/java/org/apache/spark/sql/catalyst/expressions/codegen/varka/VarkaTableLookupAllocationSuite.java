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
package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTableLookupSuite.masked;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTableLookupSuite.options;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTableLookupSuite.rows;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTableLookupSuite.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.util.List;

import jdk.incubator.vector.DoubleVector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TableLookup;

/**
 * The gathering {@code TableLookup} allocates nothing a batch once warmed (VARKA-772): its index
 * spill is the thread's own {@code int[]}.
 *
 * <p>"Warmed" means C2 has compiled every method a batch runs, which is a matter of time and not
 * of batch count: the kernel's dense loop, its epilogue and its {@code run} are compiled one after
 * the other off the batch's thread, and on a runner of four cores a loop of a fixed number of
 * batches can end while the epilogue still runs as C1 code, which boxes 80 bytes a batch (the
 * failure CI showed, reproduced locally at four processors with {@code -XX:+PrintCompilation}:
 * the last round ended before the compile of {@code epilogueDense0} and {@code run} did). So the
 * test drives batches in rounds until a round of 2000 reads zero, up to {@link #WARM_NANOS};
 * the bound on the last round is zero and strict. A class of its own, so in a JVM of its own:
 * the other table-lookup tests run the kernels at 2, 4 and 8 lanes and the compiles of this one
 * should see this kernel's profile alone.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTableLookupAllocationSuite {

  /** How long a form may take to reach C2 code before its zero reading is required. */
  private static final long WARM_NANOS = 30_000_000_000L;

  @Test
  @Tag(VarkaSuite.C2_CODE)
  @DisplayName("a warmed gathering kernel allocates nothing a batch: its index spill is the "
      + "thread's own array")
  void warmedGatherAllocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    // The gather boxes at 128 bits (VARKA-772.md section 9), and AUTO loads per lane there.
    assumeTrue(DoubleVector.SPECIES_PREFERRED.length() >= VarkaTableLookup.GATHER_MIN_LANES,
        "the gather is not the form at this width");
    var root = TableLookup.of(masked(15), table(16));
    long[] values = rows(16, 1024, 3L);
    for (TableLookupForm form : new TableLookupForm[] {TableLookupForm.GATHER,
        TableLookupForm.AUTO}) {
      var options = options(form, 0);
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(root), 1, 0, options));
      try (Arena arena = Arena.ofConfined()) {
        var in = VarkaEmitterFixtures.makeLongInput(arena, values.length, i -> false,
            i -> values[i], false);
        var out = VarkaEmitterFixtures.makeLongOutput(arena, values.length);
        var kernel = loaded.kernel();
        long[] data = {in.data().address()};
        long[] validity = {in.validityAddress(values.length)};
        int[] nulls = {in.nullCount()};
        long[] outData = {out.data().address()};
        long[] outValidity = {out.validity().address()};
        int[] none = new int[0];
        long[] lits = new long[0];
        long scratch = VarkaEmitterTestSupport.scratch(kernel, values.length);
        long allocated;
        long deadline = System.nanoTime() + WARM_NANOS;
        do {
          for (int b = 0; b < 20000; b++) {
            kernel.run(data, validity, nulls, outData, outValidity, none, lits, values.length,
                scratch);
          }
          long before = VarkaAllocationSampler.allocatedBytes();
          for (int b = 0; b < 2000; b++) {
            kernel.run(data, validity, nulls, outData, outValidity, none, lits, values.length,
                scratch);
          }
          allocated = VarkaAllocationSampler.allocatedBytes() - before;
        } while (allocated != 0 && System.nanoTime() < deadline);
        assertEquals(0, allocated, form + ": bytes over 2000 warmed batches");
      } finally {
        loaded.loader().release();
      }
    }
  }
}
