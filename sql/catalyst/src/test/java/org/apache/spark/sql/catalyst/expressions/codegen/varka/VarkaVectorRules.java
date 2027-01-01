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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.and;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.any;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.bit;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.concat;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.eq;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.extract;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.ite;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.le;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lshr;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.not;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.of;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.or;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.reversed;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.shl;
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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Const;
import org.apache.spark.sql.varka.vector.VarkaVectorSupport;

/**
 * What each Vector API method and {@code VarkaVectorSupport} helper of a proved kernel does, or of
 * one with a fault of {@link VarkaKernelFaults}, as terms (VARKA-684 part 4).
 * {@code VarkaVectorRulesSuite} runs every rule beside the real method at 128, 256 and 512 bits.
 *
 * <p>A rule reads the call's operands and gives its result, each as a list of terms: a vector or a
 * mask is a term a lane, lane 0 first; a scalar is a list of one; an array is its elements and a
 * string its characters, as constants. The species and the byte order are left out, the first
 * being the {@link Shape} and the second always little-endian, which the caller checks. A
 * segment is two operands: what it holds where the call reads or writes, and its size in bytes.
 * That content is a term a lane for a load or a store, and for a bitmap a term for each of the
 * {@link Shape#maskBytes} bytes from the group's first. A call that writes gives the new content.
 *
 * <p>{@code prepareOutputValidity} is a rule for one row, at any index: its two bitmap arrays are
 * that row's bit in each bitmap. Five operands more follow the call's own: the row's index, and
 * the address and then the size in bytes of each output's bitmap and of each column's.
 */
final class VarkaVectorRules {

  private VarkaVectorRules() {
  }

  /** A species: the bits of a lane and the number of lanes. */
  record Shape(int laneBits, int lanes) {
    /** The bytes a group's validity bits are in, one for a group that shares its byte. */
    int maskBytes() {
      return Math.max(1, lanes / 8);
    }
  }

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
    r.put("Vector.add(long)", lanewise(VarkaTerm::add));
    r.put("Vector.min(Vector)", lanewise((x, y) -> ite(lt(x, y), x, y)));
    r.put("Vector.max(Vector)", lanewise((x, y) -> ite(lt(y, x), x, y)));
    r.put("Vector.lanewise(AND, Vector)", lanewise(VarkaTerm::and));
    r.put("Vector.lanewise(OR, Vector)", lanewise(VarkaTerm::or));
    r.put("Vector.lanewise(XOR, Vector)", lanewise(VarkaTerm::xor));
    r.put("Vector.compare(LT, long)", lanewise(VarkaTerm::lt));
    r.put("Vector.compare(LE, long)", lanewise(VarkaTerm::le));
    r.put("Vector.compare(GT, long)", lanewise((x, y) -> lt(y, x)));
    r.put("Vector.compare(GE, long)", lanewise((x, y) -> le(y, x)));
    r.put("Vector.compare(LT, Vector)", lanewise(VarkaTerm::lt));
    r.put("Vector.compare(GT, Vector)", lanewise((x, y) -> lt(y, x)));
    r.put("Vector.compare(GE, Vector)", lanewise((x, y) -> le(y, x)));
    r.put("Vector.blend(Vector, VectorMask)", new Rule((s, a) ->
        lanes(s, j -> ite(a.get(2).get(j), a.get(1).get(j), a.get(0).get(j)))));
    r.put("Vector.blend(long, VectorMask)", new Rule((s, a) ->
        lanes(s, j -> ite(a.get(2).get(j), a.get(1).get(0), a.get(0).get(j)))));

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
    // Gives the two terms a segment is known by, its address and its size.
    r.put("VarkaVectorSupport.ofAddress(long, long)",
        new Rule((s, a) -> List.of(a.get(0).get(0), a.get(1).get(0)),
            (s, a) -> List.of(le(of(64, 0), a.get(1).get(0)))));

    // Validity, a group at a time: (bytes, size, first row, then the call's own operands).
    for (int n : new int[] {2, 4, 8, 16}) {
      int bytes = new Shape(0, n).maskBytes();
      Meaning inside = (s, a) -> List.of(
          le(add(lshr(a.get(2).get(0), of(64, 3)), of(64, bytes)), a.get(1).get(0)));
      r.put("VarkaVectorSupport.validityBitsAt" + n + "(MemorySegment, long)",
          new Rule((s, a) -> List.of(n >= 8 ? word(a.get(0))
              : lshr(word(a.get(0)), and(a.get(2).get(0), of(64, 7)))), inside));
      r.put("VarkaVectorSupport.orValidityBitsAt" + n + "(MemorySegment, long, long)",
          new Rule((s, a) -> {
            VarkaTerm bits = a.get(3).get(0);
            VarkaTerm placed = n >= 8 ? bits
                : shl(and(bits, of(64, (1 << n) - 1)), and(a.get(2).get(0), of(64, 7)));
            return bytes(or(word(a.get(0)), placed), bytes);
          }, inside));
    }
    r.put("VarkaVectorSupport.partialValidityBitsAt(MemorySegment, long, int)",
        new Rule((s, a) -> List.of(and(
            lshr(word(a.get(0)), and(a.get(2).get(0), of(64, 7))), lowBits(a.get(3)))),
            (s, a) -> partialInside(a.get(1), a.get(2), a.get(3)),
            (s, a) -> partialGroup(s, a.get(2), a.get(3))));
    r.put("VarkaVectorSupport.orPartialValidityBitsAt(MemorySegment, long, long, int)",
        new Rule((s, a) -> bytes(or(word(a.get(0)),
            shl(and(a.get(3).get(0), lowBits(a.get(4))), and(a.get(2).get(0), of(64, 7)))),
            s.maskBytes()),
            (s, a) -> partialInside(a.get(1), a.get(2), a.get(4)),
            (s, a) -> partialGroup(s, a.get(2), a.get(4))));

