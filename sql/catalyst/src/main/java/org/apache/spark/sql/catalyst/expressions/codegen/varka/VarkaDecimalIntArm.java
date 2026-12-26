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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The kernel plan's choice of the decimal int arm ({@code VARKA-347.md} 2.3), under
 * {@link VarkaEmitOptions#decimalIntLane()}: a kernel whose every root is a condition over
 * decimal columns of up to 9 digits computes on the int lane, twice the rows a register, with
 * each column read by the int arm of its leaf. The compiler builds every 64-bit decimal column on
 * the long lane; this is where the lane becomes the plan's, as {@code narrowLanes} makes a narrow
 * tree's species the plan's rather than the IR's.
 *
 * <p>A kernel qualifies when its roots are conditions (or boolean outputs of one) built only of
 * comparisons, null-safe equalities and null tests of {@link DecimalColumn}s on the long lane with
 * {@code p <= 9}, joined by {@code AND}, {@code OR} and {@code NOT}. Such a kernel holds no other
 * value, so it reads no literal table and writes no value column: its outputs are selection
 * bitmaps, which do not depend on the lane, and narrowing its leaves changes nothing the evaluator
 * reads but the lane it runs the kernel at, which it asks the plan for. A comparison of two such
 * values on the int lane is the comparison of the longs, since both lie within 9 digits once the
 * leaf's check passes, and a batch where it does not declines. A tree holding a literal or any
 * other node keeps the long lane: a literal would move from the long table to the int one, which
 * the compiler fills.
 *
 * <p>Both the plan ({@link VarkaKernelPlan#of}) and the emitter apply it to the roots they are
 * handed, so the run overload the evaluator picks from the plan and the kernel the emitter writes
 * agree; it is idempotent, and the identity whenever the option is off.
 */
final class VarkaDecimalIntArm {

  private VarkaDecimalIntArm() {
  }

  /** {@code roots} with every decimal leaf on the int lane where the arm applies, else as given. */
  static List<VarkaVectorIR> apply(List<VarkaVectorIR> roots, VarkaEmitOptions options) {
    if (!options.decimalIntLane() || roots.isEmpty()) {
      return roots;
    }
    var qualified = new IdentityHashMap<VarkaVectorIR, Boolean>();
    for (VarkaVectorIR root : roots) {
      Cond cond = root instanceof BoolOutput b ? b.cond() : root instanceof Cond c ? c : null;
      if (cond == null || !qualifies(cond, qualified)) {
        return roots;
      }
    }
    var narrowed = new ArrayList<VarkaVectorIR>(roots.size());
    var done = new HashMap<VarkaVectorIR, VarkaVectorIR>();
    for (VarkaVectorIR root : roots) {
      narrowed.add(narrow(root, done));
    }
    return List.copyOf(narrowed);
  }

  /** Whether {@code cond} is built only of what the arm narrows; {@code memo} holds answers. */
  private static boolean qualifies(Cond cond, Map<VarkaVectorIR, Boolean> memo) {
    Boolean had = memo.get(cond);
    if (had != null) {
      return had;
    }
    boolean out = switch (cond) {
      case And a -> qualifies(a.left(), memo) && qualifies(a.right(), memo);
      case Or o -> qualifies(o.left(), memo) && qualifies(o.right(), memo);
      case Not n -> qualifies(n.child(), memo);
      case Compare c -> narrowable(c.left()) && narrowable(c.right());
      case NullSafeEqual e -> narrowable(e.left()) && narrowable(e.right());
      case IsNotNull n -> narrowable(n.child());
      case IsNull n -> narrowable(n.child());
      // A range set, a boolean column or constant and the boolean value nodes read no decimal
      // leaf the arm narrows, and a lane crossing is a tree of two lanes.
      case VarkaCondNodes.CrossLane _, VarkaCondNodes.InRanges _, VarkaCondNodes.BoolColumn _,
          VarkaCondNodes.CondConst _, VarkaCondNodes.BoolCompare _, VarkaCondNodes.CondIf _,
          VarkaCondNodes.BoolNullSafeEq _ -> false;
    };
    memo.put(cond, out);
    return out;
  }

  /** A decimal leaf whose values fit an int, on either lane (so the rewrite is idempotent). */
  private static boolean narrowable(VarkaVectorIR node) {
    return node instanceof DecimalColumn d
        && d.precision() <= DecimalColumn.MAX_INT_PRECISION;
  }

  /** {@code node} with its decimal leaves on the int lane, shared subtrees rebuilt once. */
  private static VarkaVectorIR narrow(VarkaVectorIR node, Map<VarkaVectorIR, VarkaVectorIR> done) {
    VarkaVectorIR had = done.get(node);
    if (had != null) {
      return had;
    }
    VarkaVectorIR out;
    if (node instanceof DecimalColumn d) {
      out = d.lane() == LaneType.INT ? d : new DecimalColumn(d.ordinal(), LaneType.INT,
          d.precision());
    } else {
      VarkaVectorIR[] children = VarkaVectorIR.childrenOf(node);
      VarkaVectorIR[] narrowed = new VarkaVectorIR[children.length];
      for (int i = 0; i < children.length; i++) {
        narrowed[i] = narrow(children[i], done);
      }
      out = VarkaVectorIR.withChildren(node, narrowed);
    }
    done.put(node, out);
    return out;
  }
}
