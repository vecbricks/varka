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

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import jdk.incubator.vector.DoubleVector;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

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
    // The engine runs this before its first vector code, so that the JDK's shared Vector API
    // templates are profiled as the many-operator methods they are. A test that loads kernels
    // through the fixtures does not pass through the engine's entry points: without it the
    // first kernels' operators shape the templates' profiles, and a later kernel's compile can
    // keep a virtual call that leaves a vector's box on the heap (80 bytes a batch at eight
    // double lanes on the 4-core Intel runners).
    VarkaVectorTemplateWarmup.beforeVectorCode();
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
        String sites = allocated == 0 ? "" : ", allocated from " + allocationSites(() -> {
          for (int b = 0; b < 2000; b++) {
            kernel.run(data, validity, nulls, outData, outValidity, none, lits, values.length,
                scratch);
          }
        }) + " on " + hostFacts();
        assertEquals(0, allocated, form + ": bytes over 2000 warmed batches" + sites);
      } finally {
        loaded.loader().release();
      }
    }
  }

  /** The vector facts of the JVM, for a failure's message: the width the gather ran at. */
  private static String hostFacts() {
    return "preferred double lanes " + DoubleVector.SPECIES_PREFERRED.length()
        + ", max vector bytes " + DoubleVector.SPECIES_MAX.vectorByteSize()
        + ", cpus " + Runtime.getRuntime().availableProcessors();
  }

  /**
   * Where {@code batches} allocates, for a failure's message only: the top frames and classes
   * of JFR's allocation samples on this thread, heaviest first. It decides nothing, so a JVM
   * that cannot record says so and the assertion stands.
   */
  private static String allocationSites(Runnable batches) {
    Path file = null;
    try (Recording recording = new Recording()) {
      recording.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "5000/s");
      recording.start();
      batches.run();
      recording.stop();
      file = Files.createTempFile("varka-alloc", ".jfr");
      recording.dump(file);
      String me = Thread.currentThread().getName();
      Map<String, Long> bytes = new HashMap<>();
      for (RecordedEvent e : RecordingFile.readAllEvents(file)) {
        if (e.getThread() == null || !me.equals(e.getThread().getJavaName())
            || e.getStackTrace() == null) {
          continue;
        }
        var site = new StringBuilder(e.getClass("objectClass").getName());
        var frames = e.getStackTrace().getFrames();
        for (int i = 0; i < Math.min(5, frames.size()); i++) {
          var m = frames.get(i).getMethod();
          site.append(" < ").append(m.getType().getName()).append('.').append(m.getName())
              .append(':').append(frames.get(i).getLineNumber());
        }
        bytes.merge(site.toString(), e.getLong("weight"), Long::sum);
      }
      return bytes.entrySet().stream()
          .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(4)
          .map(en -> en.getValue() + " B sampled: " + en.getKey())
          .collect(Collectors.joining("; ", "[", "]"));
    } catch (Exception | LinkageError e) {
      return "[no allocation sites: " + e + "]";
    } finally {
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (IOException ignored) {
          // A leftover temporary file does not matter to a failure message.
        }
      }
    }
  }
}
