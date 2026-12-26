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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;

/**
 * The IR's decimal nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaDecimalNodes {

  /**
   * A {@code DECIMAL(p, s)} output of precision 18 or less, written from the unscaled values its
   * long-lane child computes (VARKA-157). Its value is the child's, unchanged; what it adds is the
   * store. Arrow holds every decimal in a sixteen-byte slot, the unscaled value's low word first
   * and its high word after, and for a value that fits a long every writer Spark has puts that
   * long and its sign extension there ({@code DecimalVector.set(int, long)}), so the store writes
   * each lane's word {@code u} and {@code u >> 63}: Spark's {@code ArrowColumnVector} reads a
   * slot whose high word is anything else as a value of at least {@code 2^63} and raises.
   *
   * <p>The node is an output root and nothing else: no other node consumes a decimal output yet,
   * so the emitter's analysis refuses it below a root, and refuses it in a kernel not driven at
   * the long lane. It carries no precision or scale, since the bytes depend on neither; the
   * evaluator builds the destination vector from the output's own type, whose field carries
   * both. Its rendering, {@code (wdec <child>)}, keeps a decimal root from sharing a kernel class
   * with a {@code BIGINT} root of the same tree, whose store writes eight bytes a row.
   */
  record WidenDecimal(VarkaVectorIR child, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WidenDecimal {
      if (child.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a decimal output widens a long-lane value, not a "
            + child.laneType() + " one from a " + child.getClass().getSimpleName());
      }
      if (child instanceof Cond) {
        throw VarkaErrors.illegalArgument("a decimal output widens a value, not the condition "
            + child);
      }
      hash = hashOf(child);
    }

    public WidenDecimal(VarkaVectorIR child) { this(child, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The decimal store: the sign shift, the two interleaves and the second of its two
      // stores; the first store is the one every value root pays.
      return new VarkaNodeProps(NEVER, false, STRICT, 4, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} output of precision 19 to 38, written from the two words of its
   * unscaled value {@code v = hi * 2^64 + lo} (`m8/VARKA-359.md` 2.4): row {@code r}'s slot takes
   * lane {@code r} of {@code lo} and then lane {@code r} of {@code hi}, the interleave
   * {@link WidenDecimal}'s store makes of a long and its sign extension, here with a high word of
   * its own. Both children are long-lane values; the compiler builds them as one value's words,
   * so they are valid on the same rows, and the output's validity is the low word's, which every
   * producer of a pair makes the value's own. An output root and nothing else, refused below a
   * root and in a kernel not driven at the long lane, as {@link WidenDecimal} is. Its rendering
   * is {@code (idec <lo> <hi>)}.
   */
  record InterleaveDecimal(VarkaVectorIR lo, VarkaVectorIR hi, int hash)
      implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public InterleaveDecimal {
      for (VarkaVectorIR w : new VarkaVectorIR[] {lo, hi}) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a decimal's words are long-lane values, not a "
              + w.laneType() + " one from a " + w.getClass().getSimpleName());
        }
        if (w instanceof Cond) {
          throw VarkaErrors.illegalArgument("a decimal's words are values, not the condition "
              + w);
        }
      }
      hash = hashOf(lo, hi);
    }

    public InterleaveDecimal(VarkaVectorIR lo, VarkaVectorIR hi) { this(lo, hi, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // The pair's store: the two interleaves and the second of its two stores. The two words
      // are valid on the same rows, so the output's word is the low word's (operand 0).
      return new VarkaNodeProps(NEVER, false, new Validity.Operand(0), 3,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * One word of the exact 128-bit product of two long values read as signed 64-bit integers
   * (`VARKA-361.md` 2.2): {@code LOW} its low 64 bits, {@code HIGH} its high 64 bits, signed, so
   * {@code left * right = hi * 2^64 + lo} with no wrap, since {@code |left * right| <= 2^126}.
   * Java has no vector multiply-high, so the node is a composite: {@code VarkaDecimalLowering}
   * lowers it, before the analysis, to a network of 32-bit limb products C2 selects
   * {@code vpmuludq} for, and the two words of one product share that network as two nodes
   * equal by value. The reference answers {@code a * b} and {@code Math.multiplyHigh(a, b)}.
   *
   * <p>{@code rightOneLimb} says {@code right} is a non-negative value below {@code 2^32}, so its
   * high limb and the products and the sign correction it feeds are dropped. The flag is a
   * promise the caller proves before setting it, over a constant it knows ({@code 10^k} for
   * {@code k <= 9}) or a value masked to its low 32 bits: the constructor checks a
   * {@link WordConst} alone, and a literal slot or a column under the flag is trusted, so a
   * right operand outside that range answers a wrong high word. Row 360's rescales by
   * {@code 10^k}, {@code k <= 9}, set it; {@code VarkaReference} refuses a row that breaks it.
   * It is in the shape. Row 360 builds the node over constant multipliers, row 361 over two
   * columns. Null-intolerant; it never
   * overflows.
   */
  record WideMul(VarkaVectorIR left, VarkaVectorIR right, Word word, boolean rightOneLimb,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WideMul {
      Objects.requireNonNull(word, "word");
      if (left.laneType() != LaneType.LONG || right.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a wide product takes long lanes, not "
            + left.laneType() + " and " + right.laneType());
      }
      // The one-limb network drops the right operand's high limb, so a constant must fit in it.
      if (rightOneLimb && right instanceof WordConst c && (c.value() >>> 32) != 0) {
        throw VarkaErrors.illegalArgument("a one-limb wide product's constant must be in "
            + "[0, 2^32), not " + c.value());
      }
      hash = hashOf(left, right, word, rightOneLimb);
    }

    public WideMul(VarkaVectorIR left, VarkaVectorIR right, Word word, boolean rightOneLimb) {
      this(left, right, word, rightOneLimb, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where an operand is; the weight is its lowered network's lane calls, for a caller
      // weighing the composite, since the emitter's grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + '/' + word + (rightOneLimb ? "/1" : ""), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Word {@code word} of {@code n / 10^k} rounded by {@code round}, {@code n} the unsigned value
   * of the {@code magnitude} words, least significant first, two or four of them, and every
   * {@code n} at most {@code bound} (`VARKA-363.md` 2.2). Word {@code i} holds bits {@code 64 i}
   * to {@code 64 i + 63} of the quotient, read unsigned: the sign is outside the node, the
   * compiler taking the magnitude first and negating the quotient after. {@code HALF_UP} is
   * Spark's rescale, {@code DOWN} a truncation's.
   *
   * <p>The bound is held as the least rung of {@code VarkaDecimalScale.BOUNDS} at or above the one
   * given, since the rung picks the constant and so the code: two nodes whose bounds share a rung
   * are one shape. A magnitude past the bound answers a wrong quotient, so only the compiler
   * builds the node, over values whose bound it knows. Java has no wide multiply, so the node is
   * a composite: {@code VarkaDecimalLowering} lowers it before the analysis to a pre-shift and a
   * column sum of 32-bit limb products by the table's constant, and the words of one quotient
   * share that network as nodes equal by value. The reference answers with {@code BigInteger}.
   * Null where any magnitude word is; it never overflows.
   */
  record ScaleDown(List<VarkaVectorIR> magnitude, int k, BigInteger bound, ScaleRound round,
      int word, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ScaleDown {
      magnitude = List.copyOf(magnitude);
      Objects.requireNonNull(round, "round");
      if (magnitude.size() != 2 && magnitude.size() != 4) {
        throw VarkaErrors.illegalArgument("a scale-down divides two words or four, not "
            + magnitude.size());
      }
      for (VarkaVectorIR w : magnitude) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a scale-down's words are on the long lane, not "
              + w.laneType());
        }
      }
      if (word < 0 || word >= magnitude.size()) {
        throw VarkaErrors.illegalArgument("a scale-down of " + magnitude.size()
            + " words has no word " + word);
      }
      bound = VarkaDecimalScale.of(k, bound).bound();
      if (bound.bitLength() > 64 * magnitude.size()) {
        throw VarkaErrors.illegalArgument("a bound of " + bound.bitLength() + " bits does not "
            + "fit " + magnitude.size() + " words");
      }
      hash = hashOf(magnitude, k, bound, round, word);
    }

    public ScaleDown(List<VarkaVectorIR> magnitude, int k, BigInteger bound, ScaleRound round,
        int word) {
      this(magnitude, k, bound, round, word, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where any magnitude word is; the weight is its lowered network's lane calls, for a
      // caller weighing the composite, since the emitter's grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + "/" + magnitude.size() + "/r"
              + VarkaDecimalScale.BOUNDS.indexOf(bound) + "/k" + k + "/" + round + "/" + word,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Word {@code word} of the product of two 128-bit values held as lane pairs, {@code x} as
   * {@code (xLo, xHi)} and {@code y} as {@code (yLo, yHi)}, each {@code v = hi * 2^64 + lo}
   * with {@code hi} signed and {@code lo} read unsigned under {@link Sign#TWOS}
   * ({@code VARKA-362.md} 2.2), or both words unsigned under {@link Sign#UNSIGNED} (see
   * {@code sign} below). {@code words} is
   * the product's width in words: 2 is form N, the product modulo {@code 2^128}, which is the
   * product itself where it fits 128 bits, as the compiler's shortcut guarantees; word 0 is its
   * low 64 bits and word 1 its high 64 bits, signed. 4 is form C, the exact 256-bit column sum
   * (`VARKA-362.md` 11.4.3), whose word 0 is the product's low 64 bits, signed upward by word.
   *
   * <p>{@code rightLong} says {@code y} is a 64-bit value and {@code yHi} its sign extension, so
   * the product is 128 by 64: the term of {@code y}'s high part is zero and dropped. The caller
   * passes as {@code yHi} the sign extension of {@code yLo}, {@code new BitOp(BitOpKind.SHR,
   * yLo, new WordConst(63))}, never a constant and never another node, since its validity is then
   * {@code yLo}'s. Only the compiler sets the flag, over a value it knows within a long; it is
   * in the shape.
   *
   * <p>{@code sign} says how the words are read: {@link Sign#TWOS} is the two's-complement
   * pair above, and {@link Sign#UNSIGNED} reads each pair as a magnitude, {@code hi * 2^64 + lo}
   * with both words unsigned. {@code UNSIGNED} is form C only, the exact product of two
   * magnitudes, and its folds are dropped ({@code VARKA-362.md} 11.4.3's sign). Under
   * {@code rightLong} and {@code UNSIGNED} the right operand is one unsigned word, and the
   * caller passes as {@code yHi} the magnitude pair's own high word, zero on every valid lane,
   * valid exactly where {@code yLo} is ({@code VARKA-363.md} 11.4.5); under {@code TWOS} the
   * sign-extension rule above holds. The lowering reads no bit of {@code yHi} under either sign,
   * so the null rule gives the same validity for both.
   *
   * <p>Java has no vector multiply-high, so the node is a composite, as
   * {@link WideMul} is: {@code VarkaDecimalLowering} lowers it before the analysis to
   * {@link WideMul}'s network over the low words and the cross terms' long products, and the
   * words of one product share that network as nodes equal by value. Form C lowers to the column
   * sum instead. The reference answers the {@code BigInteger} product's words modulo
   * {@code 2^128} for form N and {@code 2^256} for form C. Null where any of its four operand
   * words is null, whether the word reads it or not; it never overflows.
   */
  record PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
      int words, int word, boolean rightLong, Sign sign, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }

    /** How a pair's two words read as a value: signed, the default, or as a magnitude. */
    public enum Sign { TWOS, UNSIGNED }

    public PairMul {
      for (VarkaVectorIR w : new VarkaVectorIR[] {xLo, xHi, yLo, yHi}) {
        if (w.laneType() != LaneType.LONG) {
          throw VarkaErrors.illegalArgument("a pair product's words are on the long lane, not "
              + w.laneType());
        }
      }
      if (words != 2 && words != 4) {
        throw VarkaErrors.illegalArgument("a pair product has two words, form N, or four, form "
            + "C, not " + words);
      }
      if (word < 0 || word >= words) {
        throw VarkaErrors.illegalArgument("a pair product of " + words + " words has no word "
            + word);
      }
      if (sign == Sign.UNSIGNED && words != 4) {
        throw VarkaErrors.illegalArgument("an unsigned PairMul is the 256-bit form, words = 4");
      }
      hash = hashOf(xLo, xHi, yLo, yHi, words, word, rightLong, sign);
    }

    public PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
        int words, int word, boolean rightLong) {
      this(xLo, xHi, yLo, yHi, words, word, rightLong, Sign.TWOS, 0);
    }

    public PairMul(VarkaVectorIR xLo, VarkaVectorIR xHi, VarkaVectorIR yLo, VarkaVectorIR yHi,
        int words, int word, boolean rightLong, Sign sign) {
      this(xLo, xHi, yLo, yHi, words, word, rightLong, sign, 0);
    }

    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Null where any operand word is; the weight is its lowered network's lane calls, for a
      // caller weighing the composite, since the grouping runs on the lowered graph.
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaDecimalLowering.laneCalls(this),
          getClass().getSimpleName() + words + (rightLong ? "/l" : "")
              + (sign == Sign.UNSIGNED ? "/u" : ""),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
