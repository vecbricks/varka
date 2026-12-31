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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import jdk.incubator.vector.IntVector;

import org.apache.spark.TaskContext;

/**
 * The scratch a kernel with a materialized calendar prefix takes when its caller passes none:
 * the seven-argument {@code run} of such a kernel asks here for a buffer of its rows and calls
 * its own eight-argument form with it (VARKA-198).
 *
 * <p>One buffer per thread, from the global arena, regrown to at least twice its size when a
 * longer call comes, so the replaced buffers' sum stays under the largest; never freed, which
 * is what makes it a fallback and not the contract. The callers that run kernels for a living
 * - the evaluator, from the task's Arrow allocator, and the warm-up, from its own arena - pass
 * their own scratch and never come here; the suites, the probes and the tools that drive a
 * kernel as a function of its arguments do, and are right to, since a buffer per test would be
 * the same allocation written forty times.
 *
 * <p>It also holds the thread's {@code int[]} for a gathering table lookup's index vector.
 *
 * <p><b>Not inside a Spark task</b> (VARKA-253). A task runs kernels for a living, so a caller
 * there owes the kernel its scratch, from the task's allocator; a task thread from an executor's
 * pool would otherwise keep the largest buffer it ever asked for, unseen, for the JVM's life.
 * {@link #forRows} refuses on a thread with a {@link TaskContext}, so a production path that took
 * the forms without the address fails on its first batch - in the end-to-end suites too, which
 * run their kernels in tasks - instead of inheriting the buffer. The suites, the probes and the
 * tools call kernels on threads of their own and are served as before.
 */
public final class VarkaScratch {

  private static final ThreadLocal<MemorySegment> BUFFER = new ThreadLocal<>();

  /**
   * The ints of the thread's spill: the widest int vector a kernel can bake, 16 lanes at 512 bits
   * (a {@code lanesOverride} may bake a width the host does not run), or the host's widest.
   */
  private static final int BAKED_SPILL_INTS = 16;

  // Sized inside the initialiser, so a thread that only asks for scratch rows never loads the
  // Vector API.
  private static final ThreadLocal<int[]> SPILL = ThreadLocal.withInitial(
      () -> new int[Math.max(BAKED_SPILL_INTS, IntVector.SPECIES_MAX.length())]);

  /**
   * The address of this thread's buffer, of at least {@code bytesPerRow * rows} bytes.
   *
   * @throws IllegalStateException on a thread running a Spark task, whose caller must pass its
   *         own scratch through the forms of {@code run} that take an address
   */
  public static long forRows(int bytesPerRow, int rows) {
    if (TaskContext.get() != null) {
      throw VarkaErrors.illegalState("a kernel with " + bytesPerRow + " bytes of scratch per "
          + "row was run inside a Spark task without a scratch address; a task passes its own, "
          + "through the forms of run that take one (VarkaFusedKernel, VARKA-253)");
    }
    long needed = (long) bytesPerRow * Math.max(rows, 1);
    MemorySegment buffer = BUFFER.get();
    if (buffer == null || buffer.byteSize() < needed) {
      long size = Math.max(needed, buffer == null ? 1L << 16 : 2 * buffer.byteSize());
      buffer = Arena.global().allocate(size, 64);
      BUFFER.set(buffer);
    }
    return buffer.address();
  }

  /**
   * This thread's {@code int[]} for the index vector of a gathering {@code TableLookup}, or of a
   * time zone node that reads a table ({@code VarkaZoneLowering.emitToLocalTable}):
   * made once per thread and reused by every kernel body, so a warmed batch allocates nothing.
   * Unlike the scratch above it is a few hundred bytes, so a task's thread may hold it.
   *
   * <p>The array is valid only from a body's {@code intoArray} to the last {@code fromArray} that
   * reads by it, the second one for a time zone node: nothing else may spill in between, and the
   * body does not clear it.
   */
  public static int[] lookupSpill() {
    return SPILL.get();
  }

  private VarkaScratch() {}
}