    // The whole batch, seen from one row.
    r.put("VarkaVectorSupport.prepareOutputValidity(long[], long[], int[], String, int)",
        new Rule((s, a) -> prepared(a), (s, a) -> List.of(countsInRange(a)),
            (s, a) -> preparable(a)));
    r.put("VarkaVectorSupport.everyOutputReadsAnAllNullColumn(int[], String, int)",
        new Rule((s, a) -> List.of(all(counted(a.get(1), 0).stream()
            .map(columns -> any(columns.stream()
                .map(c -> eq(a.get(0).get(c), a.get(2).get(0))).toList())).toList()))));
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

  // -------------------------------------------------------------------------------------------
  // Bitmaps.
  // -------------------------------------------------------------------------------------------

  /** Bitmap bytes as a long, the first byte its lowest. */
  private static VarkaTerm word(List<VarkaTerm> bytes) {
    return zeroExtend(concat(reversed(bytes)), 64);
  }

  private static List<VarkaTerm> bytes(VarkaTerm word, int count) {
    return IntStream.range(0, count).mapToObj(k -> extract(word, 8 * k, 8)).toList();
  }

  /** The low {@code rows} bits, for fewer than 64 rows. */
  private static VarkaTerm lowBits(List<VarkaTerm> rows) {
    return sub(shl(of(64, 1), rows.get(0)), of(64, 1));
  }

  /** The bit after a partial group's last, counted from the first bit of the group's bytes. */
  private static VarkaTerm end(List<VarkaTerm> first, List<VarkaTerm> count) {
    return add(and(first.get(0), of(64, 7)), signExtend(count.get(0), 64));
  }

  /** The bytes a partial group's rows are in lie inside the bitmap. */
  private static List<VarkaTerm> partialInside(List<VarkaTerm> size, List<VarkaTerm> first,
      List<VarkaTerm> count) {
    return List.of(le(add(lshr(first.get(0), of(64, 3)),
        bytesOf(end(first, count))), size.get(0)));
  }

  /** The partial group has 1 to the species' rows, in the bytes the rule is given. */
  private static List<VarkaTerm> partialGroup(Shape s, List<VarkaTerm> first,
      List<VarkaTerm> count) {
    VarkaTerm rows = signExtend(count.get(0), 64);
    return List.of(le(of(64, 0), first.get(0)), le(of(64, 1), rows),
        le(rows, of(64, s.lanes())), le(end(first, count), of(64, 8L * s.maskBytes())));
  }

  /** The bytes that hold {@code bits} bits, a term of 64 that is not negative. */
  private static VarkaTerm bytesOf(VarkaTerm bits) {
    return lshr(add(bits, of(64, 7)), of(64, 3));
  }

  // -------------------------------------------------------------------------------------------
  // The driver's plan strings.
  // -------------------------------------------------------------------------------------------

  /** One output's step of a plan and the columns it reads. */
  private record Step(char kind, List<Integer> columns) { }

  private static int at(List<VarkaTerm> string, int k) {
    return ((Const) string.get(k)).value().intValueExact();
  }

  /** Lists of column ordinals from {@code from} on, each after its length. */
  private static List<List<Integer>> counted(List<VarkaTerm> string, int from) {
    var out = new ArrayList<List<Integer>>();
    for (int at = from; at < string.size(); at += 1 + at(string, at)) {
      int first = at + 1;
      out.add(IntStream.range(first, first + at(string, at))
          .mapToObj(k -> at(string, k)).toList());
    }
    return out;
  }

