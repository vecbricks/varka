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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.PairMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalSignWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalWideMulLow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;

/**
 * The lowerings of the decimal composites to primitive nodes (`VARKA-506.md` 2.1): a pure function
 * from a composite to a graph of nodes the walk emits one by one, its masks and shift counts
 * {@link WordConst}s, so the emitter and the proof printer read one network. The emitter lowers
 * every output before it plans the kernel ({@link #lowerAll}); the shape key, the compiler and
 * the reference see the composite, and the analysis, the grouping, the cost model's tallies and
 * the walk see the lowered network.
 *
 * <p>{@link WideMul} is 32-bit limbs in the carry-free order of
 * `VARKA-361.md` 2.3, built by {@link #productWord}; {@link PairMul} is the full 128 by 128-bit
 * product ({@link #lower(PairMul, VarkaEmitOptions, Set)}); {@link ScaleDown}, a division by a
 * power of ten, is the pre-shifted limbs times the table's constant, built by
 * {@link #lower(ScaleDown, VarkaEmitOptions, Set)}. With {@code M = 2^32 - 1}:
 *
 * <pre>
 *   xl = x &amp; M;  xh = x &gt;&gt;&gt; 32;  yl = y &amp; M;  yh = y &gt;&gt;&gt; 32
 *   p0 = xl * yl;  p1 = xh * yl;  p2 = xl * yh;  p3 = xh * yh
 *   t  = p1 + (p0 &gt;&gt;&gt; 32)
 *   u  = p2 + (t &amp; M)
 *   hi = p3 + (t &gt;&gt;&gt; 32) + (u &gt;&gt;&gt; 32)
 *        - (y &amp; (x &gt;&gt; 63)) - (x &amp; (y &gt;&gt; 63))
 *   lo = (u &lt;&lt; 32) | (p0 &amp; M)
 * </pre>
 *
 * No limb product or sum passes {@code 2^64}, so before the corrections {@code hi:lo} is the
 * unsigned product of the two bit patterns; each correction, {@code unsignedMultiplyHigh}'s
 * inverse, reads one operand signed, and an operand read unsigned drops its correction. Each limb
 * is a mask by a constant or a shift by 32, which C2 reads as 32 unsigned bits, so each product is
 * one {@code vpmuludq}. With {@code rightOneLimb}, {@code yh}, {@code p2}, {@code p3} and the
 * second correction are zero. {@code VarkaWideMulSuite} holds both forms of the signed product
 * against {@code BigInteger}.
 *
 * <p>{@link PairMul}'s two words, form N (`VARKA-362.md` 2.1), are the low 128 bits of the
 * product of two pairs. Each operand is {@code v = H * 2^64 + l}, {@code l} its low word read
 * signed and {@code H = hi + (lo >>> 63)}, so modulo {@code 2^128}
 * {@code x * y = lx * ly + 2^64 (Hx * ly + Hy * lx)}:
 *
 * <pre>
 *   lo = WideMul(lx, ly).lo
 *   hi = WideMul(lx, ly).hi + (xh + (xl &gt;&gt;&gt; 63)) * yl + (yh + (yl &gt;&gt;&gt; 63)) * xl
 * </pre>
 *
 * every operation wrapping, the last term dropped under {@code rightLong}, where {@code y} is a
 * long and its {@code H} zero.
 *
 * <p>{@link PairMul}'s four words, form C (`VARKA-362.md` 11.4.3), are the exact 256-bit product
 * of two pairs by the column sum {@link #columnSum}: each pattern split into 32-bit limbs, each
 * limb product's halves added into two columns, the signs folded into the upper columns as the
 * two's complement correction, one carry pass, and each word the low halves of two columns. Its
 * unsigned form multiplies two magnitudes and leaves the corrections out (`VARKA-363.md` 11.4.5).
 */
final class VarkaDecimalLowering {

  private VarkaDecimalLowering() {
  }

  /** A wrong lowering a test plants (rows 504, 506): an argument, never an option. */
  enum PlantedFault {
    /**
     * The middle column summed in one word, {@code t = p1 + p2 + (p0 >>> 32)} and
     * {@code hi = p3 + (t >>> 32)}: QuestDB's {@code a0 * m1 + a1 * m0} in
     * {@code Decimal128.multiplyBy64Bit} (`READING_QUESTDB.md` 9). The sum passes {@code 2^64}
     * and loses its carry where both middle products are large, which a negative operand's
     * all-ones high limb makes likely (`results/VARKA-361-planted-carry.txt`).
     */
    MIDDLE_COLUMN_ONE_WORD,
    /**
     * {@link ScaleDown}'s column 1 summed in one word, the dividend's limb 0 times the constant's
     * limb 1 plus limb 1 times limb 0 before the halves are taken: the dropped carry of
     * `VARKA-363.md` 2.7, the same defect in the constant's multiply.
     */
    SCALE_COLUMN_ONE_WORD,
    /**
     * {@link PairMul}'s column 1 summed in one word, {@code x0 * y1 + x1 * y0} before its halves
     * are taken: the same defect over 128-bit operands (`VARKA-362.md` 3 item 3), live for every
     * sign pair there (`results/VARKA-362-planted-carry.txt`).
     */
    COLUMN_ONE_ONE_WORD
  }

