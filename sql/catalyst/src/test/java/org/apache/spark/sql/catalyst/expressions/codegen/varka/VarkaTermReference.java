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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.FALSE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.add;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.all;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.any;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.eq;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.ite;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.le;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.not;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.signExtend;

import java.util.List;
import java.util.function.BinaryOperator;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * What a tree of the kernels' IR means on one row, as terms (VARKA-684 part 4): the side of a
 * kernel's proof that knows nothing of how the kernel is emitted. {@code VarkaTermReferenceSuite}
 * holds it to {@link VarkaReference} on seeded rows. It has the nodes the proved kernels are made
 * of, and refuses any other by name.
 */
final class VarkaTermReference {

  private VarkaTermReference() {
  }

  /** A column on one row: whether the row is valid, and the value stored, also under a null. */
  record Cell(VarkaTerm valid, VarkaTerm value) { }

  /**
   * A tree's answer on one row. A row for which it {@code mustDecline} is one Spark raises an
   * error for, or that the kernel does not compute; the batch then goes to the row engine. A batch
   * may go there without need, which is slower and not wrong, but only for a row that
   * {@code mayDecline}: a date's range is checked over its stored values, a null row's included
   * (VARKA-379).
   */
  record Answer(VarkaTerm valid, VarkaTerm value, VarkaTerm mustDecline, VarkaTerm mayDecline) {
    private Answer of(VarkaTerm result, Answer other) {
      return new Answer(all(valid, other.valid), result, any(mustDecline, other.mustDecline),
          any(mayDecline, other.mayDecline));
    }
  }

  static Answer of(VarkaVectorIR node, List<Cell> columns, List<VarkaTerm> literals) {
    return switch (node) {
      case ColumnRef c -> new Answer(columns.get(c.ordinal()).valid(),
          columns.get(c.ordinal()).value(), FALSE, FALSE);
      case LiteralSlot l -> new Answer(TRUE, literals.get(l.index()), FALSE, FALSE);
      case AddDays n -> {
        Answer days = of(n.days(), columns, literals);
        Answer offset = of(n.offset(), columns, literals);
        yield days.of(add(days.value(), offset.value()), offset);
      }
      case IntArith n -> arith(n, of(n.left(), columns, literals),
          of(n.right(), columns, literals));
      case GuardedRange n when n.mode() == Overflow.FAIL -> {
        Answer child = of(n.child(), columns, literals);
        // The bounds are longs at every lane, and one cut to an int would be another bound.
        VarkaTerm value = signExtend(child.value(), 64);
        VarkaTerm outside = any(lt(value, VarkaTerm.of(64, n.lo())),
            lt(VarkaTerm.of(64, n.hi()), value));
        yield new Answer(child.valid(), child.value(),
            any(child.mustDecline(), all(child.valid(), outside)),
            any(child.mayDecline(), outside));
      }
      case IfElse n when n.cond() instanceof Compare c -> {
        Answer left = of(c.left(), columns, literals);
        Answer right = of(c.right(), columns, literals);
        // A comparison with a null is unknown, and only a true condition takes the first branch.
        VarkaTerm taken = all(left.valid(), right.valid(),
            compare(c, left.value(), right.value()));
        Answer then = of(n.thenNode(), columns, literals);
        Answer otherwise = of(n.elseNode(), columns, literals);
        yield new Answer(ite(taken, then.valid(), otherwise.valid()),
            ite(taken, then.value(), otherwise.value()),
            any(left.mustDecline(), right.mustDecline(),
                ite(taken, then.mustDecline(), otherwise.mustDecline())),
            any(left.mayDecline(), right.mayDecline(),
                ite(taken, then.mayDecline(), otherwise.mayDecline())));
      }
      default -> throw new IllegalArgumentException(
          "no meaning for " + VarkaVectorIR.canonical(node));
    };
  }

  private static Answer arith(IntArith n, Answer left, Answer right) {
    BinaryOperator<VarkaTerm> op = switch (n.op()) {
      case ADD -> VarkaTerm::add;
      case SUB -> VarkaTerm::sub;
      default -> throw new IllegalArgumentException("no meaning for " + n.op());
    };
    VarkaTerm wrapped = op.apply(left.value(), right.value());
    Answer answer = left.of(wrapped, right);
    if (n.mode() == Overflow.WRAP) {
      return answer;
    }
    if (n.mode() != Overflow.FAIL) {
      throw new IllegalArgumentException("no meaning for the mode " + n.mode());
    }
    int wide = wrapped.width() + 1;
    VarkaTerm overflow = all(answer.valid(), not(eq(signExtend(wrapped, wide),
        op.apply(signExtend(left.value(), wide), signExtend(right.value(), wide)))));
    return new Answer(answer.valid(), wrapped, any(answer.mustDecline(), overflow),
        any(answer.mayDecline(), overflow));
  }

  private static VarkaTerm compare(Compare c, VarkaTerm a, VarkaTerm b) {
    return switch (c.op()) {
      case LT -> lt(a, b);
      case LE -> le(a, b);
      case GT -> lt(b, a);
      case GE -> le(b, a);
      case EQ -> eq(a, b);
      default -> throw new IllegalArgumentException("no meaning for the comparison " + c.op());
    };
  }
}
