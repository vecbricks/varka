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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.add;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.all;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.and;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.any;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.bit;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.concat;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.ite;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.le;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.not;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.of;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.reversed;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.signExtend;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.sub;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.zeroExtend;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

/**
 * What each Vector API method of a proved kernel does, as terms (VARKA-684 part 4).
 * {@code VarkaVectorRulesSuite} runs every rule beside the real method at 128, 256 and 512 bits.
 *
 * <p>A rule reads the call's operands and gives its result, each as a list of terms: a vector or a
 * mask is a term a lane, lane 0 first, and a scalar is a list of one. The species and the byte
 * order are left out, the first being the {@link Shape} and the second always little-endian, which
 * the caller checks. A segment is two operands: what it holds where the call reads or writes, a
 * term a lane, and its size in bytes. A call that writes gives the new content.
 */
final class VarkaVectorRules {

  private VarkaVectorRules() {
  }

  /** A species: the bits of a lane and the number of lanes. */
  record Shape(int laneBits, int lanes) { }

  interface Meaning {
    List<VarkaTerm> of(Shape shape, List<List<VarkaTerm>> operands);
  }

  /**
   * One call's rule: what it gives, and the truth values that a proof must show before it may use
   * the rule. A call that breaks what the rule {@code requires} throws. The call does not check
   * what its caller {@code promises}, and gives something else, or nothing sure, when it is broken.
   */
  record Rule(Meaning gives, Meaning requires, Meaning promises) {
    Rule(Meaning gives, Meaning requires) {
      this(gives, requires, (s, a) -> List.of());
    }

    Rule(Meaning gives) {
      this(gives, (s, a) -> List.of());
    }
  }

  static final Map<String, Rule> RULES = Collections.unmodifiableMap(rules());

  /** The rule of the call {@link #call} names; a call with none stops the proof here. */
  static Rule rule(String call) {
    Rule rule = RULES.get(call);
    if (rule == null) {
      throw new IllegalArgumentException("no rule for " + call);
    }
    return rule;
  }

  /**
   * The name of a call's rule, from the class file's: {@code Vector.compare(GT, long)}. The int
   * and the long vector have one rule, so their owner is {@code Vector} and an int lane's scalar
   * is written {@code long}; {@code operator} is the {@code VectorOperators} constant passed, or
   * null for a call that takes none.
   */
  static String call(ClassDesc owner, String method, MethodTypeDesc type, String operator) {
    boolean ints = owner.displayName().equals("IntVector");
    boolean vector = ints || owner.displayName().equals("LongVector");
    var parameters = new ArrayList<String>();
    for (ClassDesc p : type.parameterList()) {
      String name = p.displayName();
      parameters.add(name.startsWith("VectorOperators$") ? operator
          : ints && name.equals("int") ? "long" : name);
    }
    return (vector ? "Vector" : owner.displayName()) + "." + method + "("
        + String.join(", ", parameters) + ")";
  }