  /** The low limb's mask, {@code 2^32 - 1}. */
  private static final WordConst MASK = new WordConst(0xFFFFFFFFL);

  /** The limb width, a shift count. */
  private static final WordConst HALF = new WordConst(32);

  /** The sign bit's position, the count of {@code x >> 63}. */
  private static final WordConst SIGN = new WordConst(63);

  /** Every bit set, the mask of {@code ~v = v ^ -1}. */
  private static final WordConst ALL_ONES = new WordConst(-1);

  /**
   * The lowered outputs, the nodes a composite's words share by construction
   * ({@link #lowerAllAndShared}), and what each node of the outputs given became.
   */
  record Lowered(List<VarkaVectorIR> outputs, Set<VarkaVectorIR> sharedWords,
      Map<VarkaVectorIR, VarkaVectorIR> nodes) {
    Lowered {
      outputs = List.copyOf(outputs);
      sharedWords = Set.copyOf(sharedWords);
    }

    /**
     * {@code node}, of the outputs given, as the lowered outputs hold it: a node over a composite
     * is rebuilt over the primitive nodes, and is then no longer equal to itself.
     */
    VarkaVectorIR of(VarkaVectorIR node) {
      return nodes.getOrDefault(node, node);
    }
  }

  /**
   * {@code outputs} with every composite lowered; the list itself where none holds one.
   * {@code options} are the options the kernel is emitted under; row 361's two options read them.
   * {@code faults} is empty on every production path.
   */
  static List<VarkaVectorIR> lowerAll(List<VarkaVectorIR> outputs, VarkaEmitOptions options,
      Set<PlantedFault> faults) {
    if (!holdsComposite(outputs)) {
      return outputs;
    }
    return lowerWith(outputs, options, faults, new HashMap<>());
  }

  /**
   * As {@link #lowerAll}, with the nodes the words of one composite share. The words are lowered
   * independently, and only common-subexpression elimination ({@link
   * VarkaEmitOptions#cse}) makes a body compute their equal nodes once; with it off each word,
   * and each repeated use of it, re-emits the whole network - the decimal columns it reads
   * included - which can push a single output's body past the method budget
   * ({@code VARKA-361.md} 10.4). The emitter shares these nodes whatever the CSE setting
   * ({@code Analysis.sharedWords}), so one product or quotient is one network by construction.
   */
  static Lowered lowerAllAndShared(List<VarkaVectorIR> outputs, VarkaEmitOptions options,
      Set<PlantedFault> faults) {
    if (!holdsComposite(outputs)) {
      return new Lowered(outputs, Set.of(), Map.of());
    }
    Map<VarkaVectorIR, VarkaVectorIR> memo = new HashMap<>();
    List<VarkaVectorIR> result = lowerWith(outputs, options, faults, memo);
    // Only the arms without CSE consult the set: with CSE on, every node it names is shared by
    // the walk's own use count, and skipping the walk keeps an emission that does not need it
    // from paying for the reach sets a composite adds.
    return new Lowered(result, options.cse() ? Set.of() : sharedWords(outputs, memo), memo);
  }

  /** {@code outputs} lowered, and whether any root changed; the memo holds every lowered node. */
  private static List<VarkaVectorIR> lowerWith(List<VarkaVectorIR> outputs,
      VarkaEmitOptions options, Set<PlantedFault> faults,
      Map<VarkaVectorIR, VarkaVectorIR> memo) {
    List<VarkaVectorIR> lowered = new ArrayList<>(outputs.size());
    boolean changed = false;
    for (VarkaVectorIR root : outputs) {
      VarkaVectorIR l = lowered(root, options, faults, memo);
      changed |= !l.equals(root);
      lowered.add(l);
    }
    return changed ? List.copyOf(lowered) : outputs;
  }

  /**
   * The network a composite's words read: for every {@link WideMul}, {@link PairMul} or
   * {@link ScaleDown} two or more of whose words {@code outputs} holds, every node reachable
   * from any word's lowered graph, less the leaves the emitter never shares
   * ({@code Slots.sharedSlot} excludes the same ones under CSE). One composite is one network
   * by construction, so a node of it used more than once - by two of the words, by a repeated
   * use of one, or by both - is shared whatever the CSE setting. A word's graph holds the
   * network's prefix it reads (form C's carry chain grows with the word), so the words'
   * intersection is a subset: the union is the one computation. {@code memo} is
   * {@link #lowered}'s, which maps every composite of {@code outputs} to its lowered word.
   */
  private static Set<VarkaVectorIR> sharedWords(List<VarkaVectorIR> outputs,
      Map<VarkaVectorIR, VarkaVectorIR> memo) {
    Map<List<Object>, Map<Integer, VarkaVectorIR>> composites = new HashMap<>();
    for (VarkaVectorIR root : outputs) {
      collectWords(root, composites, new HashSet<>());
    }
    Set<VarkaVectorIR> shared = new HashSet<>();
    for (Map<Integer, VarkaVectorIR> family : composites.values()) {
      if (family.size() < 2) {
        continue;
      }
      Set<VarkaVectorIR> network = new HashSet<>();
      for (VarkaVectorIR word : family.values()) {
        VarkaVectorIR lowered = memo.get(word);
        if (lowered != null) {
          reach(lowered, network);
        }
      }
      for (VarkaVectorIR node : network) {
        if (!(node instanceof VarkaLeafNodes.LiteralSlot)
            && !(node instanceof WordConst)
            && !(node instanceof VarkaLeafNodes.NullValue)
            && !(node instanceof VarkaLeafNodes.DecimalWord)) {
          shared.add(node);
        }
      }
    }
    return shared;
  }

