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

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The memory sanitizer's every-byte-back check of a suite, shared by the ScalaTest suites
 * ({@code VarkaMatrixTests}) and the JUnit ones ({@link VarkaSuiteExtension}): Arrow's root
 * allocator must be back at the level it had when the suite started.
 *
 * <p>A suite's last query can leave a task running. When one task of a stage fails, the query
 * returns to the suite at once, and the stage's other tasks are only asked to stop; each frees its
 * buffers when it ends, which under a held-back JIT tier (the nightly tier split) can be after the
 * suite's own teardown. So memory still held at the first reading gets {@link #SETTLE_MILLIS} to
 * come back before the suite is failed. Memory that nothing frees is still there afterwards and
 * fails the suite as before. A suite that gives everything back reads the allocator once.
 */
public final class VarkaArrowLeakCheck {

  /** How long memory still held when a suite ends may take to come back. */
  public static final long SETTLE_MILLIS = TimeUnit.SECONDS.toMillis(60);

  private static final long POLL_MILLIS = 10;

  private VarkaArrowLeakCheck() {
  }

  /**
   * Fails {@code suite} unless {@code allocated} is back at {@code before} within
   * {@code settleMillis}. {@code onHeld} runs once, at the first reading that differs, while the
   * buffers are still there to be looked at. A level below {@code before} fails at once: it means
   * the suite freed what it did not allocate, which waiting cannot undo.
   */
  public static void check(String suite, LongSupplier allocated, long before, Runnable onHeld,
      long settleMillis) {
    long leaked = allocated.getAsLong() - before;
    if (leaked == 0L) {
      return;
    }
    onHeld.run();
    long held = leaked;
    long start = System.nanoTime();
    long waited = 0;
    while (leaked > 0L && waited < settleMillis && !Thread.currentThread().isInterrupted()) {
      try {
        Thread.sleep(POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      leaked = allocated.getAsLong() - before;
      waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
    if (leaked == 0L) {
      // In the run's log, so a release that comes late is seen even though it passes.
      System.err.println(suite + ": " + held + " bytes of Arrow memory were still allocated when"
          + " the suite ended and came back within " + waited + " ms");
      return;
    }
    throw new IllegalStateException(suite + " left " + leaked + " bytes of Arrow memory allocated"
        + " (the memory sanitizer's every-byte-back check): a buffer was not closed");
  }
}