  private static Map<String, Rule> rules() {
    var r = new LinkedHashMap<String, Rule>();
    // Lane by lane.
    r.put("Vector.broadcast(VectorSpecies, long)",
        new Rule((s, a) -> Collections.nCopies(s.lanes(), a.get(0).get(0))));
    r.put("Vector.add(Vector)", lanewise(VarkaTerm::add));
    r.put("Vector.min(Vector)", lanewise((x, y) -> ite(lt(x, y), x, y)));
    r.put("Vector.max(Vector)", lanewise((x, y) -> ite(lt(y, x), x, y)));
    r.put("Vector.lanewise(AND, Vector)", lanewise(VarkaTerm::and));
    r.put("Vector.lanewise(XOR, Vector)", lanewise(VarkaTerm::xor));
    r.put("Vector.compare(LT, long)", lanewise(VarkaTerm::lt));
    r.put("Vector.compare(GT, long)", lanewise((x, y) -> lt(y, x)));
    r.put("Vector.compare(GT, Vector)", lanewise((x, y) -> lt(y, x)));
    r.put("Vector.blend(Vector, VectorMask)", new Rule((s, a) ->
        lanes(s, j -> ite(a.get(2).get(j), a.get(1).get(j), a.get(0).get(j)))));

    // Masks and species.
    r.put("VectorMask.and(VectorMask)", lanewise((x, y) -> all(x, y)));
    r.put("VectorMask.or(VectorMask)", lanewise((x, y) -> any(x, y)));
    r.put("VectorMask.anyTrue()", new Rule((s, a) -> List.of(any(a.get(0)))));
    r.put("VectorMask.toLong()", new Rule((s, a) -> List.of(zeroExtend(concat(reversed(
        lanes(s, j -> ite(a.get(0).get(j), of(1, 1), of(1, 0))))), 64))));
    r.put("VectorMask.fromLong(VectorSpecies, long)",
        new Rule((s, a) -> lanes(s, j -> bit(a.get(0).get(0), j))));
    r.put("VectorSpecies.loopBound(int)",
        new Rule((s, a) -> List.of(and(a.get(0).get(0), of(32, -s.lanes())))));
    // Row offset + j in 64 bits, where it cannot wrap. JDK 25's first release takes limit - offset
    // as an int, which wraps for a negative offset and clears lanes that are in range; its
    // updates do not.
    r.put("VectorSpecies.indexInRange(int, int)", new Rule((s, a) -> lanes(s, j ->
        lt(add(signExtend(a.get(0).get(0), 64), of(64, j)), signExtend(a.get(1).get(0), 64))),
        (s, a) -> List.of(), (s, a) -> List.of(le(of(32, 0), a.get(0).get(0)))));

    // Data: (content, size, offset) for a load, and the vector before them for a store.
    r.put("Vector.fromMemorySegment(VectorSpecies, MemorySegment, long, ByteOrder)",
        new Rule((s, a) -> a.get(0), (s, a) -> inside(s, a.get(1), a.get(2), null)));
    r.put("Vector.fromMemorySegment(VectorSpecies, MemorySegment, long, ByteOrder, VectorMask)",
        new Rule((s, a) ->
            lanes(s, j -> ite(a.get(3).get(j), a.get(0).get(j), of(s.laneBits(), 0))),
            (s, a) -> inside(s, a.get(1), a.get(2), a.get(3))));
    r.put("Vector.intoMemorySegment(MemorySegment, long, ByteOrder)",
        new Rule((s, a) -> a.get(0), (s, a) -> inside(s, a.get(2), a.get(3), null)));
    r.put("Vector.intoMemorySegment(MemorySegment, long, ByteOrder, VectorMask)",
        new Rule((s, a) -> lanes(s, j -> ite(a.get(4).get(j), a.get(0).get(j), a.get(1).get(j))),
            (s, a) -> inside(s, a.get(2), a.get(3), a.get(4))));
    return r;
  }

  // -------------------------------------------------------------------------------------------
  // Lanes and data.
  // -------------------------------------------------------------------------------------------

  private static List<VarkaTerm> lanes(Shape s, IntFunction<VarkaTerm> lane) {
    return IntStream.range(0, s.lanes()).mapToObj(lane).toList();
  }

  /** A rule of one operator in every lane; a scalar second operand is the same in each. */
  static Rule lanewise(BinaryOperator<VarkaTerm> op) {
    return new Rule((s, a) -> lanes(s, j ->
        op.apply(a.get(0).get(j), a.get(1).get(a.get(1).size() == 1 ? 0 : j))));
  }

  /**
   * Every lane at {@code offset}, or every lane set in {@code mask}, is inside the segment. Each
   * bound moves the constant to the side that cannot wrap.
   */
  private static List<VarkaTerm> inside(Shape s, List<VarkaTerm> size, List<VarkaTerm> offset,
      List<VarkaTerm> mask) {
    int bytes = s.laneBits() / 8;
    return lanes(s, j -> {
      VarkaTerm fits = all(le(of(64, -(long) j * bytes), offset.get(0)),
          le(offset.get(0), sub(size.get(0), of(64, (j + 1L) * bytes))));
      return mask == null ? fits : any(not(mask.get(j)), fits);
    });
  }
}
