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


package org.apache.spark.sql.execution.varka;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import scala.util.control.NonFatal;

import org.apache.arrow.memory.BufferAllocator;

import org.apache.spark.TaskContext;
import org.apache.spark.util.TaskCompletionListener;
import org.apache.spark.internal.SparkLogger;
import org.apache.spark.internal.SparkLoggerFactory;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * A Varka evaluator's task-lifetime memory: the one Arrow child allocator for the task, the
 * batches handed out and not released yet, and the one task-completion listener that closes what
 * is still open, runs the evaluator's registered cleanups, and closes the allocator.
 *
 * <p>One allocator for the whole task, created on first use: allocating one per batch - and
 * registering a listener per batch to close it - would hold every result batch off-heap until
 * the task ended, which is exactly what the streaming iterator model exists to avoid. Each open
 * batch maps to the vectors the evaluator owns in it, never the forwarded input vectors; a batch
 * is normally released by the caller as soon as it is done with it, and the map is the safety
 * net for a task that stops early (a LIMIT, a failure). Called from one thread at a time, which
 * need not be the task's; the end of the task, on the task's thread, takes turns with it by a lock.
 */
public final class VarkaBatchLedger {

  private static final SparkLogger LOG = SparkLoggerFactory.getLogger(VarkaBatchLedger.class);

  /** The owned vectors of a batch that owns none: a forwarded batch. */
  public static final ColumnVector[] NO_VECTORS = new ColumnVector[0];

  private final Map<ColumnarBatch, ColumnVector[]> openBatches = new HashMap<>();
  private final List<Runnable> cleanups = new ArrayList<>();
  private BufferAllocator allocator;
  private boolean cleanupRegistered;
  private final WorkLock lock = new WorkLock();
  private boolean endRegistered;
  private boolean ended;
  /** How many {@link #enter} calls are not yet matched by {@link #exit}; under the lock. */
  private int working;
  /** Set as the end of the task starts to wait: it waits for the work in hand and no more. */
  private volatile boolean ending;

  /** As long as {@code TaskContextImpl} waits before it warns of a listener. */
  private static volatile long waitWarnMs = 10_000L;

  /** Held by the work on the task's memory, and by what frees it. */
  private static final class WorkLock extends ReentrantLock {
    private static final long serialVersionUID = 1L;

    Thread owner() {
      return getOwner();
    }
  }

  /**
   * Adds a cleanup the task-completion listener runs after closing the open batches and before
   * closing the allocator, each guarded on its own: the evaluator's scratch release, a subclass's
   * hook. Registered when the evaluator is built, not per batch.
   */
  public void onTaskCompletion(Runnable cleanup) {
    cleanups.add(cleanup);
  }

  /**
   * Starts work that uses the task's memory: the end of the task then waits for {@link #exit}
   * before it frees that memory. Returns false, with nothing to exit, once the task has ended. A
   * script's or a pipe's writer thread reads a task's rows and the task does not wait for it
   * ({@code TaskInputThreads}), so an operator that such a thread may run does its work in here.
   * The work must not wait for the task's own thread, nor pull the operator's input, which may
   * block.
   *
   * <p>The end waits before any completion listener runs, so the input's memory is safe too, even
   * where the input adds its listener later than this ledger does, and so is the memory of the
   * Varka operators below, whose own ledgers free theirs in completion listeners.
   */
  public boolean enter() {
    // A harness may read rows outside a task.
    TaskContext context = TaskContext.get();
    if (context != null) {
      ensureCleanup();
      if (!endRegistered) {
        TaskCompletionListener listener = ending -> end();
        context.addTaskPreCompletionListener(listener);
        endRegistered = true;
      }
    }
    boolean open = false;
    lock.lock();
    try {
      open = !hasEnded();
      if (open) {
        working++;
      }
    } finally {
      if (!open) {
        lock.unlock();
      }
    }
    return open;
  }

  /** Ends the work a successful {@link #enter} started. */
  public void exit() {
    working--;
    lock.unlock();
  }

  /** Runs {@code body} between {@link #enter} and {@link #exit}. Returns whether it ran. */
  public boolean whileOpen(Runnable body) {
    if (!enter()) {
      return false;
    }
    try {
      body.run();
    } finally {
      exit();
    }
    return true;
  }

  /**
   * Whether the task has ended, or waits for this lock to end, and with it every new use of its
   * memory. Never so between {@link #enter} and {@link #exit}.
   */
  public boolean hasEnded() {
    // A listener added once the task has completed may run late or never, so the task is asked as
    // well. If it has not completed, the listener that enter() added is in place and waits.
    TaskContext context = TaskContext.get();
    lock.lock();
    try {
      return working == 0 && (ending || ended || (context != null && context.isCompleted()));
    } finally {
      lock.unlock();
    }
  }

