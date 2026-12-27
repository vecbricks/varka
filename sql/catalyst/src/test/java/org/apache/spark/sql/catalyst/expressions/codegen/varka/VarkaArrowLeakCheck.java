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
 * suite's own teardown. So a suite that still holds memory waits for the level to be back
 * <em>and</em> for no executor task to be running. The level alone is not enough: a task reading
 * cached batches frees one before it reads the next, so it passes through the starting level
 * while it still runs.
 *
 * <p>All suites of a JVM wait out of one {@link Budget}, and the first wait that runs out empties
 * it, so that a leak in every suite costs a run one wait and not one per suite. Memory that
 * nothing frees fails its suite as before. A suite that gives everything back reads the allocator
 * once and waits for nothing.
 */
public final class VarkaArrowLeakCheck {

  /** The time that suites may spend waiting for late releases, between them. */
  public static final class Budget {
    private long left;

    public Budget(long millis) {
      left = TimeUnit.MILLISECONDS.toNanos(millis);
    }

    synchronized long left() {
      return left;
    }

    synchronized void spend(long nanos) {
      left = Math.max(0, left - nanos);
    }
  }

  /** The one budget of this JVM's suites, ScalaTest and JUnit alike. */
  public static final Budget JVM_BUDGET = new Budget(TimeUnit.SECONDS.toMillis(90));

  private static final long POLL_MILLIS = 10;

  // An executor's thread carries this name while it runs a task, completion listeners included,
  // and another once it is done (Executor.TaskRunner).
  private static final String RUNNING_TASK = "Executor task launch worker for ";

  private VarkaArrowLeakCheck() {
  }

  private static boolean taskRunning() {
    return Thread.getAllStackTraces().keySet().stream()
        .anyMatch(t -> t.getName().startsWith(RUNNING_TASK));
  }

  /**
   * Fails {@code suite} unless {@code allocated} is back at {@code before}, waiting for that out
   * of {@code budget}. {@code onHeld} runs once, at the first reading that differs, while the
   * buffers are still there to be looked at. A level below {@code before} fails: it means the
   * suite freed what it did not allocate, which waiting cannot undo.
   */
  public static void check(String suite, LongSupplier allocated, long before, Runnable onHeld,
      Budget budget) {
    long leaked = allocated.getAsLong() - before;
    if (leaked == 0L) {
      return;
    }
    onHeld.run();
    long held = leaked;
    long allowed = budget.left();
    long start = System.nanoTime();
    boolean settled = false;
    while (leaked >= 0L && !settled && System.nanoTime() - start < allowed
        && !Thread.currentThread().isInterrupted()) {
      try {
        Thread.sleep(POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      // The tasks first: once none runs, the reading after it cannot move.
      boolean idle = !taskRunning();
      leaked = allocated.getAsLong() - before;
      settled = idle && leaked == 0L;
    }
    long waited = System.nanoTime() - start;
    // A wait that ran out empties the budget; one that ended otherwise takes what it used.
    budget.spend(!settled && waited >= allowed ? allowed : waited);
    if (leaked == 0L) {
      // In the run's log, so a release that comes late is seen even though it passes.
      System.err.println(suite + ": " + held + " bytes of Arrow memory were still allocated when"
          + " the suite ended and came back within " + TimeUnit.NANOSECONDS.toMillis(waited)
          + " ms" + (settled ? "" : ", with a task still running"));
      return;
    }
    throw new IllegalStateException(suite + " left " + leaked + " bytes of Arrow memory allocated"
        + " (the memory sanitizer's every-byte-back check): a buffer was not closed");
  }
}
