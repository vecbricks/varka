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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.LongBinaryOperator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Script;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Var;

/**
 * The terms a kernel's proof is written in, against the JVM (VARKA-684 part 4): each operator of
 * {@link VarkaTerm} computes what Java's operator does at 32 and 64 bits, and a shared operand is
 * walked once.
 *
 * <p>The solvers are not run here. A test writes {@code terms.smt2}, which holds each operator's
 * text to Java's answers, for
 * {@code dev/varka_prove.sh --solver both target/varka-kernel-proofs/terms.smt2}.
 */
@VarkaSuite
public final class VarkaTermSuite {

  private static final long[] OPERANDS = {0, 1, -1, 2, 31, 33, 64, 65, Long.MIN_VALUE,
      Long.MIN_VALUE + 1, Long.MAX_VALUE, Long.MAX_VALUE - 1, Integer.MIN_VALUE,
      Integer.MAX_VALUE};

  /** Java's operators, as a term builds them and as the JVM computes them. */
  private record Operator(String name, BinaryOperator<VarkaTerm> term, LongBinaryOperator longs,
      LongBinaryOperator ints) { }

  private static final List<Operator> OPERATORS = List.of(
      new Operator("+", VarkaTerm::add, (a, b) -> a + b, (a, b) -> (int) a + (int) b),
      new Operator("-", VarkaTerm::sub, (a, b) -> a - b, (a, b) -> (int) a - (int) b),
      new Operator("*", VarkaTerm::mul, (a, b) -> a * b, (a, b) -> (int) a * (int) b),
      new Operator("/ 8", (a, b) -> VarkaTerm.div(a, VarkaTerm.of(a.width(), 8)),
          (a, b) -> a / 8, (a, b) -> (int) a / 8),
      new Operator("/ -1", (a, b) -> VarkaTerm.div(a, VarkaTerm.of(a.width(), -1)),
          (a, b) -> a / -1, (a, b) -> (int) a / -1),
      new Operator("&", VarkaTerm::and, (a, b) -> a & b, (a, b) -> (int) a & (int) b),
      new Operator("|", VarkaTerm::or, (a, b) -> a | b, (a, b) -> (int) a | (int) b),
      new Operator("^", VarkaTerm::xor, (a, b) -> a ^ b, (a, b) -> (int) a ^ (int) b),
      new Operator("<<", VarkaTerm::shl, (a, b) -> a << b, (a, b) -> (int) a << (int) b),
      new Operator(">>>", VarkaTerm::lshr, (a, b) -> a >>> b, (a, b) -> (int) a >>> (int) b),
      new Operator("<", (a, b) -> VarkaTerm.ite(VarkaTerm.lt(a, b), a, b),
          Math::min, (a, b) -> Math.min((int) a, (int) b)),
      new Operator("<=", (a, b) -> VarkaTerm.ite(VarkaTerm.le(a, b), b, a),
          Math::max, (a, b) -> Math.max((int) a, (int) b)));

  /** Compares every operator with Java's, and hands each comparison's terms to {@code script}. */
  private static List<String> operators(Script script) {
    var wrong = new ArrayList<String>();
    for (Operator op : OPERATORS) {
      for (int width : new int[] {32, 64}) {
        var a = new Var("a" + width, width);
        var b = new Var("b" + width, width);
        VarkaTerm term = op.term().apply(a, b);
        var agree = new ArrayList<VarkaTerm>();
        for (long left : OPERANDS) {
          for (long right : OPERANDS) {
            long x = width == 32 ? (int) left : left;
            long y = width == 32 ? (int) right : right;
            BigInteger value = term.value(
                Map.of(a.name(), BigInteger.valueOf(x), b.name(), BigInteger.valueOf(y)));
            long java = (width == 32 ? op.ints() : op.longs()).applyAsLong(x, y);
            if (value.longValueExact() != java) {
              wrong.add(x + " " + op.name() + " " + y + " at " + width + " bits is " + java
                  + " and not " + value);
            }
            agree.add(VarkaTerm.any(VarkaTerm.not(VarkaTerm.eq(a, VarkaTerm.of(width, x))),
                VarkaTerm.not(VarkaTerm.eq(b, VarkaTerm.of(width, y))),
                VarkaTerm.eq(term, VarkaTerm.of(width, java))));
          }
        }
        script.check("Java's " + op.name() + " at " + width + " bits", "unsat",
            List.of(VarkaTerm.not(VarkaTerm.all(agree))));
      }
    }
    return wrong;
  }