  private void end() {
    // The lock is not fair: a reader that goes from batch to batch could take it again and again.
    ending = true;
    lockAtTaskEnd();
    try {
      ended = true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Takes the lock however long the work in progress runs, since memory freed under it can crash
   * the JVM: an interrupt, a kill's too, is kept for later. Each interval it still waits is logged,
   * the first time with the stack of the thread it waits for.
   */
  private void lockAtTaskEnd() {
    long start = System.nanoTime();
    boolean interrupted = false;
    boolean warned = false;
    try {
      while (true) {
        try {
          if (lock.tryLock(waitWarnMs, TimeUnit.MILLISECONDS)) {
            return;
          }
          warnStillWaiting(System.nanoTime() - start, !warned);
          warned = true;
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void warnStillWaiting(long waitedNanos, boolean withStack) {
    try {
      Thread worker = lock.owner();
      if (worker == null) {
        return;
      }
      var message = new StringBuilder("The end of the task has waited ")
          .append(TimeUnit.NANOSECONDS.toMillis(waitedNanos))
          .append(" ms for thread ").append(worker.getName())
          .append(", which runs a Varka operator over the task's memory.");
      if (withStack) {
        for (StackTraceElement frame : worker.getStackTrace()) {
          message.append("\n  at ").append(frame);
        }
      }
      LOG.warn(message.toString());
    } catch (Throwable e) {
      // Whatever it is, an OutOfMemoryError too: the wait matters more than its message, since
      // leaving it would free the memory under the work.
    }
  }

  /** Sets how long the end of a task waits before each warning; returns what it was. */
  public static long setWaitWarnMsForTesting(long millis) {
    long before = waitWarnMs;
    waitWarnMs = millis;
    return before;
  }

  /** Returns the task's Arrow child allocator, creating it on first use. */
  public BufferAllocator allocator() {
    ensureCleanup();
    if (allocator == null) {
      allocator = ArrowUtils.rootAllocator().newChildAllocator("varka-kernels", 0, Long.MAX_VALUE);
    }
    return allocator;
  }

  /**
   * Registers the single task-completion listener. The flag records a registration that
   * happened, so it is set after the call and not before it: setting it first meant a throw from
   * {@code addTaskCompletionListener} - outside a task {@code TaskContext.get()} is null - left
   * the evaluator believing it had a listener, and the next {@link #allocator} would then create a
   * child allocator that nothing ever closes. Not reachable from a query, where every evaluator is
   * built inside a {@code PartitionEvaluator}, but reachable from a harness that drives one
   * directly.
   */
  public void ensureCleanup() {
    if (!cleanupRegistered) {
      TaskCompletionListener listener = context -> completeTask();
      TaskContext.get().addTaskCompletionListener(listener);
      cleanupRegistered = true;
    }
  }

  /**
   * Every stage here frees task-lifetime Arrow memory, and each is guarded separately so that one
   * failure cannot skip the others: a throw must not skip the allocator close below, or the child
   * allocator's accounting leaks against the shared root for the JVM's lifetime and the task's
   * real error is masked (VARKA-21 review, second pass). One try around the whole prologue would
   * satisfy the letter of that and not its point: a throwing batch close would still cost the
   * scratch release and the hook.
   */
  private void completeTask() {
    lock.lock();
    try {
      ended = true;
      freeAll();
    } finally {
      lock.unlock();
    }
  }

  private void freeAll() {
    // A snapshot, closed and then cleared: a close that re-entered the ledger would otherwise
    // modify the map under the iteration and skip the cleanups and the allocator close below.
    for (ColumnVector[] owned : new ArrayList<>(openBatches.values())) {
      closeAll(owned, "a Varka batch left open at task completion");
    }
    openBatches.clear();
    for (Runnable cleanup : cleanups) {
      try {
        cleanup.run();
      } catch (Throwable e) {
        rethrowIfFatal(e);
        LOG.warn("Varka task-cleanup hook failed.", e);
      }
    }
    if (allocator != null) {
      allocator.close();
      allocator = null;
    }
  }

  /**
   * Takes ownership of a batch the caller built itself - a fallback batch, every column the
   * caller's own - so that the task-completion listener closes it if the task stops before the
   * caller releases it.
   */
  public ColumnarBatch track(ColumnarBatch batch) {
    var owned = new ColumnVector[batch.numCols()];
    for (int c = 0; c < owned.length; c++) {
      owned[c] = batch.column(c);
    }
    trackOwned(batch, owned);
    return batch;
  }

  /**
   * The output batch for a projection that only forwards columns of its input: the input's own
   * vectors, selected and reordered by {@code ordinals}, with nothing copied and no kernel run.
   *
   * <p>It is tracked owning nothing, so {@link #release} unregisters it and closes none of its
   * columns - they belong to the input batch, exactly as a forwarded entry's column does on the
   * kernel path. A batch built with {@code new ColumnarBatch(...)} and not tracked would instead
   * reach {@code release}'s "not one of ours" arm and be closed whole, taking the input's vectors
   * with it.
   */
  public ColumnarBatch forwardColumns(ColumnarBatch input, int[] ordinals) {
    var columns = new ColumnVector[ordinals.length];
    for (int i = 0; i < ordinals.length; i++) {
      columns[i] = input.column(ordinals[i]);
    }
    var batch = new ColumnarBatch(columns, input.numRows());
    trackOwned(batch, NO_VECTORS);
    return batch;
  }

  /**
   * Registers {@code batch} as open, owning exactly the vectors in {@code owned}. A batch made
   * once the task has ended is not registered, since nothing would close it: its vectors must be
   * ones the collector frees.
   */
  public void trackOwned(ColumnarBatch batch, ColumnVector[] owned) {
    ensureCleanup();
    lock.lock();
    try {
      if (!hasEnded()) {
        openBatches.put(batch, owned);
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Releases a batch obtained from the evaluator or handed to {@link #track}: closes exactly the
   * vectors the evaluator owns in it, so a forwarded input vector is left to its input batch.
   *
   * <p>Each close is guarded, even though this is the ordinary path with a caller above it that
   * could handle a throw. The registry entry is removed first, so by the time anything closes,
   * this call is the only route to those vectors: a throw part-way would strand the rest where
   * nothing - not a later {@code release}, not the task-completion listener - can reach them. The
   * task's allocator close then finds outstanding bytes and raises "Memory was leaked by query"
   * <i>instead of</i> completing, so the child allocator's accounting stays charged against the
   * shared root for the JVM's lifetime. Closing everything and logging what failed is strictly
   * better here than handing the caller an exception it can do nothing useful with.
   */
  public void release(ColumnarBatch batch) {
    lock.lock();
    try {
      ColumnVector[] owned = openBatches.remove(batch);
      if (owned != null) {
        closeAll(owned, "a Varka output vector on release");
      } else if (!hasEnded()) {
        // Not one of ours - nothing borrowed can be inside, so closing it whole is safe. Once the
        // task has ended it may be one of ours, closed by then, with the input's vectors in it.
        batch.close();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Closes one resource on a path that must not be derailed by the close itself: whatever it
   * throws is logged and swallowed.
   *
   * <p>Used where something has already gone wrong, or where the caller is on its way out. On a
   * failure path the original exception is the one worth keeping - closing a list with a plain
   * loop there both strands every resource after the one that threw and replaces the error being
   * reported with a cleanup error, which is the same objection the task-completion listener's own
   * guard was written for.
   */
  public static void closeQuietly(AutoCloseable resource, String what) {
    try {
      resource.close();
    } catch (Throwable e) {
      rethrowIfFatal(e);
      LOG.warn("Closing " + what + " failed.", e);
    }
  }

  /** {@link #closeQuietly} over an array, guarding each element separately. */
  private static void closeAll(ColumnVector[] resources, String what) {
    for (ColumnVector resource : resources) {
      closeQuietly(resource, what);
    }
  }

  /**
   * Rethrows {@code e} unless it is non-fatal in Scala's sense ({@code NonFatal}): the
   * evaluators catch what {@code NonFatal} admits and let the rest - a VM error, an interrupt, a
   * linkage error - end the task, and these Java components keep that line where it was.
   */
  static void rethrowIfFatal(Throwable e) {
    if (!NonFatal.apply(e)) {
      throw VarkaBatchLedger.<RuntimeException>sneaky(e);
    }
  }

  // The sneaky throw: E is erased, so the cast checks nothing and e is rethrown as it is, and
  // the caller picks RuntimeException for E so javac asks for no throws clause. E appearing only
  // in the result and the throws clause is the point of the idiom.
  @SuppressWarnings({"unchecked", "TypeParameterUnusedInFormals"})
  private static <E extends Throwable> E sneaky(Throwable e) throws E {
    throw (E) e;
  }
}
