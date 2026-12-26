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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeChecks.requireSameLane;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.PICK;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.SKIPS_NULL;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The IR's choice nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaChoiceNodes {

  /**
   * SQL's if/else over the {@code cond}'s <i>known-true</i> mask: a lane takes
   * {@code thenNode} where the condition is known true and {@code elseNode} everywhere else,
   * unknown included. Validity follows the chosen branch lane-wise; nothing is ANDed globally.
   */
  record IfElse(Cond cond, VarkaVectorIR thenNode, VarkaVectorIR elseNode, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public IfElse {
      requireSameLane("if", thenNode, elseNode, cond);
      hash = hashOf(cond, thenNode, elseNode);
    }

    public IfElse(Cond cond, VarkaVectorIR thenNode, VarkaVectorIR elseNode) {
      this(cond, thenNode, elseNode, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // A blend picks lanes, so reduction modulo a narrow width commutes with it. Its word
      // is a blend by the known-true mask, its own. The weight is the blend, plus the
      // shift pair a narrow pick may reduce with at the int lane.
      return new VarkaNodeProps(PICK, false, OWN, laneType().isNarrow() ? 3 : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * A condition as a value, Spark's {@code CAST(c AS INT)} (or {@code BIGINT} on the long lane):
   * 1 where {@code cond} is known true, 0 where it is known false, and null where it is unknown,
   * so its validity word is {@code kt | kf}. Not {@code IF(c, 1, 0)}, which takes the ELSE arm
   * under an unknown condition and answers 0. The emitted form is a broadcast 0 with 1 added
   * under the known-true mask (`VARKA-460.md` 5). At a narrow lane it is
   * {@code CAST(b AS TINYINT)} or {@code SMALLINT} (VARKA-332): the same two operations at the int
   * lane under the widened arm, and at the narrow lane itself under the native one. A floating
   * lane has no such value.
   */
  record CondValue(Cond cond, LaneType lane, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public CondValue {
      if (lane.isFloating()) {
        throw VarkaErrors.illegalArgument("CondValue at the floating lane " + lane);
      }
      if (cond.laneType() != lane) {
        throw VarkaErrors.illegalArgument(
            "CondValue at " + lane + " over a condition at " + cond.laneType());
      }
      hash = hashOf(cond, lane);
    }

    public CondValue(Cond cond, LaneType lane) { this(cond, lane, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The broadcast 0 and the add of 1 under the known-true mask; its word is the
      // condition's known words ORed, a function of the condition's operands' values.
      return new VarkaNodeProps(NEVER, false, OWN, 2, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A condition as a {@code BOOLEAN} output column, a root only (`VARKA-27.md` 2.1): the output
   * is an Arrow {@code BitVector} whose data bit is set where {@code cond} is known true and
   * whose validity bit is set where it is known, true or false, so an unknown row is null, as
   * Spark's three-valued answer has it. Its two bitmaps are the condition's known-true word
   * {@code kt} and the known word {@code kt | kf}, written a lane group or a word at a time as a
   * filter root writes its selection bitmap. It is not a {@link Cond}, so it does not hash like
   * the filter root over the same condition, which writes one bitmap where this writes two; and
   * {@code Analysis} refuses it anywhere but a root. Its lane is its condition's.
   */
  record BoolOutput(Cond cond, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public BoolOutput {
      hash = hashOf(cond);
    }

    public BoolOutput(Cond cond) { this(cond, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Its writes are the mask's toLong and two bitmap stores, none a lane call; 1 is
      // the connectives' floor. Its validity is its condition's known word, kt | kf.
      return new VarkaNodeProps(NEVER, false, OWN, 1, getClass().getSimpleName() + '/' + laneType(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.COND);
    }
  }

  /**
   * Spark's null-skipping {@code greatest} over two operands: null only where both
   * inputs are null; where one side is null the other's value is taken, so the lane math is a
   * substitute-then-max.
   */
  record Greatest(VarkaVectorIR left, VarkaVectorIR right, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Greatest {
      requireSameLane("greatest", left, right);
      hash = hashOf(left, right);
    }

    public Greatest(VarkaVectorIR left, VarkaVectorIR right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The max, or Spark's floating order and its blend at a floating lane.
      return new VarkaNodeProps(NEVER, false, SKIPS_NULL,
          laneType().isFloating() ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /** The {@code least} counterpart of {@link Greatest}. */
  record Least(VarkaVectorIR left, VarkaVectorIR right, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Least {
      requireSameLane("least", left, right);
      hash = hashOf(left, right);
    }

    public Least(VarkaVectorIR left, VarkaVectorIR right) { this(left, right, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The min, or Spark's floating order and its blend at a floating lane.
      return new VarkaNodeProps(NEVER, false, SKIPS_NULL,
          laneType().isFloating() ? VarkaEmitBudget.FLOATING_ORDER_WEIGHT : 1,
          getClass().getSimpleName() + '/' + laneType(), FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }
}