  /**
   * Every {@link WideMul}, {@link PairMul} and {@link ScaleDown} under {@code node}, its words
   * grouped by the composite they belong to and keyed by the word's index. A key holds every
   * field of the composite but the word, so the words one lowering builds for it meet here.
   */
  // WideMul's word is an enum, and its ordinal is the int index this map keys a pair's words by.
  @SuppressWarnings("EnumOrdinal")
  private static void collectWords(VarkaVectorIR node,
      Map<List<Object>, Map<Integer, VarkaVectorIR>> composites, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return;
    }
    if (node instanceof WideMul m) {
      composites.computeIfAbsent(
          List.of(WideMul.class, m.left(), m.right(), m.rightOneLimb()),
          k -> new HashMap<>()).put(m.word().ordinal(), m);
    } else if (node instanceof PairMul p) {
      composites.computeIfAbsent(
          List.of(PairMul.class, p.xLo(), p.xHi(), p.yLo(), p.yHi(), p.words(), p.rightLong(),
              p.sign()),
          k -> new HashMap<>()).put(p.word(), p);
    } else if (node instanceof ScaleDown d) {
      composites.computeIfAbsent(
          List.of(ScaleDown.class, d.magnitude(), d.k(), d.bound(), d.round()),
          k -> new HashMap<>()).put(d.word(), d);
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      collectWords(child, composites, seen);
    }
  }

  /** Whether a root of {@code outputs} reaches a composite, each shared node visited once. */
  private static boolean holdsComposite(List<VarkaVectorIR> outputs) {
    Set<VarkaVectorIR> seen = new HashSet<>();
    for (VarkaVectorIR root : outputs) {
      if (holdsComposite(root, seen)) {
        return true;
      }
    }
    return false;
  }

  private static boolean holdsComposite(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (node instanceof WideMul || node instanceof PairMul || node instanceof ScaleDown) {
      return true;
    }
    if (!seen.add(node)) {
      return false;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (holdsComposite(child, seen)) {
        return true;
      }
    }
    return false;
  }

  private static VarkaVectorIR lowered(VarkaVectorIR node, VarkaEmitOptions options,
      Set<PlantedFault> faults, Map<VarkaVectorIR, VarkaVectorIR> memo) {
    VarkaVectorIR done = memo.get(node);
    if (done != null) {
      return done;
    }
    VarkaVectorIR[] children = VarkaVectorIR.childrenOf(node);
    boolean changed = false;
    for (int i = 0; i < children.length; i++) {
      VarkaVectorIR c = lowered(children[i], options, faults, memo);
      changed |= !c.equals(children[i]);
      children[i] = c;
    }
    VarkaVectorIR rebuilt = changed ? VarkaVectorIR.withChildren(node, children) : node;
    VarkaVectorIR out = rebuilt instanceof WideMul m ? lower(m, options, faults)
        : rebuilt instanceof PairMul p ? lower(p, options, faults)
        : rebuilt instanceof ScaleDown d ? lower(d, options, faults) : rebuilt;
    memo.put(node, out);
    return out;
  }

  /**
   * {@code n}'s word as primitive long-lane nodes, every operation wrapping, both operands read
   * signed. The two words of one product build equal limbs, products and middle sums, which the
   * walk computes once. Under {@link DecimalWideMulLow#MULVL} the low word is instead one wrapping
   * multiply of the operands (`VARKA-361.md` 2.1): the same 64 bits, one {@code evpmullq} where
   * the host has AVX-512DQ, and the network's high word either way.
   */
  static VarkaVectorIR lower(WideMul n, VarkaEmitOptions options, Set<PlantedFault> faults) {
    // The option's subject is WideMul alone: a PairMul's words are its own (`VARKA-361.md`
    // 11.7).
    if (n.word() == Word.LOW && options.decimalWideMulLow() == DecimalWideMulLow.MULVL) {
      return mul(n.left(), n.right());
    }
    return productWord(options, n.left(), n.right(), n.word(), n.rightOneLimb(), true, true,
        faults);
  }

  /**
   * {@code n}'s word as primitive long-lane nodes, every operation wrapping: for form N the
   * network of {@link #productWord} over the low words, and for word 1 the cross terms added into
   * its high word (`VARKA-362.md` 11.4.2); for form C the column sum of 11.4.3. An unsigned node's
   * word is the product of two magnitudes, the column sum's sign folds left out. The word is null
   * where any of the four operand words is (11.3 decision 11): a child the word's graph does not
   * reach is ANDed with zero and ORed in, which changes no bit and joins its validity. A child
   * counts as reached where it is in the graph at all, so the four words must be strict
   * expressions of the pair's columns, as the compiler builds them: a null-absorbing node
   * ({@code IfElse}, a coalesce) over one word and another word would let the second's null go
   * unseen.
   */
  static VarkaVectorIR lower(PairMul n, VarkaEmitOptions options, Set<PlantedFault> faults) {
    VarkaVectorIR word;
    if (n.words() == 4) {
      word = columnSum(n, faults);
    } else if (n.word() == 0) {
      word = productWord(options, n.xLo(), n.yLo(), Word.LOW, false, true, true, faults);
    } else {
      word = add(productWord(options, n.xLo(), n.yLo(), Word.HIGH, false, true, true, faults),
          cross(n.xHi(), n.xLo(), n.yLo()));
      if (!n.rightLong()) {
        word = add(word, cross(n.yHi(), n.yLo(), n.xLo()));
      }
    }
    Set<VarkaVectorIR> reached = new HashSet<>();
    reach(word, reached);
    for (VarkaVectorIR child : new VarkaVectorIR[] {n.xLo(), n.xHi(), n.yLo(), n.yHi()}) {
      if (!reached.contains(child)) {
        word = bit(BitOpKind.OR, word, bit(BitOpKind.AND, child, new WordConst(0)));
      }
    }
    return word;
  }

  /** The low word of {@code (hi + (lo >>> 63)) * other}: a pair's high part times a word. */
  private static VarkaVectorIR cross(VarkaVectorIR hi, VarkaVectorIR lo, VarkaVectorIR other) {
    return mul(add(hi, bit(BitOpKind.USHR, lo, SIGN)), other);
  }

  /** Every node of the graph under {@code node}, each once. */
  private static void reach(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (seen.add(node)) {
      for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
        reach(child, seen);
      }
    }
  }

  /**
   * Word {@code n.word()} of form C (`VARKA-362.md` 11.4.3): the operands' patterns split into
   * 32-bit limbs, four each, or two for a long right; each limb product's low half added to
   * column {@code i + j} and its high half to column {@code i + j + 1}; the signs folded into the
   * upper columns, {@code X * Y = Xu * Yu - 2^128 ([X < 0] Yu + [Y < 0] Xu)} modulo
   * {@code 2^256} for two pairs, the negations {@code ~v + 1} masked by the other operand's sign
   * word, and {@code X * Y = Xu * Yu - 2^128 [X < 0] Yu - 2^64 [Y < 0] X} for a long right, its
   * {@code X} sign-extended to 192 bits; the carries propagated once, low to high; and each word
   * the low halves of two columns. No column passes {@code 2^36}, so none wraps. Under
   * {@link PairMul.Sign#UNSIGNED} the operands are magnitudes, {@code X} and {@code Y} both
   * non-negative: the columns are {@code Xu * Yu}'s own and every correction is left out, a long
   * right's {@code Y} being the two limbs of its one unsigned word.
   */
  private static VarkaVectorIR columnSum(PairMul n, Set<PlantedFault> faults) {
    VarkaVectorIR[] x = {lowLimb(n.xLo()), highLimb(n.xLo()), lowLimb(n.xHi()), highLimb(n.xHi())};
    VarkaVectorIR[] y = n.rightLong() ? new VarkaVectorIR[] {lowLimb(n.yLo()), highLimb(n.yLo())}
        : new VarkaVectorIR[] {lowLimb(n.yLo()), highLimb(n.yLo()), lowLimb(n.yHi()),
            highLimb(n.yHi())};
    VarkaVectorIR[] c = new VarkaVectorIR[8];
    boolean planted = faults.contains(PlantedFault.COLUMN_ONE_ONE_WORD);
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < y.length; j++) {
        if (planted && i + j == 1) {
          continue;
        }
        VarkaVectorIR p = mul(x[i], y[j]);
        c[i + j] = plus(c[i + j], lowLimb(p));
        c[i + j + 1] = plus(c[i + j + 1], highLimb(p));
      }
    }
    if (planted) {
      VarkaVectorIR s = add(mul(x[0], y[1]), mul(x[1], y[0]));
      c[1] = plus(c[1], lowLimb(s));
      c[2] = plus(c[2], highLimb(s));
    }
    if (n.sign() == PairMul.Sign.UNSIGNED) {
      // Both operands are magnitudes, so the columns are Xu * Yu's own. The sign folds - sx, sy,
      // the four negated limbs and the long right's top - are left out: every one of them is
      // zero on a magnitude pair.
      if (n.rightLong()) {
        // The 128 by 64 product is below 2^192: the top two columns, and the carries into
        // them, are zero.
        VarkaVectorIR zero = new WordConst(0);
        c[6] = zero;
        c[7] = zero;
      }
    } else {
      VarkaVectorIR sx = bit(BitOpKind.SHR, n.xHi(), SIGN);
      VarkaVectorIR yTop = n.rightLong() ? n.yLo() : n.yHi();
      VarkaVectorIR sy = bit(BitOpKind.SHR, yTop, SIGN);
      VarkaVectorIR nxl = bit(BitOpKind.AND, not(n.xLo()), sy);
      VarkaVectorIR nxh = bit(BitOpKind.AND, not(n.xHi()), sy);
      VarkaVectorIR nyl = bit(BitOpKind.AND, not(n.yLo()), sx);
      if (n.rightLong()) {
        // -2^64 [Y < 0] X from column 2, X over 192 bits; -2^128 [X < 0] Yu from column 4, Yu
        // over 128 bits; the limbs past each one all ones under its sign word.
        VarkaVectorIR top = add(bit(BitOpKind.AND, bit(BitOpKind.AND, not(sx), sy), MASK),
            bit(BitOpKind.AND, sx, MASK));
        c[2] = sub(plus(c[2], lowLimb(nxl)), sy);
        c[3] = plus(c[3], highLimb(nxl));
        c[4] = sub(add(plus(c[4], lowLimb(nxh)), lowLimb(nyl)), sx);
        c[5] = add(plus(c[5], highLimb(nxh)), highLimb(nyl));
        c[6] = plus(c[6], top);
        c[7] = plus(c[7], top);
      } else {
        VarkaVectorIR nyh = bit(BitOpKind.AND, not(n.yHi()), sx);
        c[4] = sub(sub(add(add(c[4], lowLimb(nyl)), lowLimb(nxl)), sx), sy);
        c[5] = add(add(c[5], highLimb(nyl)), highLimb(nxl));
        c[6] = add(add(c[6], lowLimb(nyh)), lowLimb(nxh));
        c[7] = add(add(c[7], highLimb(nyh)), highLimb(nxh));
      }
    }
    for (int k = 1; k < 8; k++) {
      c[k] = add(c[k], highLimb(c[k - 1]));
    }
    int w = n.word();
    return bit(BitOpKind.OR, lowLimb(c[2 * w]), bit(BitOpKind.SHL, c[2 * w + 1], HALF));
  }

  /**
   * One word of {@code x * y} modulo {@code 2^128}, each operand read signed or unsigned as its
   * flag says (`VARKA-360.md` 11.4, "A word of a 64 by 64 product"). With both flags set it is
   * {@link WideMul}'s signed product; an operand read unsigned drops its correction, so a high word
   * of two unsigned operands is an unsigned word. {@code rightOneLimb} says {@code y} is in
   * {@code [0, 2^32)}, where its high limb, the two products it feeds and its correction are zero;
   * the planted fault needs two limbs and throws there.
   */
  static VarkaVectorIR productWord(VarkaEmitOptions options, VarkaVectorIR x, VarkaVectorIR y,
      Word word, boolean rightOneLimb, boolean xSigned, boolean ySigned,
      Set<PlantedFault> faults) {
    VarkaVectorIR xl = bit(BitOpKind.AND, x, MASK);
    VarkaVectorIR xh = bit(BitOpKind.USHR, x, HALF);
    VarkaVectorIR yl = bit(BitOpKind.AND, y, MASK);
    VarkaVectorIR p0 = mul(xl, yl);
    VarkaVectorIR p1 = mul(xh, yl);
    VarkaVectorIR p0High = bit(BitOpKind.USHR, p0, HALF);
    var corrections = new ArrayList<VarkaVectorIR>();
    if (xSigned) {
      // y where x is negative: the unsigned reading of x is x + 2^64 there.
      corrections.add(bit(BitOpKind.AND, y, signWord(options, x)));
    }
    if (rightOneLimb) {
      if (!faults.isEmpty()) {
        throw VarkaErrors.illegalArgument("the planted middle column needs two limbs");
      }
      VarkaVectorIR t = add(p1, p0High);
      if (word == Word.LOW) {
        return bit(BitOpKind.OR, bit(BitOpKind.SHL, t, HALF), bit(BitOpKind.AND, p0, MASK));
      }
      VarkaVectorIR high = bit(BitOpKind.USHR, t, HALF);
      return corrections.isEmpty() ? high : sub(high, corrections.get(0));
    }
    VarkaVectorIR yh = bit(BitOpKind.USHR, y, HALF);
    VarkaVectorIR p2 = mul(xl, yh);
    VarkaVectorIR p3 = mul(xh, yh);
    if (ySigned) {
      corrections.add(bit(BitOpKind.AND, x, signWord(options, y)));
    }
    boolean planted = faults.contains(PlantedFault.MIDDLE_COLUMN_ONE_WORD);
    VarkaVectorIR t = planted ? add(add(p1, p2), p0High) : add(p1, p0High);
    VarkaVectorIR u = planted ? t : add(p2, bit(BitOpKind.AND, t, MASK));
    if (word == Word.LOW) {
      return bit(BitOpKind.OR, bit(BitOpKind.SHL, u, HALF), bit(BitOpKind.AND, p0, MASK));
    }
    VarkaVectorIR high = add(p3, bit(BitOpKind.USHR, t, HALF));
    // The corrections are summed beside the carries, which keeps the chain one level lower
    // than subtracting them in turn: the network is 8 deep, under the kernel's height budget of
    // 16 (MAX_CHAIN_DEPTH).
    if (!corrections.isEmpty()) {
      high = sub(high, corrections.size() == 1 ? corrections.get(0)
          : add(corrections.get(0), corrections.get(1)));
    }
    return planted ? high : add(high, bit(BitOpKind.USHR, u, HALF));
  }

  /**
   * The sign word of {@code v}, all ones where it is negative and zero elsewhere, in the form
   * {@code VarkaEmitOptions#decimalSignWord} names (`VARKA-361.md` 2.1): the arithmetic shift
   * {@code v >> 63}, its logical shift negated {@code -(v >>> 63)}, or a compare against zero
   * and a choice. The three give the same word; which is fastest depends on the host, and
   * {@link DecimalSignWord#BLEND} is a mask that falls back at two lanes on x86.
   */
  private static VarkaVectorIR signWord(VarkaEmitOptions options, VarkaVectorIR v) {
    return switch (options.decimalSignWord()) {
      case ASHR -> bit(BitOpKind.SHR, v, SIGN);
      case NEG_LSHR -> new IntNeg(Overflow.WRAP, bit(BitOpKind.USHR, v, SIGN));
      case BLEND -> new IfElse(new Compare(CompareOp.LT, v, new WordConst(0)),
          new WordConst(-1), new WordConst(0));
    };
  }

  /**
   * {@code n}'s word as primitive long-lane nodes (`VARKA-363.md` 2.3), with the constant
   * {@code c = ceil(2^L / 5^k)} of {@code VarkaDecimalScale.of(k, bound)}:
   *
   * <pre>
   *   N = n &gt;&gt;&gt; (k - 1), on 32-bit limbs    the pre-shift; by k under DOWN
   *   P = N * c + 2^L                         the column sum; no 2^L under DOWN
   *   q = P &gt;&gt;&gt; (L + 1)                     HALF_UP(n / 10^k); P &gt;&gt;&gt; L under DOWN
   * </pre>
   *
   * Adding {@code 2^L} into the columns is the {@code + 1} of {@code (floor(N / 5^k) + 1) >>> 1},
   * so no carry runs across the quotient's words after the multiply. Each limb of {@code N} is a
   * word masked or shifted to 32 bits, at most two words joined, and each limb of {@code c} a
   * {@link WordConst} masked to its 32 bits, a zero limb dropped, so C2 selects {@code vpmuludq}
   * for every product (`VARKA-363.md` 0 item 8). Every product's halves go into columns
   * {@code i + j} and {@code i + j + 1}, each column summed as a balanced tree; a column holds at
   * most sixteen halves and the {@code 2^L} term, below {@code 2^37}, so none wraps
   * ({@code VarkaDecimalScale.floorDivideByFivesLimbs} is the same sum one value at a time). One
   * carry pass, low to high, then gives the product's limbs, and the word is three of them
   * joined. A word above the quotient's width is zero, kept null where the magnitude is.
   *
   * <p>The node is null where any magnitude word is. A word the network does not read would leave
   * its operand's null unobserved, so every magnitude word the word's graph does not reach is
   * ANDed with a zero word constant and ORed in, which makes the word null exactly where one of
   * them is.
   */
  static VarkaVectorIR lower(ScaleDown n, VarkaEmitOptions options, Set<PlantedFault> faults) {
    VarkaDecimalScale.Entry entry = VarkaDecimalScale.of(n.k(), n.bound());
    boolean halfUp = n.round() == ScaleRound.HALF_UP;
    List<VarkaVectorIR> m = n.magnitude();
    int preShift = halfUp ? n.k() - 1 : n.k();
    // DOWN's pre-shift is one bit further, which can leave its top limb past the words.
    int dividendLimbs = Math.min(entry.dividendLimbs(), (64 * m.size() - preShift + 31) / 32);
    long[] constant = entry.limbs();
    VarkaVectorIR[] limbs = new VarkaVectorIR[dividendLimbs];
    for (int i = 0; i < dividendLimbs; i++) {
      limbs[i] = dividendLimb(m, preShift + 32 * i);
    }
    int shift = entry.shift();
    // The product's columns, and past them the column of 2^L and the one above it, which hold
    // the quotient where the bound is below 10^k and the product narrower than 2^L.
    int columns = Math.max(dividendLimbs + constant.length, shift / 32 + 1) + 1;
    List<List<VarkaVectorIR>> terms = new ArrayList<>(columns);
    for (int t = 0; t < columns; t++) {
      terms.add(new ArrayList<>());
    }
    boolean planted = faults.contains(PlantedFault.SCALE_COLUMN_ONE_WORD);
    if (planted && (dividendLimbs < 2 || constant.length < 2 || constant[0] == 0
        || constant[1] == 0)) {
      throw VarkaErrors.illegalArgument("the planted column 1 needs two limbs a side: " + n);
    }
    for (int i = 0; i < dividendLimbs; i++) {
      for (int j = 0; j < constant.length; j++) {
        if (constant[j] == 0 || (planted && i + j == 1)) {
          continue;
        }
        VarkaVectorIR p = mul(limbs[i], lowLimb(new WordConst(constant[j])));
        terms.get(i + j).add(lowLimb(p));
        terms.get(i + j + 1).add(highLimb(p));
      }
    }
    if (planted) {
      VarkaVectorIR s = add(mul(limbs[0], lowLimb(new WordConst(constant[1]))),
          mul(limbs[1], lowLimb(new WordConst(constant[0]))));
      terms.get(1).add(lowLimb(s));
      terms.get(2).add(highLimb(s));
    }
    if (halfUp) {
      terms.get(shift / 32).add(new WordConst(1L << (shift % 32)));
    }
    int start = (halfUp ? shift + 1 : shift) + 64 * n.word();
    int first = start / 32;
    int top = Math.min(first + 2, columns - 1);
    VarkaVectorIR word;
    if (first > top) {
      word = bit(BitOpKind.AND, m.get(0), new WordConst(0));
    } else {
      if (terms.get(0).isEmpty()) {
        // The constant's low limb is zero, so no product lands in column 0. A zero term, null
        // where the first magnitude word is, keeps the carry chain defined.
        terms.get(0).add(bit(BitOpKind.AND, m.get(0), new WordConst(0)));
      }
      VarkaVectorIR[] carried = new VarkaVectorIR[top + 1];
      for (int t = 0; t <= top; t++) {
        VarkaVectorIR sum = balanced(terms.get(t));
        VarkaVectorIR in = t == 0 ? null : highLimb(carried[t - 1]);
        carried[t] = sum == null ? in : in == null ? sum : add(sum, in);
      }
      int off = start % 32;
      word = off == 0 ? lowLimb(carried[first])
          : bit(BitOpKind.USHR, lowLimb(carried[first]), new WordConst(off));
      for (int t = first + 1; t <= top; t++) {
        int left = 32 * (t - first) - off;
        if (left < 64) {
          word = bit(BitOpKind.OR, word,
              bit(BitOpKind.SHL, lowLimb(carried[t]), new WordConst(left)));
        }
      }
    }
    Set<VarkaVectorIR> reached = new HashSet<>();
    reach(word, m, reached);
    for (VarkaVectorIR w : m) {
      if (!reached.contains(w)) {
        word = bit(BitOpKind.OR, word, bit(BitOpKind.AND, w, new WordConst(0)));
      }
    }
    return word;
  }

  /** Marks the magnitude words {@code node} reads, walking its graph without entering them. */
  private static void reach(VarkaVectorIR node, List<VarkaVectorIR> magnitude,
      Set<VarkaVectorIR> reached) {
    if (magnitude.contains(node)) {
      reached.add(node);
      return;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      reach(child, magnitude, reached);
    }
  }

  /**
   * The 32 bits of the magnitude {@code m} from bit {@code from} up, as a value below
   * {@code 2^32}: a word masked, shifted, or two words joined where the limb spans them.
   */
  private static VarkaVectorIR dividendLimb(List<VarkaVectorIR> m, int from) {
    int w = from / 64;
    int off = from % 64;
    if (w >= m.size()) {
      throw VarkaErrors.illegalArgument("a dividend limb at bit " + from + " is past "
          + m.size() + " words");
    }
    if (off == 0) {
      return lowLimb(m.get(w));
    }
    VarkaVectorIR shifted = bit(BitOpKind.USHR, m.get(w), new WordConst(off));
    if (off < 32) {
      return lowLimb(shifted);
    }
    if (off == 32 || w + 1 == m.size()) {
      return shifted;
    }
    return lowLimb(bit(BitOpKind.OR, shifted,
        bit(BitOpKind.SHL, m.get(w + 1), new WordConst(64 - off))));
  }

  /** The wrapping sum of {@code terms} as a balanced tree, or {@code null} for none. */
  private static @Nullable VarkaVectorIR balanced(List<VarkaVectorIR> terms) {
    if (terms.isEmpty()) {
      return null;
    }
    List<VarkaVectorIR> level = terms;
    while (level.size() > 1) {
      List<VarkaVectorIR> next = new ArrayList<>((level.size() + 1) / 2);
      for (int i = 0; i + 1 < level.size(); i += 2) {
        next.add(add(level.get(i), level.get(i + 1)));
      }
      if (level.size() % 2 == 1) {
        next.add(level.get(level.size() - 1));
      }
      level = next;
    }
    return level.get(0);
  }

  /**
   * The lane calls {@code n}'s word lowers to, each operator once and its operands not counted:
   * its budget weight. It depends on the word and the limb count alone, so it is read from a
   * table computed once over two distinct columns; where an operand is itself a node of the
   * network (a right operand already masked to its low limb) the walk would share it, and the
   * table's count is the larger one. The table lowers under the default options and never asks
   * a node for its properties, since {@link WideMul#props()} calls this.
   */
  static int laneCalls(WideMul n) {
    int[] counts = switch (n.word()) {
      case LOW -> LOW_CALLS;
      case HIGH -> HIGH_CALLS;
    };
    return counts[n.rightOneLimb() ? 1 : 0];
  }

  /**
   * The lane calls {@code n}'s word lowers to, each operator once: its budget weight. The walk
   * shares by identity, as the emitter's does: the lowering reuses the nodes it holds in
   * variables, while equal nodes it builds for two uses are two emissions. A word constant is an
   * immediate where a bitwise operation takes it, but a broadcast where any other node does, so
   * the one the column sum of {@code 2^L} adds is one call. The count depends on the shape's
   * entry, not its magnitude nodes, so it is computed once per entry.
   */
  static int laneCalls(ScaleDown n) {
    String key = n.magnitude().size() + ":" + n.k() + ":" + n.round() + ":" + n.word() + ":r"
        + VarkaDecimalScale.BOUNDS.indexOf(n.bound());
    return SCALE_DOWN_CALLS.computeIfAbsent(key, k -> {
      Set<VarkaVectorIR> seen = Collections.newSetFromMap(new IdentityHashMap<>());
      seen.addAll(n.magnitude());
      return emittedCalls(lower(n, VarkaEmitOptions.DEFAULTS, Set.of()), seen);
    });
  }

  /** {@link #laneCalls(ScaleDown)}'s entry weights, by the fields that choose the network. */
  private static final Map<String, Integer> SCALE_DOWN_CALLS = new ConcurrentHashMap<>();

  /** {@link #calls}'s count of what {@code node} emits, its word constants counted. */
  private static int emittedCalls(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (node instanceof WordConst || !seen.add(node)) {
      return 0;
    }
    int count = 1;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (child instanceof WordConst && !(node instanceof BitOp)) {
        count += seen.add(child) ? 1 : 0;
      } else {
        count += emittedCalls(child, seen);
      }
    }
    return count;
  }

  /**
   * The lane calls {@code n}'s word lowers to, each operator once and its four children
   * not counted: its budget weight. It lowers under the default options and never asks a
   * node for its properties, since {@link PairMul#props} calls this.
   */
  static int laneCalls(PairMul n) {
    Set<VarkaVectorIR> seen = new HashSet<>(List.of(n.xLo(), n.xHi(), n.yLo(), n.yHi()));
    return calls(lower(n, VarkaEmitOptions.DEFAULTS, Set.of()), seen);
  }

  /** {@link #laneCalls} of each word, two limbs first, then one. */
  private static final int[] LOW_CALLS = laneCallsOf(Word.LOW);
  private static final int[] HIGH_CALLS = laneCallsOf(Word.HIGH);

  private static int[] laneCallsOf(Word word) {
    var x = new VarkaLeafNodes.ColumnRef(0, VarkaVectorIR.LaneType.LONG);
    var y = new VarkaLeafNodes.ColumnRef(1, VarkaVectorIR.LaneType.LONG);
    int[] counts = new int[2];
    for (int oneLimb = 0; oneLimb < 2; oneLimb++) {
      Set<VarkaVectorIR> seen = new HashSet<>(Set.of(x, y));
      counts[oneLimb] = calls(productWord(VarkaEmitOptions.DEFAULTS, x, y,
          word, oneLimb == 1, true, true, Set.of()), seen);
    }
    return counts;
  }

  private static int calls(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (node instanceof WordConst || !seen.add(node)) {
      return 0;
    }
    int count = 1;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      count += calls(child, seen);
    }
    return count;
  }

  private static VarkaVectorIR bit(BitOpKind op, VarkaVectorIR left, VarkaVectorIR right) {
    return new BitOp(op, left, right);
  }

  /** {@code v & (2^32 - 1)}, a value's low 32-bit limb. */
  private static VarkaVectorIR lowLimb(VarkaVectorIR v) {
    return bit(BitOpKind.AND, v, MASK);
  }

  /** {@code v >>> 32}, a value's high 32-bit limb. */
  private static VarkaVectorIR highLimb(VarkaVectorIR v) {
    return bit(BitOpKind.USHR, v, HALF);
  }

  /** {@code ~v}, every bit flipped. */
  private static VarkaVectorIR not(VarkaVectorIR v) {
    return bit(BitOpKind.XOR, v, ALL_ONES);
  }

  /** {@code sum + v}, or {@code v} where the column holds nothing yet. */
  private static VarkaVectorIR plus(VarkaVectorIR sum, VarkaVectorIR v) {
    return sum == null ? v : add(sum, v);
  }

  private static VarkaVectorIR mul(VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(IntOp.MUL, Overflow.WRAP, left, right);
  }

  private static VarkaVectorIR add(VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, left, right);
  }

  private static VarkaVectorIR sub(VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, left, right);
  }
}