  private static List<Step> steps(List<VarkaTerm> plan) {
    var out = new ArrayList<Step>();
    for (int at = 0; at < plan.size(); ) {
      char kind = (char) at(plan, at++);
      List<Integer> columns = switch (kind) {
        case VarkaVectorSupport.PLAN_ZERO, VarkaVectorSupport.PLAN_ZERO_WORDS,
            VarkaVectorSupport.PLAN_FILL -> List.of();
        case VarkaVectorSupport.PLAN_COPY -> List.of(at(plan, at++));
        case VarkaVectorSupport.PLAN_AND, VarkaVectorSupport.PLAN_OR -> {
          List<Integer> read = counted(plan.subList(at, at + 1 + at(plan, at)), 0).get(0);
          at += 1 + read.size();
          if (read.size() < 2) {
            throw new IllegalArgumentException("a plan step " + kind + " of " + read.size()
                + " columns, where the helper reads two at least");
          }
          yield read;
        }
        default -> throw new IllegalArgumentException("no rule for the plan step " + kind);
      };
      out.add(new Step(kind, columns));
    }
    return out;
  }

  /** The row's bit of each output's bitmap, from (outputs, columns, null counts, plan, n, row). */
  private static List<VarkaTerm> prepared(List<List<VarkaTerm>> a) {
    VarkaTerm n = a.get(4).get(0);
    VarkaTerm rows = signExtend(n, 64);
    VarkaTerm row = a.get(5).get(0);
    var out = new ArrayList<VarkaTerm>();
    for (Step step : steps(a.get(3))) {
      var valid = new ArrayList<VarkaTerm>();
      for (int c : step.columns()) {
        VarkaTerm nulls = a.get(2).get(c);
        valid.add(ite(eq(nulls, of(32, 0)), TRUE, ite(eq(nulls, n), FALSE, a.get(1).get(c))));
      }
      VarkaTerm bit = switch (step.kind()) {
        case VarkaVectorSupport.PLAN_ZERO, VarkaVectorSupport.PLAN_ZERO_WORDS -> FALSE;
        case VarkaVectorSupport.PLAN_OR -> any(valid);
        default -> all(valid);
      };
      out.add(ite(lt(row, written(step, rows)), all(lt(row, rows), bit),
          a.get(0).get(out.size())));
    }
    return out;
  }

  /** The bits a step writes, a multiple of 8 or of 64. */
  private static VarkaTerm written(Step step, VarkaTerm rows) {
    int unit = step.kind() == VarkaVectorSupport.PLAN_ZERO_WORDS ? 64 : 8;
    return and(add(rows, of(64, unit - 1)), of(64, -unit));
  }

  /** The columns a plan reads. */
  private static List<Integer> read(List<Step> steps) {
    return steps.stream().flatMap(step -> step.columns().stream()).distinct().toList();
  }

  /** The helper refuses a null count outside 0 to n. */
  private static VarkaTerm countsInRange(List<List<VarkaTerm>> a) {
    VarkaTerm n = a.get(4).get(0);
    return all(read(steps(a.get(3))).stream()
        .map(c -> all(le(of(32, 0), a.get(2).get(c)), le(a.get(2).get(c), n))).toList());
  }

  /**
   * What the helper trusts its caller for. It works on addresses, so nothing stops it at the end
   * of a bitmap, and it writes one output before it reads the columns of the next.
   */
  private static List<VarkaTerm> preparable(List<List<VarkaTerm>> a) {
    VarkaTerm n = a.get(4).get(0);
    VarkaTerm rows = signExtend(n, 64);
    List<Step> steps = steps(a.get(3));
    var outputs = new ArrayList<Bytes>();
    var fits = new ArrayList<VarkaTerm>();
    for (Step step : steps) {
      int o = outputs.size();
      outputs.add(new Bytes(a.get(6).get(o), lshr(written(step, rows), of(64, 3))));
      fits.add(le(outputs.get(o).size(), a.get(7).get(o)));
    }
    var readable = new ArrayList<VarkaTerm>();
    var kept = new ArrayList<VarkaTerm>();
    for (int c : read(steps)) {
      // A column with no null, or nothing else, needs no bitmap.
      VarkaTerm nulls = a.get(2).get(c);
      VarkaTerm unread = any(eq(nulls, of(32, 0)), eq(nulls, n));
      var column = new Bytes(a.get(8).get(c), bytesOf(rows));
      readable.add(any(unread, le(column.size(), a.get(9).get(c))));
      outputs.forEach(o -> kept.add(any(unread, o.apart(column))));
    }
    var apart = new ArrayList<VarkaTerm>();
    for (int o = 0; o < outputs.size(); o++) {
      outputs.subList(0, o).stream().map(outputs.get(o)::apart).forEach(apart::add);
    }
    // It computes n + 7 as an int.
    return List.of(le(of(32, 0), n), le(n, of(32, Integer.MAX_VALUE - 7)), all(fits),
        all(readable), all(kept), all(apart));
  }

  /** Bytes in memory, by their address and their number, which is not negative. */
  private record Bytes(VarkaTerm at, VarkaTerm size) {
    /** Whether the two share no byte; the distance wraps as an address does. */
    VarkaTerm apart(Bytes other) {
      return any(le(size, sub(other.at, at)), le(other.size, sub(at, other.at)));
    }
  }
}
