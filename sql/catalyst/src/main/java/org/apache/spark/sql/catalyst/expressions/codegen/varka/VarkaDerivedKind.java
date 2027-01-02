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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * How the evaluator derives a kernel input that no child column holds directly: it computes the
 * input, or finds it inside a column that holds several values a row ({@link #computed}).
 *
 * <p>A computed input is an int32 column made per batch, before the kernel runs, from a child
 * column the kernel cannot read - a string - by the row engine's own function for it, so the
 * kernel sees a plain int input and the semantics are the row engine's by construction. The
 * first kind maps {@code next_day}'s weekday name to {@code dayOfWeek - 1}, the literal task
 * 33 folds at compile time when the name is a constant. ANSI mode is part of the kind rather
 * than of the batch because Spark fixes {@code NextDay.failOnError} when the expression is
 * built, and the two modes differ in what an unrecognised name does: a null lane, or a decline
 * to the row engine, which then raises its own error ({@link WeekdayLeaf}). The third kind
 * maps {@code trunc}'s format to its level code ({@link TruncLevelLeaf}); it has no
 * ANSI twin because Spark's {@code TruncDate} has no error path - an unrecognised format is a
 * NULL result in either mode.
 *
 * <p>The two kinds of a nanosecond timestamp are the two values Spark's cache keeps for a row, each
 * in a vector of its own inside one struct vector. The kernel reads that vector's data as it lies.
 * What says which rows are null is the struct's validity and never the inner vector's: the value
 * under a null row may be anything.
 */
public enum VarkaDerivedKind {
  /** {@code getDayOfWeekFromString(name) - 1}; an unrecognised name is a null lane. */
  WEEKDAY(false, LaneType.INT, true),
  /** The same map; an unrecognised name declines the batch so the row engine raises. */
  WEEKDAY_ANSI(true, LaneType.INT, true),
  /** {@code parseTruncLevel(format)} where that is a date level; anything else is a null lane. */
  TRUNC_LEVEL(false, LaneType.INT, true),
  /** A nanosecond timestamp's microseconds since the epoch, any long. */
  NANOS_MICROS(false, LaneType.LONG, false),
  /**
   * A nanosecond timestamp's nanoseconds within its microsecond. Every writer of Spark's keeps it
   * in 0 to 999, and no kernel checks that: over another value, which the row engine refuses, a
   * kernel's answer is not specified.
   */
  NANOS_WITHIN_MICRO(false, LaneType.SHORT, false);

  /** Whether an unrecognised value declines the batch instead of nulling the lane. */
  public final boolean failOnError;

  /** The lane the kernel reads the input on. */
  public final LaneType lane;

  /**
   * Whether the evaluator computes the input into the task's scratch. Otherwise it is a vector of
   * the batch, inside the column's.
   */
  public final boolean computed;

  VarkaDerivedKind(boolean failOnError, LaneType lane, boolean computed) {
    this.failOnError = failOnError;
    this.lane = lane;
    this.computed = computed;
  }
}
