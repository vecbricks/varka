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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BinaryOperator;
import java.util.stream.IntStream;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.Vector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorShape;
import jdk.incubator.vector.VectorSpecies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Script;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Var;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Meaning;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Shape;
import org.apache.spark.sql.varka.vector.VarkaVectorSupport;

/**
 * The rules a kernel's proof rests on, against the code they describe (VARKA-684 part 4): every
 * rule of {@link VarkaVectorRules} beside the real Vector API method or {@code VarkaVectorSupport}
 * helper, over int and long lanes at 128, 256 and 512 bits, on boundary and seeded random inputs.
 * A species wider than the host's vectors runs on the API's Java fallback.
 *
 * <p>The solvers are not run here. {@link #theSolversFile} writes {@code rules.smt2}, which holds
 * what each rule prints to the value it computed here, for
 * {@code dev/varka_prove.sh --solver both target/varka-kernel-proofs/rules.smt2}.
 *
 * <p>It uses three species of a lane type, so it runs in a JVM of its own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaVectorRulesSuite {

  private static final int ROUNDS = 200;
  private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
  private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;
  private static final long[] EDGES = {0, 1, -1, 2, Long.MIN_VALUE, Long.MIN_VALUE + 1,
      Long.MAX_VALUE, Long.MAX_VALUE - 1, Integer.MIN_VALUE, Integer.MAX_VALUE};

  private static final List<Shape> SHAPES = IntStream.of(128, 256, 512).boxed()
      .flatMap(bits -> List.of(new Shape(32, bits / 32), new Shape(64, bits / 64)).stream())
      .toList();

  // -------------------------------------------------------------------------------------------
  // One comparison of a rule with the real call.
  // -------------------------------------------------------------------------------------------

  /** Runs a rule beside the real call on inputs it draws from the trial. */
  private interface Check {
    void run(Trial t);
  }

  /** One round: a rule at a shape, the unknowns its operands are, and what differed. */
  private static final class Trial {
    final Rule rule;
    final Shape shape;
    final int round;
    final Random random;
    final Arena arena;
    final String prefix;
    final List<Var> inputs = new ArrayList<>();
    final Map<String, BigInteger> unknowns = new HashMap<>();
    final List<String> wrong = new ArrayList<>();
    /** Whether the call returned, so that what it gives was compared. */
    boolean returned;
    /** Whether each result and requirement of the rule has the value computed for it. */
    final List<VarkaTerm> printed = new ArrayList<>();
    /** Whether each requirement and promise evaluated was false, by its kind and place. */
    final Map<String, Boolean> broken = new LinkedHashMap<>();

    Trial(Rule rule, Shape shape, int round, Random random, Arena arena, String prefix) {
      this.rule = rule;
      this.shape = shape;
      this.round = round;
      this.random = random;
      this.arena = arena;
      this.prefix = prefix;
    }

    /** An operand: an unknown for each value, of {@code width} bits. */
    List<VarkaTerm> operand(int width, long... values) {
      var out = new ArrayList<VarkaTerm>();
      for (long v : values) {
        var unknown = new Var(prefix + "x" + inputs.size(), width);
        inputs.add(unknown);
        unknowns.put(unknown.name(), BigInteger.valueOf(v));
        out.add(unknown);
      }
      return out;
    }

    /** An operand of the shape's own lanes, or one scalar of their width. */
    List<VarkaTerm> lanes(long... values) {
      return operand(shape.laneBits(), values);
    }

    List<VarkaTerm> operand(boolean... values) {
      return operand(0, longs(values));
    }

    private long[] values(List<VarkaTerm> terms) {
      return terms.stream().mapToLong(t -> {
        BigInteger v = t.value(unknowns);
        printed.add(VarkaTerm.eq(t, new VarkaTerm.Const(t.width(), v)));
        return v.longValueExact();
      }).toArray();
    }

    void gives(long[] real, List<List<VarkaTerm>> operands) {
      returned = true;
      conditions().forEach((kind, meaning) -> {
        int evaluated = (int) broken.keySet().stream().filter(k -> k.startsWith(kind)).count();
        if (meaning.of(shape, operands).size() != evaluated) {
          wrong.add(shape + ": the test never evaluates what the rule " + kind);
        }
      });
      long[] ruled = values(rule.gives().of(shape, operands));
      if (!Arrays.equals(real, ruled)) {
        wrong.add(shape + ": the call gives " + Arrays.toString(real) + " and the rule "
            + Arrays.toString(ruled));
      }
    }

    private Map<String, Meaning> conditions() {
      return Map.of("requires", rule.requires(), "promises", rule.promises());
    }

    private boolean met(String kind, List<List<VarkaTerm>> operands) {
      long[] held = values(conditions().get(kind).of(shape, operands));
      for (int k = 0; k < held.length; k++) {
        broken.put(kind + " at " + k, held[k] == 0);
      }
      return Arrays.stream(held).allMatch(v -> v == 1);
    }

    /** Whether the operands keep the rule's promises; the call is not compared when they do not. */
    boolean promised(List<List<VarkaTerm>> operands) {
      return met("promises", operands);
    }

    /** Whether the rule's requirements hold, which must be whether the call returned. */
    void requires(boolean returned, List<List<VarkaTerm>> operands) {
      boolean met = met("requires", operands);
      if (met != returned) {
        wrong.add(shape + ": the call " + (returned ? "returns" : "throws")
            + " and the rule's requirements are " + (met ? "met" : "not met") + " at " + unknowns);
      }
    }

    /** Nothing changed but the {@code count} bytes from {@code from}. */
    void untouched(byte[] before, byte[] after, long from, int count) {
      for (int k = 0; k < after.length; k++) {
        if ((k < from || k >= from + count) && after[k] != before[k]) {
          wrong.add(shape + ": the call at byte " + from + " wrote byte " + k);
        }
      }
    }

    private long fit(long v) {
      return shape.laneBits() == 32 ? (int) v : v;
    }

    long draw() {
      return fit(random.nextBoolean() ? random.nextLong() : EDGES[random.nextInt(EDGES.length)]);
    }

    /** An offset or a row far outside any segment, where a sum or a cut to an int can wrap. */
    long drawFar() {
      long[] far = {Long.MIN_VALUE, Long.MAX_VALUE, 1L << 32, 1L << 35};
      return far[random.nextInt(far.length)] + random.nextInt(-70, 70);
    }

    int drawInt(int... edges) {
      return random.nextBoolean() ? random.nextInt() : edges[random.nextInt(edges.length)];
    }

    long[] drawLanes() {
      return IntStream.range(0, shape.lanes()).mapToLong(j -> draw()).toArray();
    }

    /** The lane in which {@link #drawPair} puts the round's pair of edges. */
    int edgeLane() {
      return round % shape.lanes();
    }

    /**
     * Two vectors' lanes, about a third of them equal. Over the first rounds one lane goes
     * through every pair of edges.
     */
    long[][] drawPair() {
      long[] a = drawLanes();
      long[] b = Arrays.stream(a).map(x -> random.nextInt(3) == 0 ? x : draw()).toArray();
      if (round < EDGES.length * EDGES.length) {
        a[edgeLane()] = fit(EDGES[round / EDGES.length]);
        b[edgeLane()] = fit(EDGES[round % EDGES.length]);
      }
      return new long[][] {a, b};
    }

    boolean[] drawMask() {
      int kind = random.nextInt(8);
      var out = new boolean[shape.lanes()];
      for (int j = 0; j < out.length; j++) {
        out[j] = kind == 0 || kind > 1 && random.nextBoolean();
      }
      return out;
    }

    MemorySegment drawBytes(long size) {
      MemorySegment out = arena.allocate(size);
      for (long k = 0; k < size; k++) {
        out.set(BYTE, k, (byte) random.nextInt());
      }
      return out;
    }

    VectorSpecies<?> species() {
      return shape.laneBits() == 64 ? longSpecies() : intSpecies();
    }

    Vector<?> vector(long[] lanes) {
      return shape.laneBits() == 64 ? LongVector.fromArray(longSpecies(), lanes, 0)
          : IntVector.fromArray(intSpecies(),
              Arrays.stream(lanes).mapToInt(Math::toIntExact).toArray(), 0);
    }

    VectorMask<?> mask(boolean[] lanes) {
      return VectorMask.fromArray(species(), lanes, 0);
    }

    VectorSpecies<Integer> intSpecies() {
      return VectorSpecies.of(int.class, VectorShape.forBitSize(32 * shape.lanes()));
    }

    VectorSpecies<Long> longSpecies() {
      return VectorSpecies.of(long.class, VectorShape.forBitSize(64 * shape.lanes()));
    }
  }

  private static long[] longs(boolean... values) {
    return IntStream.range(0, values.length).mapToLong(j -> values[j] ? 1 : 0).toArray();
  }

  /** The values of a mask, read lane by lane and not through {@code toLong}, itself a rule. */
  private static long[] longs(VectorMask<?> mask) {
    return longs(mask.toArray());
  }

  private static boolean returns(Runnable call) {
    try {
      call.run();
      return true;
    } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
      return false;
    }
  }

  // -------------------------------------------------------------------------------------------
  // The checks, one a rule.
  // -------------------------------------------------------------------------------------------

  private static final Map<String, Check> CHECKS = checks();

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Map<String, Check> checks() {
    var c = new LinkedHashMap<String, Check>();
    c.put("Vector.broadcast(VectorSpecies, long)", t -> {
      long x = t.draw();
      Vector<?> v = t.shape.laneBits() == 64 ? LongVector.broadcast(t.longSpecies(), x)
          : IntVector.broadcast(t.intSpecies(), (int) x);
      t.gives(v.toLongArray(), List.of(t.lanes(x)));
    });
    c.put("Vector.add(Vector)", vectors((a, b) -> a.add(b)));
    c.put("Vector.add(long)", t -> {
      long[][] ab = t.drawPair();
      long[] a = ab[0];
      long b = ab[1][t.edgeLane()];
      Vector<?> sum = t.vector(a) instanceof IntVector v ? v.add((int) b)
          : ((LongVector) t.vector(a)).add(b);
      t.gives(sum.toLongArray(), List.of(t.lanes(a), t.lanes(b)));
    });
    c.put("Vector.min(Vector)", vectors((a, b) -> a.min(b)));
    c.put("Vector.max(Vector)", vectors((a, b) -> a.max(b)));
    c.put("Vector.lanewise(AND, Vector)",
        vectors((a, b) -> a.lanewise(VectorOperators.AND, b)));
    c.put("Vector.lanewise(OR, Vector)",
        vectors((a, b) -> a.lanewise(VectorOperators.OR, b)));
    c.put("Vector.lanewise(XOR, Vector)",
        vectors((a, b) -> a.lanewise(VectorOperators.XOR, b)));
    c.put("Vector.compare(LT, long)", compareScalar(VectorOperators.LT));
    c.put("Vector.compare(LE, long)", compareScalar(VectorOperators.LE));
    c.put("Vector.compare(GT, long)", compareScalar(VectorOperators.GT));
    c.put("Vector.compare(GE, long)", compareScalar(VectorOperators.GE));
    c.put("Vector.compare(LT, Vector)", compareVectors(VectorOperators.LT));
    c.put("Vector.compare(GT, Vector)", compareVectors(VectorOperators.GT));
    c.put("Vector.compare(GE, Vector)", compareVectors(VectorOperators.GE));
    c.put("Vector.blend(Vector, VectorMask)", t -> {
      long[] a = t.drawLanes();
      long[] b = t.drawLanes();
      boolean[] m = t.drawMask();
      Vector blended = ((Vector) t.vector(a)).blend(t.vector(b), t.mask(m));
      t.gives(blended.toLongArray(), List.of(t.lanes(a), t.lanes(b), t.operand(m)));
    });
    c.put("Vector.blend(long, VectorMask)", t -> {
      long[] a = t.drawLanes();
      long b = t.draw();
      boolean[] m = t.drawMask();
      Vector<?> blended = t.vector(a) instanceof IntVector v
          ? v.blend((int) b, (VectorMask) t.mask(m))
          : ((LongVector) t.vector(a)).blend(b, (VectorMask) t.mask(m));
      t.gives(blended.toLongArray(), List.of(t.lanes(a), t.lanes(b), t.operand(m)));
    });
    c.put("VectorMask.and(VectorMask)", masks((a, b) -> a.and(b)));
    c.put("VectorMask.or(VectorMask)", masks((a, b) -> a.or(b)));
    c.put("VectorMask.anyTrue()", t -> {
      boolean[] m = t.drawMask();
      t.gives(longs(t.mask(m).anyTrue()), List.of(t.operand(m)));
    });
    c.put("VectorMask.toLong()", t -> {
      boolean[] m = t.drawMask();
      t.gives(new long[] {t.mask(m).toLong()}, List.of(t.operand(m)));
    });
    c.put("VectorMask.fromLong(VectorSpecies, long)", t -> {
      long word = t.draw();
      t.gives(longs(VectorMask.fromLong(t.species(), word)), List.of(t.operand(64, word)));
    });
    c.put("VectorSpecies.loopBound(int)", t -> {
      int n = t.drawInt(0, 1, 15, 16, 17, -1, Integer.MAX_VALUE, Integer.MIN_VALUE);
      t.gives(new long[] {t.species().loopBound(n)}, List.of(t.operand(32, n)));
    });
    c.put("VectorSpecies.indexInRange(int, int)", t -> {
      // Every pair of these edges, a negative offset among them, then offsets near the limit.
      int[] edges = {0, 1, 5, 16, 100, Integer.MAX_VALUE - 1, Integer.MAX_VALUE, -3,
          Integer.MIN_VALUE};
      boolean edge = t.round < edges.length * edges.length;
      int limit = edge ? edges[t.round / edges.length] : t.random.nextInt(Integer.MAX_VALUE);
      int offset = edge ? edges[t.round % edges.length] : Math.max(0, limit - t.random.nextInt(20));
      var operands = List.of(t.operand(32, offset), t.operand(32, limit));
      if (t.promised(operands)) {
        t.gives(longs(t.species().indexInRange(offset, limit)), operands);
      }
    });
    c.put("Vector.fromMemorySegment(VectorSpecies, MemorySegment, long, ByteOrder)",
        data(false, false));
    c.put("Vector.fromMemorySegment(VectorSpecies, MemorySegment, long, ByteOrder, VectorMask)",
        data(false, true));
    c.put("Vector.intoMemorySegment(MemorySegment, long, ByteOrder)", data(true, false));
    c.put("Vector.intoMemorySegment(MemorySegment, long, ByteOrder, VectorMask)",
        data(true, true));
    c.put("VarkaVectorSupport.ofAddress(long, long)", t -> {
      long address = t.drawBytes(16).address();
      long size = t.random.nextInt(19) - 2;
      var operands = List.of(t.operand(64, address), t.operand(64, size));
      boolean returned = returns(() -> VarkaVectorSupport.ofAddress(address, size));
      t.requires(returned, operands);
      if (returned) {
        MemorySegment s = VarkaVectorSupport.ofAddress(address, size);
        t.gives(new long[] {s.address(), s.byteSize()}, operands);
      }
    });
    Map.<Integer, Access>of(2, (m, row, bits, rows) -> VarkaVectorSupport.validityBitsAt2(m, row),
        4, (m, row, bits, rows) -> VarkaVectorSupport.validityBitsAt4(m, row),
        8, (m, row, bits, rows) -> VarkaVectorSupport.validityBitsAt8(m, row),
        16, (m, row, bits, rows) -> VarkaVectorSupport.validityBitsAt16(m, row))
        .forEach((n, call) -> c.put("VarkaVectorSupport.validityBitsAt" + n
            + "(MemorySegment, long)", group(n, false, call)));
    Map.<Integer, Write>of(2, VarkaVectorSupport::orValidityBitsAt2,
        4, VarkaVectorSupport::orValidityBitsAt4, 8, VarkaVectorSupport::orValidityBitsAt8,
        16, VarkaVectorSupport::orValidityBitsAt16)
        .forEach((n, call) -> c.put("VarkaVectorSupport.orValidityBitsAt" + n
            + "(MemorySegment, long, long)", group(n, true, writing(call))));
    c.put("VarkaVectorSupport.partialValidityBitsAt(MemorySegment, long, int)",
        group(0, false, (m, row, bits, rows) ->
            VarkaVectorSupport.partialValidityBitsAt(m, row, rows)));
    c.put("VarkaVectorSupport.orPartialValidityBitsAt(MemorySegment, long, long, int)",
        group(0, true, (m, row, bits, rows) -> {
          VarkaVectorSupport.orPartialValidityBitsAt(m, row, bits, rows);
          return 0;
        }));
    c.put("VarkaVectorSupport.prepareOutputValidity(long[], long[], int[], String, int)",
        VarkaVectorRulesSuite::prepare);
    c.put("VarkaVectorSupport.everyOutputReadsAnAllNullColumn(int[], String, int)", t -> {
      int n = 1 + t.random.nextInt(3);
      int[] nulls = t.random.ints(3, 0, n + 1).toArray();
      var columns = new StringBuilder();
      for (int o = t.random.nextInt(4); o > 0; o--) {
        columns.append(ordinals(t, 1 + t.random.nextInt(3)));
      }
      t.gives(longs(VarkaVectorSupport.everyOutputReadsAnAllNullColumn(nulls,
          columns.toString(), n)), List.of(t.operand(32, widen(nulls)), chars(columns),
          t.operand(32, n)));
    });
    return c;
  }

  @SuppressWarnings("rawtypes")
  private static Check vectors(BinaryOperator<Vector> call) {
    return t -> {
      long[][] ab = t.drawPair();
      t.gives(call.apply(t.vector(ab[0]), t.vector(ab[1])).toLongArray(),
          List.of(t.lanes(ab[0]), t.lanes(ab[1])));
    };
  }

  @SuppressWarnings("rawtypes")
  private static Check masks(BinaryOperator<VectorMask> call) {
    return t -> {
      boolean[] a = t.drawMask();
      boolean[] b = t.drawMask();
      t.gives(longs(call.apply(t.mask(a), t.mask(b))), List.of(t.operand(a), t.operand(b)));
    };
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Check compareVectors(VectorOperators.Comparison op) {
    return t -> {
      long[][] ab = t.drawPair();
      t.gives(longs(((Vector) t.vector(ab[0])).compare(op, t.vector(ab[1]))),
          List.of(t.lanes(ab[0]), t.lanes(ab[1])));
    };
  }

  private static Check compareScalar(VectorOperators.Comparison op) {
    return t -> {
      long[][] ab = t.drawPair();
      long[] a = ab[0];
      long b = ab[1][t.edgeLane()];
      VectorMask<?> m = t.vector(a) instanceof IntVector v ? v.compare(op, (int) b)
          : ((LongVector) t.vector(a)).compare(op, b);
      t.gives(longs(m), List.of(t.lanes(a), t.lanes(b)));
    };
  }

  /**
   * A load or a store, masked or not: at an offset that can leave the segment at either end, by a
   * little or by far, for the requirement, and inside it for the lanes. A store is held to every
   * byte of the segment.
   */
  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Check data(boolean store, boolean masked) {
    return t -> {
      int span = t.shape.lanes() * t.shape.laneBits() / 8;
      MemorySegment m = t.drawBytes(2L * span + t.random.nextInt(3));
      boolean[] set = t.drawMask();
      long[] lanes = t.drawLanes();
      long offset = t.random.nextInt(5) == 0 ? t.drawFar()
          : t.random.nextLong(-span - 1L, m.byteSize() + 2);
      Vector v = t.vector(lanes);
      byte[] before = m.toArray(BYTE);
      var loaded = new Vector[1];
      boolean returned = returns(() -> {
        if (store && masked) {
          v.intoMemorySegment(m, offset, LE, t.mask(set));
        } else if (store) {
          v.intoMemorySegment(m, offset, LE);
        } else {
          loaded[0] = load(t, m, offset, masked ? t.mask(set) : null);
        }
      });
      var operands = new ArrayList<List<VarkaTerm>>();
      if (store) {
        operands.add(t.lanes(lanes));
      }
      operands.add(t.lanes(held(t, before, offset)));
      operands.add(t.operand(64, m.byteSize()));
      operands.add(t.operand(64, offset));
      if (masked) {
        operands.add(t.operand(set));
      }
      t.requires(returned, operands);
      byte[] after = m.toArray(BYTE);
      if (returned) {
        t.gives(store ? held(t, after, offset) : loaded[0].toLongArray(), operands);
        t.untouched(before, after, offset, store ? span : 0);
      }
    };
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Vector<?> load(Trial t, MemorySegment m, long offset, VectorMask mask) {
    if (t.shape.laneBits() == 64) {
      return mask == null ? LongVector.fromMemorySegment(t.longSpecies(), m, offset, LE)
          : LongVector.fromMemorySegment(t.longSpecies(), m, offset, LE, mask);
    }
    return mask == null ? IntVector.fromMemorySegment(t.intSpecies(), m, offset, LE)
        : IntVector.fromMemorySegment(t.intSpecies(), m, offset, LE, mask);
  }

  /** The little-endian lanes at {@code offset}, and 77 for one that is not all inside. */
  private static long[] held(Trial t, byte[] from, long offset) {
    int bytes = t.shape.laneBits() / 8;
    return IntStream.range(0, t.shape.lanes()).mapToLong(j -> {
      long at = offset + (long) j * bytes;
      if (at < 0 || at > from.length - bytes) {
        return 77;
      }
      long v = 0;
      for (int k = bytes - 1; k >= 0; k--) {
        v = v << 8 | from[(int) at + k] & 0xFF;
      }
      return bytes == 4 ? (int) v : v;
    }).toArray();
  }

  /** A helper of one group; a write returns 0, and only the partial helpers use {@code rows}. */
  private interface Access {
    long at(MemorySegment validity, long row, long bits, int rows);
  }

  private interface Write {
    void at(MemorySegment validity, long row, long bits);
  }

  /**
   * A bitmap, and a group of it that can lie outside, by a little or by far. Most start at a
   * multiple of the lanes, as a kernel's do. A partial group can have a row too many or none.
   */
  private record Group(MemorySegment bitmap, long row, int rows, int bytes) {
    static Group draw(Trial t, int lanes) {
      MemorySegment m = t.drawBytes(1 + t.random.nextInt(6));
      int width = t.shape.lanes();
      long row = switch (t.random.nextInt(5)) {
        case 0 -> t.drawFar();
        case 1 -> t.random.nextInt(-9, (int) (8 * m.byteSize()) + 9);
        default -> (long) width * t.random.nextInt((int) (8 * m.byteSize()) / width + 2);
      };
      int rows = lanes == 0 ? t.random.nextInt(width + 2) : lanes;
      return new Group(m, row, rows, t.shape.maskBytes());
    }

    /** The group's bytes in {@code bitmap}, with 77 for one past its end. */
    long[] of(byte[] from) {
      return IntStream.range(0, bytes).mapToLong(
          k -> (row >>> 3) + k < from.length ? from[(int) (row >>> 3) + k] : 77).toArray();
    }
  }

  private static Access writing(Write call) {
    return (m, row, bits, rows) -> {
      call.at(m, row, bits);
      return 0;
    };
  }

  /**
   * A read or a write of a group's validity, a write held to every byte of the bitmap;
   * {@code lanes} is the width the helper is for, 0 for the partial ones.
   */
  private static Check group(int lanes, boolean write, Access call) {
    return t -> {
      if (lanes != 0 && lanes != t.shape.lanes()) {
        return;
      }
      var g = Group.draw(t, lanes);
      long bits = t.random.nextLong();
      byte[] before = g.bitmap().toArray(BYTE);
      var operands = new ArrayList<>(List.of(t.operand(8, g.of(before)),
          t.operand(64, before.length), t.operand(64, g.row())));
      if (write) {
        operands.add(t.operand(64, bits));
      }
      if (lanes == 0) {
        operands.add(t.operand(32, g.rows()));
      }
      if (!t.promised(operands)) {
        return;
      }
      var read = new long[1];
      boolean returned =
          returns(() -> read[0] = call.at(g.bitmap(), g.row(), bits, g.rows()));
      t.requires(returned, operands);
      if (returned) {
        byte[] after = g.bitmap().toArray(BYTE);
        t.gives(write ? g.of(after) : read, operands);
        t.untouched(before, after, g.row() / 8, write ? g.bytes() : 0);
      }
    };
  }

  private static long[] widen(int... values) {
    return Arrays.stream(values).asLongStream().toArray();
  }

  /** A string as a rule reads it: its characters, as constants. */
  private static List<VarkaTerm> chars(CharSequence s) {
    return s.chars().mapToObj(ch -> VarkaTerm.of(16, ch)).toList();
  }

  /** {@code count} ordinals of three columns, after their count, as the plan strings hold them. */
  private static String ordinals(Trial t, int count) {
    var out = new StringBuilder().append((char) count);
    t.random.ints(count, 0, 3).forEach(c -> out.append((char) c));
    return out.toString();
  }

  /**
   * The driver's preparation of the outputs' bitmaps: every plan step, over columns with no null,
   * some and all, held to every bit of each output's buffer, eight bytes past the bitmap included.
   * Some rounds break a promise: a number of rows no batch has, a bitmap that is too short, or an
   * output in another bitmap's place.
   */
  private static void prepare(Trial t) {
    int[] lengths = {0, 1, 2, 7, 8, 9, 15, 16, 17, 63, 64, 65, 100};
    int[] never = {-1, Integer.MIN_VALUE, Integer.MAX_VALUE - 6, Integer.MAX_VALUE};
    int length = lengths[t.random.nextInt(lengths.length)];
    int n = t.random.nextInt(10) == 0 ? never[t.random.nextInt(never.length)] : length;
    int size = (length + 63) / 64 * 8 + 8;
    var columns = new MemorySegment[3];
    int[] nulls = new int[3];
    for (int c = 0; c < 3; c++) {
      columns[c] = t.drawBytes(size);
      nulls[c] = switch (t.random.nextInt(3)) {
        case 0 -> 0;
        case 1 -> length;
        default -> t.random.nextInt(length + 1);
      };
    }
    if (t.random.nextInt(8) == 0) {
      nulls[t.random.nextInt(3)] = t.random.nextBoolean() ? -1 : length + 1;
    }
    var plan = new StringBuilder();
    int outputs = 1 + t.random.nextInt(3);
    for (int o = 0; o < outputs; o++) {
      char step = "zZfc&|".charAt(t.random.nextInt(6));
      plan.append(step).append(switch (step) {
        case 'c' -> String.valueOf((char) t.random.nextInt(3));
        case '&', '|' -> ordinals(t, 2 + t.random.nextInt(2));
        default -> "";
      });
    }
    var written = new MemorySegment[outputs];
    Arrays.setAll(written, o -> t.drawBytes(size));
    if (t.random.nextInt(6) == 0) {
      written[0] = t.random.nextBoolean() ? columns[t.random.nextInt(3)] : written[outputs - 1];
    }
    byte[][] before = Arrays.stream(written).map(m -> m.toArray(BYTE)).toArray(byte[][]::new);
    // A column with no null or nothing else has no bitmap, and its address is 0.
    long[] sources = IntStream.range(0, 3).mapToLong(
        c -> nulls[c] == 0 || nulls[c] == n ? 0L : columns[c].address()).toArray();
    long[] targets = Arrays.stream(written).mapToLong(MemorySegment::address).toArray();
    var counts = t.operand(32, widen(nulls));
    var rows = t.operand(32, n);
    var memory = List.of(t.operand(64, targets), t.operand(64, sizes(t, outputs, size)),
        t.operand(64, sources), t.operand(64, sizes(t, 3, size)));
    boolean returned = false;
    for (int r = 0; r < 8 * size; r++) {
      int row = r;
      boolean[] was = new boolean[outputs];
      boolean[] read = new boolean[3];
      for (int o = 0; o < outputs; o++) {
        was[o] = (before[o][r / 8] >> r % 8 & 1) != 0;
      }
      for (int c = 0; c < 3; c++) {
        read[c] = (columns[c].get(BYTE, row / 8) >> row % 8 & 1) != 0;
      }
      var operands = new ArrayList<>(List.of(t.operand(was), t.operand(read), counts,
          chars(plan), rows, t.operand(64, row)));
      operands.addAll(memory);
      if (r == 0) {
        if (!t.promised(operands)) {
          return;
        }
        returned = returns(() -> VarkaVectorSupport.prepareOutputValidity(targets, sources,
            nulls, plan.toString(), n));
        t.requires(returned, operands);
      }
      if (!returned) {
        return;
      }
      boolean[] is = new boolean[outputs];
      for (int o = 0; o < outputs; o++) {
        is[o] = (written[o].get(BYTE, r / 8) >> r % 8 & 1) != 0;
      }
      t.gives(longs(is), operands);
    }
  }

  /** Bitmaps' sizes: {@code size}, or now and then a shorter one. */
  private static long[] sizes(Trial t, int count, int size) {
    return IntStream.range(0, count)
        .mapToLong(k -> t.random.nextInt(12) == 0 ? t.random.nextInt(size) : size).toArray();
  }

  // -------------------------------------------------------------------------------------------
  // The tests.
  // -------------------------------------------------------------------------------------------

  /**
   * What differs between {@code rule} and the call named {@code call} over {@code rounds}. A
   * requirement that no round breaks counts too, since its bound was then not tried.
   */
  private static List<String> differences(String call, Rule rule, Shape shape, int rounds) {
    var random = random(call, shape);
    var wrong = new ArrayList<String>();
    var broken = new LinkedHashMap<String, Boolean>();
    for (int k = 0; k < rounds; k++) {
      try (Arena arena = Arena.ofConfined()) {
        var trial = new Trial(rule, shape, k, random, arena, "");
        CHECKS.get(call).run(trial);
        wrong.addAll(trial.wrong);
        trial.broken.forEach((condition, b) -> broken.merge(condition, b, Boolean::logicalOr));
      }
    }
    broken.forEach((condition, b) -> {
      if (!b) {
        wrong.add(shape + ": no round breaks what the rule " + condition);
      }
    });
    return wrong;
  }

  /** Seeded by the rule and the shape, so that each has inputs of its own. */
  private static Random random(String call, Shape shape) {
    return new Random(31L * (31L * call.hashCode() + shape.laneBits()) + shape.lanes());
  }

  private static void holds(String prefix) {
    var wrong = new ArrayList<String>();
    VarkaVectorRules.RULES.forEach((call, rule) -> {
      if (call.startsWith(prefix)) {
        for (Shape shape : SHAPES) {
          differences(call, rule, shape, ROUNDS).stream().limit(3)
              .forEach(d -> wrong.add(call + " at " + d));
        }
      }
    });
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  @Test
  @DisplayName("every rule has a test and is named as a call of a real method is")
  void everyRuleIsTested() {
    assertEquals(VarkaVectorRules.RULES.keySet(), CHECKS.keySet());
    var calls = new HashSet<String>();
    for (Class<?> owner : List.of(IntVector.class, LongVector.class, VectorMask.class,
        VectorSpecies.class, VarkaVectorSupport.class)) {
      for (Method m : owner.getMethods()) {
        for (String operator : List.of("AND", "OR", "XOR", "LT", "LE", "GT", "GE")) {
          calls.add(VarkaVectorRules.call(owner.describeConstable().get(), m.getName(),
              MethodType.methodType(m.getReturnType(), m.getParameterTypes())
                  .describeConstable().get(), operator));
        }
      }
    }
    var unknown = new HashSet<>(VarkaVectorRules.RULES.keySet());
    unknown.removeAll(calls);
    assertEquals(new HashSet<String>(), unknown);
  }

  @Test
  @DisplayName("a call with no rule is refused by its name")
  void noRule() {
    var e = assertThrows(IllegalArgumentException.class,
        () -> VarkaVectorRules.rule("Vector.mul(Vector)"));
    assertEquals("no rule for Vector.mul(Vector)", e.getMessage());
  }

  @Test
  @DisplayName("the vector rules give what the int and long vectors give at three widths")
  void vectorRules() {
    holds("Vector.");
  }

  @Test
  @DisplayName("the mask and species rules give what the Vector API gives at three widths")
  void maskRules() {
    holds("VectorMask.");
    holds("VectorSpecies.");
  }

  @Test
  @DisplayName("the validity rules give what VarkaVectorSupport writes and reads")
  void validityRules() {
    holds("VarkaVectorSupport.");
  }

  private static void caught(String call, Rule broken, Shape... at) {
    for (Shape shape : at) {
      assertFalse(differences(call, broken, shape, ROUNDS).isEmpty(),
          "a broken rule for " + call + " passes its test at " + shape);
    }
  }

  @Test
  @DisplayName("a rule broken on purpose fails its test: lane order, GE for GT, a whole byte")
  void brokenRulesFail() {
    Shape[] every = SHAPES.toArray(Shape[]::new);
    caught("VectorMask.fromLong(VectorSpecies, long)", new Rule((s, a) ->
        IntStream.range(0, s.lanes())
            .mapToObj(j -> VarkaTerm.bit(a.get(0).get(0), s.lanes() - 1 - j)).toList()), every);
    var ge = VarkaVectorRules.lanewise((x, y) -> VarkaTerm.le(y, x));
    caught("Vector.compare(GT, Vector)", ge, every);
    caught("Vector.compare(GT, long)", ge, every);
    for (Shape shape : List.of(new Shape(64, 2), new Shape(32, 4))) {
      String call = "VarkaVectorSupport.orValidityBitsAt" + shape.lanes()
          + "(MemorySegment, long, long)";
      Rule real = VarkaVectorRules.rule(call);
      // The group's own bits as the rule places them, over a byte that held nothing.
      caught(call, new Rule((s, a) -> {
        var cleared = new ArrayList<>(a);
        cleared.set(0, List.of(VarkaTerm.of(8, 0)));
        return real.gives().of(s, cleared);
      }, real.requires()), shape);
    }
  }

  @Test
  @DisplayName("a requirement or promise that a rule's test does not evaluate, or break, fails it")
  void everyRequirementIsTested() {
    var at = new Shape(64, 2);
    Meaning always = (s, a) -> List.of(VarkaTerm.TRUE);
    Meaning none = (s, a) -> List.of();
    String call = "Vector.add(Vector)";
    var add = VarkaVectorRules.rule(call).gives();
    for (Rule rule : List.of(new Rule(add, always), new Rule(add, none, always))) {
      assertTrue(differences(call, rule, at, 1).get(0).contains("never evaluates"));
    }
    call = "VectorSpecies.indexInRange(int, int)";
    var index = VarkaVectorRules.rule(call);
    assertEquals(List.of(), differences(call, index, at, ROUNDS));
    assertEquals(List.of(at + ": no round breaks what the rule promises at 1"),
        differences(call, new Rule(index.gives(), none, (s, a) ->
            List.of(index.promises().of(s, a).get(0), VarkaTerm.TRUE)), at, ROUNDS));
  }

  /** Whether requirement or promise {@code k} of a rule holds, the requirements first. */
  private static boolean holds(String call, Shape shape, int k, List<List<VarkaTerm>> operands) {
    Rule rule = VarkaVectorRules.rule(call);
    var all = new ArrayList<>(rule.requires().of(shape, operands));
    all.addAll(rule.promises().of(shape, operands));
    return all.get(k).equals(VarkaTerm.TRUE);
  }

  private static List<VarkaTerm> constants(int width, long... values) {
    return Arrays.stream(values).mapToObj(v -> VarkaTerm.of(width, v)).toList();
  }

  @Test
  @DisplayName("each bound of a partial group holds at its last value and not one further")
  void partialBounds() {
    var bitmap = constants(8, 0, 0);
    for (Shape s : SHAPES) {
      int lanes = s.lanes();
      int bits = 8 * s.maskBytes();
      // The bound, then the bitmap's size, the first row and the rows, inside it and outside.
      long[][] bounds = {{0, 8 + s.maskBytes(), 64, lanes, 7 + s.maskBytes(), 64, lanes},
          {1, 9, 0, 1, 9, -1, 1}, {2, 9, 0, 1, 9, 0, 0}, {3, 9, 0, lanes, 9, 0, lanes + 1},
          {4, 9, bits - lanes, lanes, 9, bits - lanes + 1, lanes}};
      for (long[] b : bounds) {
        for (int side = 0; side < 2; side++) {
          var size = constants(64, b[1 + 3 * side]);
          var row = constants(64, b[2 + 3 * side]);
          var rows = constants(32, b[3 + 3 * side]);
          String what = "bound " + b[0] + " at " + s;
          assertEquals(side == 0, holds("VarkaVectorSupport.partialValidityBitsAt("
              + "MemorySegment, long, int)", s, (int) b[0], List.of(bitmap, size, row, rows)),
              what);
          assertEquals(side == 0, holds("VarkaVectorSupport.orPartialValidityBitsAt("
              + "MemorySegment, long, long, int)", s, (int) b[0],
              List.of(bitmap, size, row, constants(64, 0), rows)), what);
        }
      }
    }
  }

  private static final String PREPARE =
      "VarkaVectorSupport.prepareOutputValidity(long[], long[], int[], String, int)";

  /** Two outputs, a copy of column 0 and a fill to a whole word, and what surrounds them. */
  private static List<List<VarkaTerm>> twoOutputs(long nulls, long n, long[] at, long[] sizes,
      long column, long columnSize) {
    return List.of(constants(0, 0, 0), constants(0, 1), constants(32, nulls), chars("c\0Z"),
        constants(32, n), constants(64, 0), constants(64, at), constants(64, sizes),
        constants(64, column), constants(64, columnSize));
  }

  @Test
  @DisplayName("each bound of the outputs' preparation holds at its last value and not further")
  void prepareBounds() {
    var s = new Shape(64, 2);
    long most = Integer.MAX_VALUE - 7;
    long huge = 1L << 40;
    // At 9 rows the copy writes 2 bytes and reads 2, and the second output is cleared by 8.
    long[] at = {100, 200};
    long[] sizes = {2, 8};
    long[] big = {huge, huge};
    long[] wide = {0, huge};
    record Bound(int k, List<List<VarkaTerm>> inside, List<List<VarkaTerm>> outside) { }
    var good = twoOutputs(3, 9, at, sizes, 300, 2);
    for (int k = 0; k < 7; k++) {
      assertTrue(holds(PREPARE, s, k, good), "bound " + k);
    }
    for (Bound b : List.of(
        new Bound(0, twoOutputs(0, 9, at, sizes, 300, 2), twoOutputs(-1, 9, at, sizes, 300, 2)),
        new Bound(0, twoOutputs(9, 9, at, sizes, 300, 2), twoOutputs(10, 9, at, sizes, 300, 2)),
        new Bound(1, twoOutputs(0, 0, at, sizes, 300, 2), twoOutputs(0, -1, at, sizes, 300, 2)),
        new Bound(2, twoOutputs(0, most, wide, big, 0, 0),
            twoOutputs(0, most + 1, wide, big, 0, 0)),
        new Bound(3, good, twoOutputs(3, 9, at, new long[] {1, 8}, 300, 2)),
        new Bound(3, good, twoOutputs(3, 9, at, new long[] {2, 7}, 300, 2)),
        new Bound(4, good, twoOutputs(3, 9, at, sizes, 300, 1)),
        new Bound(5, twoOutputs(3, 9, at, sizes, 98, 2), twoOutputs(3, 9, at, sizes, 99, 2)),
        new Bound(5, twoOutputs(3, 9, at, sizes, 102, 2), twoOutputs(3, 9, at, sizes, 101, 2)),
        new Bound(5, twoOutputs(3, 9, at, sizes, 208, 2), twoOutputs(3, 9, at, sizes, 207, 2)),
        new Bound(6, twoOutputs(3, 9, new long[] {100, 102}, sizes, 300, 2),
            twoOutputs(3, 9, new long[] {100, 101}, sizes, 300, 2)),
        new Bound(6, twoOutputs(3, 9, new long[] {108, 100}, sizes, 300, 2),
            twoOutputs(3, 9, new long[] {107, 100}, sizes, 300, 2)))) {
      assertTrue(holds(PREPARE, s, b.k(), b.inside()), () -> "inside bound " + b);
      assertFalse(holds(PREPARE, s, b.k(), b.outside()), () -> "outside bound " + b);
    }
  }

  @Test
  @DisplayName("an output over the bitmap a later output copies breaks a promise and the answer")
  void overlappingOutput() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment column = arena.allocate(8);
      MemorySegment copy = arena.allocate(8);
      column.set(BYTE, 0, (byte) 1);
      long[] at = {column.address(), copy.address()};
      VarkaVectorSupport.prepareOutputValidity(at, new long[] {column.address()},
          new int[] {7}, "zc\0", 8);
      var operands = List.of(constants(0, 1, 0), constants(0, 1), constants(32, 7),
          chars("zc\0"), constants(32, 8), constants(64, 0), constants(64, at),
          constants(64, 8, 8), constants(64, column.address()), constants(64, 8));
      var s = new Shape(64, 2);
      // Row 0 is valid in the column, and the first output cleared it before it was copied.
      assertEquals(VarkaTerm.TRUE,
          VarkaVectorRules.rule(PREPARE).gives().of(s, operands).get(1));
      assertEquals(0, copy.get(BYTE, 0));
      for (int k = 0; k < 7; k++) {
        assertEquals(k != 5, holds(PREPARE, s, k, operands), "bound " + k);
      }
    }
  }

  /** The first round in which the call returned, or null where none did. */
  private static Trial firstReturned(String call, Rule rule, Shape shape, String prefix) {
    var random = random(call, shape);
    for (int k = 0; k < ROUNDS; k++) {
      try (Arena arena = Arena.ofConfined()) {
        var trial = new Trial(rule, shape, k, random, arena, prefix);
        CHECKS.get(call).run(trial);
        if (trial.returned) {
          return trial;
        }
      }
    }
    return null;
  }

  /**
   * The text beside the value, for the solvers: each rule at each shape on the first inputs its
   * call returns for, where no value but the one computed here may be possible.
   */
  @Test
  @DisplayName("the file that holds each rule's text to its value under the solvers is written")
  void theSolversFile() throws IOException {
    var script = new Script();
    var checked = new HashSet<String>();
    VarkaVectorRules.RULES.forEach((call, rule) -> {
      int number = checked.size();
      for (Shape shape : SHAPES) {
        Trial trial = firstReturned(call, rule, shape,
            "r" + number + "s" + SHAPES.indexOf(shape) + ".");
        if (trial == null) {
          continue;
        }
        var inputs = VarkaTerm.all(trial.inputs.stream().map(x -> VarkaTerm.eq(x,
            new VarkaTerm.Const(x.width(), trial.unknowns.get(x.name())))).toList());
        VarkaTerm agree = VarkaTerm.all(trial.printed);
        String what = call + " at " + shape.lanes() + " lanes of " + shape.laneBits();
        script.check(what + " can have the value computed", "sat", List.of(inputs, agree));
        script.check(what + " can have no other", "unsat",
            List.of(inputs, VarkaTerm.not(agree)));
        checked.add(call);
      }
    });
    assertEquals(VarkaVectorRules.RULES.keySet(), checked);
    Path out = Path.of(System.getProperty("spark.test.home", System.getenv("SPARK_HOME")),
        "target/varka-kernel-proofs/rules.smt2");
    Files.createDirectories(out.getParent());
    Files.writeString(out, script.toString());
  }
}
