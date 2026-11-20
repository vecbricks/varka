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

/**
 * The faults a test plants in the 64-bit decimal casts to prove that the checks over them can
 * fail (milestone 8 row 504, `VARKA-350.md` 3 item 3), as {@link VarkaIntervalFault} does for
 * the day-time interval lowerings. {@link #NONE} in production; a test plants one around a
 * compile and clears it after.
 */
public enum VarkaDecimalCastFault {
  /** No fault: the lowering as built. */
  NONE,
  /**
   * The rescale up into {@code DECIMAL(P, S)} multiplied by {@code 10^k} first and checked
   * against {@code 10^P - 1} after, Trino's order: the multiply wraps past a long, and a wrapped
   * product can pass the check, so {@code 184467440737095517} into {@code DECIMAL(18, 2)} comes
   * out {@code 0.84} where Spark's answer is null or an error.
   */
  CHECK_AFTER_MULTIPLY;

  private static volatile VarkaDecimalCastFault planted = NONE;

  /** The fault planted now; {@link #NONE} unless a test planted one. */
  public static VarkaDecimalCastFault planted() {
    return planted;
  }

  /** Plants {@code fault} until the next call; {@link #NONE} clears it. */
  public static void plantForTesting(VarkaDecimalCastFault fault) {
    planted = fault;
  }
}
