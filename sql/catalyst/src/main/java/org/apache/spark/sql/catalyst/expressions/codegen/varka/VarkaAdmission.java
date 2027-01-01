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

import java.util.Set;

/**
 * The session settings that decide which conjuncts and projection entries the compiler admits, as
 * one value every predicate entry point and the session's projection compiles take: the families
 * switched off (VARKA-318) and whether a filter's condition in a kernel driven at a 64-bit lane
 * (one reading a column of any type on the long or the {@code DOUBLE} lane), a projection entry
 * that reads a decimal column (VARKA-597) and a checked operation on a 64-bit lane the 128-bit
 * baselines measured slower - a checked {@code BIGINT} operation (VARKA-104) and the day-time
 * interval arithmetic (VARKA-612), the forms of VARKA-710 (a day-time interval divided by a literal
 * whose reciprocal's denominator is not a power of two, {@code make_timestamp_ntz} over a date that
 * is not a literal) and a timestamp of any type cast to a {@code TIME} below the microsecond
 * (VARKA-709), and a day-time interval cast to {@code BIGINT} at a sub-day end field (VARKA-729),
 * and the forms of VARKA-798 ({@code signum} of a {@code DOUBLE}, the ANSI cast of a {@code DOUBLE}
 * to {@code INT}, {@code ym * x}, {@code dt / x} and {@code dt * x} at level 3), and the
 * {@code BIGINT} divisions of row 30, and the date, time and interval forms of VARKA-689
 * ({@code VarkaTwoLaneForms}), with others that {@code DeclineSink.declinesTwoLaneChecks}
 * lists in full - are refused on
 * an x86 host whose 64-bit species have two lanes or fewer (VARKA-503,
 * {@link VarkaKernelPlan#admit}). Neither setting is an emit option - neither changes how a tree
 * is emitted, only which trees are built:
 * the second also keeps a math function's per-lane call where a port's masks would box
 * (VARKA-636) - and the compile at planning, EXPLAIN and the evaluator's compile in a task must
 * admit alike, so both travel with the plan in sql/core's session record, whose
 * {@code VarkaSessionEmit.admission()} every production caller passes. No predicate entry point
 * defaults it: a caller says which settings it compiles under, and a compile with no session
 * says {@link #NO_HOST_REFUSAL}, as the projection's overloads without an admission do.
 *
 * @param familiesOff the expression families switched off
 * @param declineTwoLaneConditions whether a filter's 64-bit-lane condition, a projection entry
 *        that reads a DECIMAL column, and the measured checked operations on a 64-bit lane, whose
 *        overflow test is a long-lane mask that host does not lower either (VARKA-104,
 *        VARKA-612) and the forms of VARKA-710 (a day-time interval divided by a literal whose
 *        reciprocal's denominator is not a power of two, {@code make_timestamp_ntz} over a date
 *        that is not a literal) and a timestamp of any type cast to a {@code TIME} below
 *        microsecond precision (VARKA-709), and a day-time interval cast to {@code BIGINT} at a
 *        sub-day end field (VARKA-729), and the forms of VARKA-798 and of row 30, are left to
 *        the row engine;
 *        the projection compile reads the checks through
 *        {@code DeclineSink.declinesTwoLaneChecks}, and the math compiler, which keeps the
 *        per-lane call of each ported function under its {@code mathPort*} flag
 *        ({@code sinh}, {@code cosh}, {@code tanh}, {@code asin}, {@code acos}, {@code atan},
 *        {@code atan2}, {@code pow}, {@code exp}, {@code expm1}, {@code ln}, {@code log10} and
 *        {@code log1p}) where it holds, through {@code DeclineSink.twoLaneMasksFallBack}
 */
public record VarkaAdmission(Set<VarkaFamily> familiesOff, boolean declineTwoLaneConditions) {

  /**
   * Every family on and no host refusal: what a compile with no session - a catalyst suite, a
   * committed oracle ({@code coverage.json}, {@code emitted_bytes.json}, the golden corpus) -
   * compiles under, so its answers are the same on every machine.
   */
  public static final VarkaAdmission NO_HOST_REFUSAL = new VarkaAdmission(Set.of(), false);

  public VarkaAdmission {
    familiesOff = Set.copyOf(familiesOff);
  }
}
