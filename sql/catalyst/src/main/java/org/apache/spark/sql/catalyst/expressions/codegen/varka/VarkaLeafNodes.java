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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.ALL_TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.types.Decimal;

/**
 * The IR's leaf nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaLeafNodes {

  /**
   * The input column at {@code ordinal}, loaded once per lane group however often it is used,
   * into a lane of {@code lane}'s width.
   *
   * <p>The one-argument form is the int lane, which every column the compiler admits today is
   * on; it keeps the several hundred int-lane trees in the suites reading as they did.
   */
  record ColumnRef(int ordinal, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ColumnRef {
      Objects.requireNonNull(lane, "lane");
    }

    public ColumnRef(int ordinal) {
      this(ordinal, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A leaf: its load is paid once per column, not per node. A column stands in every
      // restricted position.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal), 0,
          getClass().getSimpleName() + '/' + lane, EnumSet.allOf(VarkaOperandPosition.class),
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A {@code DECIMAL(p, s)} column with {@code p <= 18}, read as its unscaled values on the long
   * lane (VARKA-347). Arrow holds every decimal in a sixteen-byte slot, the low word first and its
   * sign extension next, so the leaf loads two vectors of slots per lane group and keeps the low
   * words. The scale is not here: the values are unscaled, and the nodes above carry the scale.
   * With {@code p <= 9} it can also be read on the int lane, twice the rows a register for every
   * node above it: the int arm (VARKA-347 2.3), which loads the slots as long vectors, checks
   * them there and narrows the low words into one int vector. The check bounds every value
   * within 9 digits, so the narrowing is exact.
   *
   * <p>The leaf also checks every valid slot for one that does not hold a value of the type: a
   * high word that is not the low word's sign (the value is then at least 2^63 in magnitude), or
   * a low word with more than {@code precision} digits. What Spark answers on such a slot depends
   * on how it reads the batch: the Arrow cache's row reader takes the low word with no check,
   * and {@code ArrowColumnVector}'s decimal accessor raises. A batch with such a slot declines
   * with {@code STATUS_DECIMAL_SLOT}, and the fallback reads it as vanilla Spark reads that
   * source: the low word over the Arrow cache, through the accessor (raising) over any other
   * (VARKA-365, which records one known limit). A null slot is never read by Spark, so whatever
   * it holds never declines. The check is part of the leaf rather than a node above it because
   * without it the leaf would compute over a slot Spark may raise on, and it is unconditional, as
   * {@link GuardedRange}'s is.
   *
   * <p>It renders as {@code dec:} with the ordinal, the lane and the precision, so it shares no
   * kernel with a {@code BIGINT} {@link ColumnRef} of the same ordinal, and two precisions, whose
   * bounds are constants in the code, take two classes.
   */
  record DecimalColumn(int ordinal, LaneType lane, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    /**
     * The widest precision whose unscaled values fit a long, {@code 10^18 - 1 < 2^63}: Spark's own
     * {@code Decimal.MAX_LONG_DIGITS}, the precision up to which its readers and writers keep an
     * unscaled long.
     */
    public static final int MAX_LONG_PRECISION = Decimal.MAX_LONG_DIGITS();

    /**
     * The widest precision whose unscaled values fit an int, {@code 10^9 - 1 < 2^31}: the
     * precision up to which the int arm reads the column on the int lane (VARKA-347 2.3).
     */
    public static final int MAX_INT_PRECISION = 9;

    public DecimalColumn {
      Objects.requireNonNull(lane, "lane");
      if (lane != LaneType.LONG && lane != LaneType.INT) {
        throw VarkaErrors.illegalArgument("a decimal column is read on the long or the int lane, "
            + "not " + lane);
      }
      int widest = lane == LaneType.INT ? MAX_INT_PRECISION : MAX_LONG_PRECISION;
      if (precision < 1 || precision > widest) {
        throw VarkaErrors.illegalArgument("a decimal column on the " + lane.name()
            .toLowerCase(Locale.ROOT) + " lane has a precision from 1 to " + widest
            + ", not " + precision);
      }
    }

    /**
     * The largest unscaled value of the precision, {@code 10^precision - 1}, from Spark's own
     * table of powers; its negation is the smallest.
     */
    public long bound() {
      return Decimal.POW_10()[precision] - 1L;
    }

    @Override
    public VarkaNodeProps props() {
      // The load is paid as a leaf's, and the rest per node: the second of its two loads,
      // the two shuffles that take the low and the high words, the sign shift and its
      // compare, and the add and unsigned compare of the digit check. The OR that gathers
      // the compares is a mask call, not a lane call. An unscaled decimal is no day count,
      // month count, weekday or level. On the int lane (VARKA-347 2.3): the three loads past
      // the first, the four shuffles, the sign shift, its compare, the add and the unsigned
      // compare of each half, the two L2I and the OR that splices them.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          lane == LaneType.INT ? 18 : 7, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * One word of a {@code DECIMAL(p, s)} column with {@code 19 <= p <= 38}, on the long lane
   * (VARKA-359): {@code LOW} the unscaled value's low 64 bits, which the pair's comparisons read
   * unsigned, {@code HIGH} its high 64 bits, signed, so {@code v = hi * 2^64 + lo}. Arrow's
   * sixteen-byte slot holds exactly these two words, the low first, so a lane group's two
   * vectors of slots de-interleave into a vector of low words and one of high words by the
   * same two rearranges {@link DecimalColumn}'s load takes.
   *
   * <p>The two words of one column share one load: whichever a body visits first loads both
   * vectors of slots, takes both rearranges, parks both words and checks the slots; the other
   * word, and every later visit, reads its parked local ({@code VarkaVectorWalk}'s pair load).
   * The check declines a batch with a valid slot outside {@code [-(10^p - 1), 10^p - 1]}, which
   * Spark's column reader raises on, as {@link DecimalColumn}'s does; a null slot never
   * declines. Every slot is a value of 128 bits, so there is no high-word check here.
   *
   * <p>It renders as {@code decw:} with the ordinal, the word and the precision, so it shares
   * no kernel with a {@link DecimalColumn} or a {@code BIGINT} column of the same ordinal, and
   * two precisions, whose bounds are constants in the code, take two classes.
   */
  record DecimalWord(int ordinal, Word word, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DecimalWord {
      Objects.requireNonNull(word, "word");
      DecimalPair.require(ordinal, precision);
    }

    /**
     * The pair this word projects: the one node that loads, checks and parks both words of the
     * column, and whose locals ({@code Slots.decimalTmp}) and load flag
     * ({@code Slots.pairLoaded}) both words key by. It is derived, not a child: the walks read a
     * word as a leaf, and only the passes that plan the load ask for its pair.
     */
    public DecimalPair pair() {
      return new DecimalPair(ordinal, precision);
    }

    /** The column's other word. */
    public DecimalWord sibling() {
      return new DecimalWord(ordinal, word == Word.LOW ? Word.HIGH : Word.LOW, precision);
    }

    /** The words of the largest unscaled value of the precision, {@code 10^p - 1}. */
    public DecimalWords bound() {
      return pair().bound();
    }

    @Override
    public VarkaNodeProps props() {
      // The two words share one load a body, which the first visit of either emits whole;
      // each word weighs the whole load (the pair's weight), so that a body holding one word is
      // never under-charged, and GroupOps takes it back from the second word of a column.
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT, getClass().getSimpleName() + '/' + word,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The load of a {@code DECIMAL(p, s)} column with {@code 19 <= p <= 38} (VARKA-359): both
   * vectors of sixteen-byte slots of a lane group, the two rearranges that take the low and the
   * high words, their parking in the pair's own four locals, and the digit check of the slots.
   * The two {@link DecimalWord}s project it: whichever a body visits first runs the load and the
   * check ({@code VarkaVectorWalk.emitDecimalWord}), and every later visit of either reads its
   * parked local. So the pair is the one place that says which locals a column owns, whether a
   * body has loaded it, what the load weighs and which refusal it raises; the words key their
   * locals, their load flag and their refusal by it.
   *
   * <p>It is never an operand and no tree holds it. {@code m8/VARKA-359.md} 2.2 refuses a pair as
   * a value inside the tree, and this node is not one: the lowerings are written over the two
   * words as long-lane leaves and read the same whether those are leaves or projections, the
   * budget, the validity passes and liveness read a word as a leaf of height 0 and one node, and
   * {@link #refusal} is the only fact the analysis takes from the pair. A pair that reaches a
   * walk is refused by name, so a tree that holds one is a construction error.
   *
   * <p>It renders as {@code decp:<ordinal>:p<precision>}, which no kernel's class name carries,
   * since a word renders as {@code decw:}.
   */
  record DecimalPair(int ordinal, int precision) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DecimalPair {
      require(ordinal, precision);
    }

    /** The ordinal and precision rules of a pair and of each of its words, held once. */
    static void require(int ordinal, int precision) {
      if (ordinal < 0) {
        throw VarkaErrors.illegalArgument("a decimal column's ordinal is not negative: "
            + ordinal);
      }
      DecimalWords.requirePairPrecision(precision);
    }

    /** The words of the largest unscaled value of the precision, {@code 10^p - 1}. */
    public DecimalWords bound() {
      return DecimalWords.bound(precision);
    }

    /** The column's low word. */
    public DecimalWord low() {
      return new DecimalWord(ordinal, Word.LOW, precision);
    }

    /** The column's high word. */
    public DecimalWord high() {
      return new DecimalWord(ordinal, Word.HIGH, precision);
    }

    /**
     * What a slot outside the bound raises: the check the load makes, which the analysis
     * registers for each word the walk visits, since whichever a body visits first emits it.
     */
    Analysis.Refusal refusal() {
      return Analysis.Refusal.DECIMAL_SLOT;
    }

    @Override
    public VarkaNodeProps props() {
      // The pair's own weight: the shared load, which a word charges whole (see DecimalWord).
      return new VarkaNodeProps(NEVER, false, new Validity.Input(ordinal),
          VarkaEmitBudget.DECIMAL_PAIR_LOAD_WEIGHT, getClass().getSimpleName(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * The runtime scalar argument at {@code index}, broadcast into every lane once per call,
   * outside the loop, into a lane of {@code lane}'s width.
   *
   * <p><b>One index space per lane.</b> {@code index} addresses the table its own lane owns -
   * the {@code int[]} of the seven-argument {@link VarkaFusedKernel#run} at the int lane, and
   * the {@code long[]} of the eight-argument one at the long lane - and {@link VarkaShapeKey}
   * carries one literal count, because a class holds one species and so reads one table.
   *
   * <p>The one-argument form is the int lane, as {@link ColumnRef}'s is.
   */
  record LiteralSlot(int index, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public LiteralSlot {
      Objects.requireNonNull(lane, "lane");
    }

    public LiteralSlot(int index) {
      this(index, LaneType.INT);
    }

    @Override
    public VarkaNodeProps props() {
      // A leaf: its broadcast is paid once per literal, not per node.
      return new VarkaNodeProps(NEVER, false, ALL_TRUE, 0, getClass().getSimpleName() + '/' + lane,
          VarkaOperandPosition.LITERAL_FILLS, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A constant the emitter writes into the code, not a slot of the literal table: a mask or a
   * shift count of a lowered network (`VARKA-506.md` 2.1), which must be a constant in C2's graph
   * for the matcher to see it. A {@link LiteralSlot} is a broadcast of a table load, so a
   * {@code MulVL} over a limb masked by one is the emulation and not {@code vpmuludq}
   * (`VARKA-361.md` 0.7). A lowering builds it; no compiler arm does, since a SQL literal is a
   * slot. Its value is in the shape, as an {@link InRanges} bound is, and it is valid on every
   * lane. Only the long lane takes one.
   */
  record WordConst(long value, LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WordConst {
      if (lane != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("a word constant is on the long lane, not " + lane);
      }
    }

    public WordConst(long value) {
      this(value, LaneType.LONG);
    }

    @Override
    public VarkaNodeProps props() {
      // A constant in the code, valid on every lane, an immediate of its operator.
      return new VarkaNodeProps(NEVER, false, ALL_TRUE, 0,
          getClass().getSimpleName() + '/' + lane, FILLS_NOTHING, RESTRICTS_NOTHING,
          LongNarrowReader.NONE);
    }
  }

  /**
   * The null of a value lane: a value that is null on every row, its vector zero and its
   * validity word all clear. It is the branch a {@code CASE WHEN} without an {@code ELSE} lacks
   * and the {@code NULL} of {@code IF(c, x, NULL)}, which is what {@code nullif} and
   * {@code nullifzero} become after the optimizer (`VARKA-333.md` 3.2). It reads nothing and holds
   * no slot, so it is structure and in the shape, as {@link CondConst} is. A null from valid
   * inputs, which a dense body cannot hold: {@code Analysis} sets {@code nullsFromValidInputs}
   * for a kernel holding one, so every batch takes the masked body, where the blend of
   * {@link IfElse} answers null wherever it chooses this branch. Every value lane carries it
   * ({@code nullif} over a {@code TINYINT} or {@code SMALLINT}, a {@code DOUBLE} or a
   * {@code TIMESTAMP_NTZ}): the emission is lane-generic, a broadcast zero in the lane's own
   * species, and no consumer reads the zero of a lane whose validity word is clear.
   */
  record NullValue(LaneType lane) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NullValue {
      Objects.requireNonNull(lane, "lane");
    }

    @Override
    public VarkaNodeProps props() {
      // Its broadcast zero; the all-clear word is a scalar store, written by the node
      // itself and so not a function of the input bitmaps.
      return new VarkaNodeProps(NEVER, false, OWN, 1, getClass().getSimpleName() + '/' + lane,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