  @Test
  @DisplayName("each operator of a term has Java's value, shift counts past the width included")
  void operatorsAreJavas() {
    var wrong = operators(new Script());
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  @Test
  @DisplayName("a shared operand is evaluated and printed once")
  void sharingIsKept() {
    // As a tree this has 2^200 leaves.
    VarkaTerm t = new Var("x", 64);
    for (int k = 0; k < 200; k++) {
      t = VarkaTerm.add(t, t);
    }
    assertEquals(BigInteger.ZERO, t.value(Map.of("x", BigInteger.valueOf(5))));
    var script = new Script();
    script.check("shared", "sat", List.of(VarkaTerm.eq(t, VarkaTerm.of(64, 0))));
    assertEquals(201, script.toString().lines().filter(l -> l.startsWith("(define-fun")).count());
  }

  /** What holds of any {@code w} and {@code h}, for the operators Java has no sign for. */
  private static SortedMap<String, VarkaTerm> laws() {
    var w = new Var("w", 64);
    var h = new Var("h", 32);
    VarkaTerm bytes = VarkaTerm.concat(VarkaTerm.reversed(List.of(VarkaTerm.extract(w, 0, 8),
        VarkaTerm.extract(w, 8, 24), VarkaTerm.extract(w, 32, 32))));
    VarkaTerm wide = VarkaTerm.add(VarkaTerm.signExtend(w, 65), VarkaTerm.signExtend(w, 65));
    VarkaTerm wrapped = VarkaTerm.signExtend(VarkaTerm.add(w, w), 65);
    VarkaTerm top = VarkaTerm.bit(w, 63);
    return new TreeMap<>(Map.of("a word is its parts put together", VarkaTerm.eq(w, bytes),
        "a sum in 65 bits is the wrapped one unless the two top bits differ",
        VarkaTerm.eq(VarkaTerm.eq(wide, wrapped), VarkaTerm.eq(top, VarkaTerm.bit(w, 62))),
        "a zero extension is the sign extension's low half",
        VarkaTerm.eq(VarkaTerm.zeroExtend(h, 64), VarkaTerm.and(VarkaTerm.signExtend(h, 64),
            VarkaTerm.of(64, 0xFFFF_FFFFL))),
        "a truth value or its opposite holds, and not both",
        VarkaTerm.all(VarkaTerm.any(top, VarkaTerm.not(top)),
            VarkaTerm.not(VarkaTerm.all(top, VarkaTerm.not(top))))));
  }

  @Test
  @DisplayName("extracting, joining and extending bits obey their laws at the boundary words")
  void lawsHold() {
    laws().forEach((what, law) -> {
      for (long x : OPERANDS) {
        assertEquals(BigInteger.ONE, law.value(Map.of("w", BigInteger.valueOf(x),
            "h", BigInteger.valueOf(x))), what + " at " + x);
      }
    });
  }

  @Test
  @DisplayName("a term that is not well formed is refused")
  void malformedTermsAreRefused() {
    var a = new Var("a", 64);
    var b = new Var("b", 32);
    for (Runnable build : List.<Runnable>of(() -> VarkaTerm.add(a, b), () -> VarkaTerm.eq(a, b),
        () -> VarkaTerm.div(a, a), () -> VarkaTerm.div(a, VarkaTerm.of(64, 0)),
        () -> VarkaTerm.extract(b, 30, 3), () -> VarkaTerm.not(a),
        () -> VarkaTerm.signExtend(a, 32), () -> new Var("t!1", 8),
        () -> new Script().check("one name at two widths", "sat", List.of(
            VarkaTerm.all(VarkaTerm.bit(a, 0), VarkaTerm.bit(new Var("a", 32), 0)))))) {
      assertThrows(IllegalArgumentException.class, build::run);
    }
  }

  @Test
  @DisplayName("the file that holds each operator's text to Java's answers is written")
  void theSolversFile() throws IOException {
    var script = new Script();
    operators(script);
    laws().forEach((what, law) -> script.check(what, "unsat", List.of(VarkaTerm.not(law))));
    Path out = Path.of(System.getProperty("spark.test.home", System.getenv("SPARK_HOME")),
        "target/varka-kernel-proofs/terms.smt2");
    Files.createDirectories(out.getParent());
    Files.writeString(out, script.toString());
  }
}
