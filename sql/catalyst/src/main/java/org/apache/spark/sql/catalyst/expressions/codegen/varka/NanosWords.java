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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;

/**
 * The comparisons of two nanosecond timestamps over their words: the microseconds since the epoch
 * and the nanoseconds within that microsecond, 0 to 999, each on the long lane. The order is that
 * of {@code TimestampNanosVal.compareTo}: by the first words, and where those are equal by the
 * second ones. Both words are signed numbers, where the low word of a wide decimal
 * ({@link DecimalWords#compare}) is not.
 *
 * <p>Both words of a value are valid on the same rows. So where an operand is null every compare
 * of a word is unknown, and Kleene's {@code AND} and {@code OR} of them are unknown too, as
 * Spark's comparison is null there.
 */
public final class NanosWords {

  private NanosWords() {
  }

  /**
   * {@code x op y}, {@code op} one of the five signed comparisons. {@code >} and {@code >=} are
   * {@code <} and {@code <=} with the operands swapped.
   */
  public static Cond compare(CompareOp op, VarkaVectorIR xMicros, VarkaVectorIR xNanos,
      VarkaVectorIR yMicros, VarkaVectorIR yNanos) {
    return switch (op) {
      case EQ -> new And(new Compare(CompareOp.EQ, xMicros, yMicros),
          new Compare(CompareOp.EQ, xNanos, yNanos));
      case LT, LE -> ordered(op, xMicros, xNanos, yMicros, yNanos);
      case GT -> ordered(CompareOp.LT, yMicros, yNanos, xMicros, xNanos);
      case GE -> ordered(CompareOp.LE, yMicros, yNanos, xMicros, xNanos);
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE -> throw VarkaErrors.illegalArgument(
          "two nanosecond timestamps compare signed, not " + op);
    };
  }

  /** {@code LT} or {@code LE}: the operator is the second words', and the first ones' is LT. */
  private static Cond ordered(CompareOp op, VarkaVectorIR xMicros, VarkaVectorIR xNanos,
      VarkaVectorIR yMicros, VarkaVectorIR yNanos) {
    return new Or(new Compare(CompareOp.LT, xMicros, yMicros),
        new And(new Compare(CompareOp.EQ, xMicros, yMicros), new Compare(op, xNanos, yNanos)));
  }

  /** {@code x <=> y}: both words' null-safe equality, true where both values are null. */
  public static Cond nullSafeEqual(VarkaVectorIR xMicros, VarkaVectorIR xNanos,
      VarkaVectorIR yMicros, VarkaVectorIR yNanos) {
    return new And(new NullSafeEqual(xMicros, yMicros), new NullSafeEqual(xNanos, yNanos));
  }
}
