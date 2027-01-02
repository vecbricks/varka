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
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.LastDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Quarter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolCompare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolNullSafeEq;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeek;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeekIso;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.WeekDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.CanonicalBits;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.*;

/**
 * Reads {@code VarkaVectorIR.canonical} back into a tree, or the one-root DAG form
 * ({@code canonicalOneLine}, which a reproduction file holds for a deep shared shape): what a
 * reproduction file's replay (VARKA-315) rebuilds the failing kernel's shape key from.
 *
 * <p><b>Why the canonical form is enough.</b> The shape hash is SHA-256 over the outputs'
 * canonical renderings, the input and literal counts and the options, and the class cache serves
 * one class per hash, so two trees with one rendering already share one class: the rendering
 * carries everything the emitted bytes depend on. Two components are left out of it on purpose,
 * and the parser fills them by rule:
 *
 * <ul>
 *   <li>{@code ConstDivide}'s dividend bound, which changes no emitted byte (its javadoc): the
 *       int lane's is implied by the type, and a long-lane division is given
 *       {@code EXACT_DIVIDEND_BOUND}, the widest bound the node admits;</li>
 *   <li>{@code BoundedDivide}'s multiplier and shift, which {@code BoundedDivide.of} derives from
 *       the divisor and the bound the rendering carries.</li>
 * </ul>
 *
 * <p>A parse is checked by rendering it again: {@link #parse} refuses a string whose tree does not
 * render back to it exactly, so a node this parser reads wrongly is an error here rather than a
 * replay of another kernel. The round trip ({@code VarkaReproductionSuite}) reaches every record
 * of the sealed IR with no exemption, rebuilds each with every enum and boolean value its
 * constructor admits, and holds the parsed tree equal to the original, so a record or an enum
 * member without a case here fails it.
 */
public final class VarkaCanonicalIr {

  private static final Pattern RANGE = Pattern.compile("(-?\\d+)-(-?\\d+)");

  private final List<String> tokens;
  private int at;
  /** The nodes of a DAG rendering read so far, by id; null when reading a tree. */
  private final List<VarkaVectorIR> table;

  private VarkaCanonicalIr(String text, List<VarkaVectorIR> table) {
    this.tokens = tokenize(text);
    this.table = table;
  }

  /**
   * The tree {@code canonical} rendered as {@code text}, or the node a one-root DAG rendering
   * names; refuses anything else. A multi-root DAG is not read: a file holds one output a line.
   */
  public static VarkaVectorIR parse(String text) {
    if (text.startsWith("dag;") || text.startsWith("dag\n")) {
      return parseDag(text);
    }
    var parser = new VarkaCanonicalIr(text, null);
    VarkaVectorIR node = parser.node();
    if (parser.at != parser.tokens.size()) {
      throw new IllegalArgumentException("trailing text after the IR at token " + parser.at
          + " of " + text);
    }
    String again = VarkaVectorIR.canonical(node);
    if (!again.equals(text)) {
      throw new IllegalArgumentException("the IR does not render back as it was written: read "
          + text + ", rendered " + again);
    }
    return node;
  }

  /**
   * The one root of a DAG rendering ({@code VarkaVectorIR.canonicalDag}, its lines joined by
   * {@code ;} or newlines): each {@code id=line} is read with its child ids looked up in the nodes
   * before it, so a node shared by many parents is one object here too. Checked as the tree form
   * is: the root must render back as the same DAG.
   */
  private static VarkaVectorIR parseDag(String text) {
    String body = text.stripTrailing();
    if (body.contains(";") && body.contains("\n")) {
      throw new IllegalArgumentException("a DAG is written with ';' or with newlines, not both");
    }
    String[] lines = body.split("[;\n]");
    var table = new ArrayList<VarkaVectorIR>();
    String roots = lines[lines.length - 1];
    for (int i = 1; i < lines.length - 1; i++) {
      int eq = lines[i].indexOf('=');
      if (eq < 0 || !lines[i].substring(0, eq).equals(Integer.toString(table.size()))) {
        throw new IllegalArgumentException("not the next id of a DAG line: '" + lines[i] + "'");
      }
      var parser = new VarkaCanonicalIr(lines[i].substring(eq + 1), table);
      VarkaVectorIR node = parser.node();
      if (parser.at != parser.tokens.size()) {
        throw new IllegalArgumentException("trailing text in the DAG line '" + lines[i] + "'");
      }
      table.add(node);
    }
    if (!roots.startsWith("roots ") || roots.indexOf(' ', 6) >= 0) {
      throw new IllegalArgumentException("a DAG with one root was expected, got '" + roots + "'");
    }
    int root = Integer.parseInt(roots.substring(6));
    if (root < 0 || root >= table.size()) {
      throw new IllegalArgumentException("the DAG's root " + root + " is not a node");
    }
    VarkaVectorIR node = table.get(root);
    String again = VarkaVectorIR.canonicalDag(List.of(node)).stripTrailing().replace('\n', ';');
    if (!again.equals(text.stripTrailing().replace('\n', ';'))) {
      throw new IllegalArgumentException("the DAG does not render back as it was written");
    }
    return node;
  }

  private static List<String> tokenize(String text) {
    var out = new ArrayList<String>();
    int i = 0;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (c == ' ') {
        i++;
      } else if (c == '(' || c == ')') {
        out.add(String.valueOf(c));
        i++;
      } else {
        int start = i;
        while (i < text.length() && " ()".indexOf(text.charAt(i)) < 0) {
          i++;
        }
        out.add(text.substring(start, i));
      }
    }
    return out;
  }

  private String next() {
    if (at >= tokens.size()) {
      throw new IllegalArgumentException("the IR ends early");
    }
    return tokens.get(at++);
  }

  private void expect(String token) {
    String got = next();
    if (!got.equals(token)) {
      throw new IllegalArgumentException("expected '" + token + "' at token " + (at - 1)
          + ", got '" + got + "'");
    }
  }

  private Cond cond() {
    VarkaVectorIR node = node();
    if (node instanceof Cond c) {
      return c;
    }
    throw new IllegalArgumentException("a condition was expected, got " + node);
  }

  private long number() {
    return Long.parseLong(next());
  }

  private VarkaVectorIR node() {
    String token = next();
    if (!token.equals("(")) {
      if (table != null && token.chars().allMatch(Character::isDigit)) {
        int id = Integer.parseInt(token);
        if (id >= table.size()) {
          throw new IllegalArgumentException("a DAG line names node " + id + " before it is read");
        }
        return table.get(id);
      }
      return leaf(token);
    }
    String head = next();
    String[] parts = head.split(":");
    VarkaVectorIR node = switch (parts[0]) {
      case "addDays" -> new AddDays(node(), node());
      case "subDays" -> new SubDays(node(), node());
      case "guardedDay" -> new GuardedDay(node());
      case "guardedRange" -> {
        VarkaVectorIR child = node();
        long lo = number();
        long hi = number();
        yield new GuardedRange(child, lo, hi,
            parts.length > 1 ? Overflow.valueOf(parts[1]) : Overflow.FAIL);
      }
      case "widen" -> new WidenLane(node(), lane(parts));
      case "convert" -> new ConvertLane(node(), lane(parts));
      case "convertK" -> new ConvertLane(node(), lane(parts), true);
      case "bits" -> new ReinterpretLane(node(), lane(parts));
      case "narrow" -> new NarrowLane(node(), lane(parts));
      case "wdec" -> new WidenDecimal(node());
      case "idec" -> new VarkaDecimalNodes.InterleaveDecimal(node(), node());
      case "dateDiff" -> new DateDiff(node(), node());
      case "cmp" -> new Compare(CompareOp.valueOf(parts[1]), node(), node());
      case "nullSafeEq" -> new NullSafeEqual(node(), node());
      case "and" -> new And(cond(), cond());
      case "or" -> new Or(cond(), cond());
      case "not" -> new Not(cond());
      case "cross" -> new CrossLane(cond(), lane(parts));
      case "isNotNull" -> new IsNotNull(node());
      case "isNull" -> new IsNull(node());
      case "inRanges" -> new InRanges(node(), ranges(next()));
      case "if" -> new IfElse(cond(), node(), node());
      case "condValue" -> {
        Cond c = cond();
        yield new CondValue(c, c.laneType());
      }
      case "null" -> new VarkaLeafNodes.NullValue(lane(parts));
      case "bool-out" -> new BoolOutput(cond());
      case "condConst" -> condConst(parts);
      case "boolCmp" -> new BoolCompare(CompareOp.valueOf(parts[1]), cond(), cond());
      case "condIf" -> new CondIf(cond(), cond(), cond());
      case "boolNullSafeEq" -> new BoolNullSafeEq(cond(), cond());
      case "greatest" -> new Greatest(node(), node());
      case "least" -> new Least(node(), node());
      case "dayOfWeek" -> new DayOfWeek(node());
      case "weekDay" -> new WeekDay(node());
      case "dayOfWeekIso" -> new DayOfWeekIso(node());
      case "nextDay" -> new NextDay(node(), node());
      case "thursdayOf" -> new ThursdayOf(node());
      case "year" -> new Year(node());
      case "month" -> new Month(node());
      case "dayOfMonth" -> new DayOfMonth(node());
      case "quarter" -> new Quarter(node());
      case "dayOfYear" -> new DayOfYear(node());
      case "lastDay" -> new LastDay(node());
      case "truncDate" -> new TruncDate(node(), TruncLevel.valueOf(parts[1]));
      case "truncDateDynamic" -> new TruncDateDynamic(node(), node());
      case "weekOfYear" -> new WeekOfYear(node());
      case "addMonths" -> new AddMonths(node(), node());
      case "makeDate" -> new MakeDate(node(), node(), node(), parts[1].equals("ANSI"));
      case "int" -> new IntArith(IntOp.valueOf(parts[1]), Overflow.valueOf(parts[2]), node(),
          node());
      case "idiv" -> new IntDivide(VarkaVectorIR.DivKind.valueOf(parts[1]),
          Overflow.valueOf(parts[2]), node(), node());
      case "prem" -> {
        if (parts.length != 4 || !(parts[3].equals("lo") || parts[3].equals("hi"))) {
          throw new IllegalArgumentException("a pair remainder is prem:<kind>:<mode>:lo or :hi, "
              + "not '" + head + "'");
        }
        yield new PairRemainder(VarkaVectorIR.DivKind.valueOf(parts[1]),
            Overflow.valueOf(parts[2]), node(), node(), node(), node(),
            parts[3].equals("lo") ? VarkaVectorIR.Word.LOW : VarkaVectorIR.Word.HIGH);
      }
      case "neg" -> new IntNeg(Overflow.valueOf(parts[1]), node());
      case "abs" -> new IntNeg(Overflow.valueOf(parts[1]), node(), true);
      case "divc" -> {
        long divisor = Long.parseLong(parts[1]);
        VarkaVectorIR child = node();
        yield child.laneType() == LaneType.INT
            ? new ConstDivide(child, divisor)
            : new ConstDivide(child, divisor, ConstDivide.EXACT_DIVIDEND_BOUND);
      }
      case "divb" -> {
        String[] pair = parts[1].split("/");
        yield BoundedDivide.of(node(), Integer.parseInt(pair[0]), Integer.parseInt(pair[1]));
      }
      case "bit" -> new BitOp(BitOpKind.valueOf(parts[1]), node(), node());
      case "wmul" -> {
        boolean oneLimb = parts.length == 3 && parts[2].equals("1");
        if (!(parts[1].equals("lo") || parts[1].equals("hi"))
            || !(parts.length == 2 || oneLimb)) {
          throw new IllegalArgumentException("a wide product is wmul:lo or wmul:hi, then :1 "
              + "for one limb, not '" + head + "'");
        }
        yield new VarkaDecimalNodes.WideMul(node(), node(),
            parts[1].equals("lo") ? VarkaVectorIR.Word.LOW : VarkaVectorIR.Word.HIGH, oneLimb);
      }
      case "sdown2", "sdown4" -> {
        if (parts.length != 5 || !parts[4].startsWith("r")) {
          throw new IllegalArgumentException("a scale-down is sdown<words>:<k>:<round>:<word>"
              + ":r<rung>, not '" + head + "'");
        }
        int words = parts[0].equals("sdown2") ? 2 : 4;
        var magnitude = new ArrayList<VarkaVectorIR>(words);
        for (int i = 0; i < words; i++) {
          magnitude.add(node());
        }
        yield new ScaleDown(magnitude, Integer.parseInt(parts[1]),
            VarkaDecimalScale.BOUNDS.get(Integer.parseInt(parts[4].substring(1))),
            ScaleRound.valueOf(parts[2]), Integer.parseInt(parts[3]));
      }
      case "pmul2", "pmul4" -> {
        int at = 2;
        boolean rightLong = at < parts.length && parts[at].equals("l");
        if (rightLong) {
          at++;
        }
        boolean unsigned = at < parts.length && parts[at].equals("u");
        if (unsigned) {
          at++;
        }
        if (at != parts.length) {
          throw new IllegalArgumentException("a pair product is pmul<words>:<word>, then :l "
              + "for a long right and :u for the unsigned reading, in that order, not '"
              + head + "'");
        }
        int words = parts[0].equals("pmul2") ? 2 : 4;
        yield new VarkaDecimalNodes.PairMul(node(), node(), node(), node(), words,
            Integer.parseInt(parts[1]), rightLong, unsigned
                ? VarkaDecimalNodes.PairMul.Sign.UNSIGNED : VarkaDecimalNodes.PairMul.Sign.TWOS);
      }
      case "bitCount" -> new BitCount(node());
      case "clock" -> new ClockField(node(), VarkaClockTurn.valueOf(parts[1]));
      case "math" -> new MathUnary(MathFn.valueOf(parts[1]), node());
      case "fma" -> new Fma(node(), node(), node());
      case "lookup" -> new TableLookup(node(), table(next()));
      case "frem" -> new FloatRemainder(node(), node());
      case "math2" -> new MathBinary(MathFn.valueOf(parts[1]), node(), node());
      case "finish" -> {
        VarkaVectorIR vector = node();
        Cond rare = cond();
        VarkaVectorIR left = node();
        yield new MathFinish(MathFn.valueOf(parts[1]), rare, vector, left, node());
      }
      case "round" -> new RoundToIntegral(RoundMode.valueOf(parts[1]), node(),
          parts.length > 2 && parts[2].equals("long")
              ? VarkaVectorIR.LaneType.LONG : VarkaVectorIR.LaneType.DOUBLE);
      // An unscaled answer renders its precision after the name: UNSCALED10.
      case "roundScale" -> parts[3].startsWith(ScaleOut.UNSCALED.name())
          ? new RoundToScale(ScaleMode.valueOf(parts[1]), Integer.parseInt(parts[2]), node(),
              ScaleOut.UNSCALED,
              Integer.parseInt(parts[3].substring(ScaleOut.UNSCALED.name().length())))
          : new RoundToScale(ScaleMode.valueOf(parts[1]), Integer.parseInt(parts[2]), node(),
              ScaleOut.valueOf(parts[3]));
      case "canon" -> CanonicalFloat.of(node());
      case "canonBits" -> new CanonicalBits(node());
      case "hash" -> new HashStep(HashMix.valueOf(parts[1]), node(), node());
      case "toLocal" -> new VarkaZoneNodes.ToLocal(node(), Integer.parseInt(parts[1]));
      case "toInstant" -> new VarkaZoneNodes.ToInstant(node(), Integer.parseInt(parts[1]),
          VarkaZoneNodes.Resolve.valueOf(parts[2]));
      case "toInstantKept" ->
          new VarkaZoneNodes.ToInstantKept(node(), node(), Integer.parseInt(parts[1]));
      default -> throw new IllegalArgumentException("no IR node is rendered as '" + head + "'");
    };
    expect(")");
    return node;
  }

  /** A conversion head's target lane, as in {@code widen:LONG} or {@code narrow:BYTE}. */
  private static LaneType lane(String[] parts) {
    if (parts.length != 2) {
      throw new IllegalArgumentException("a conversion names its target lane: " + parts[0]);
    }
    return LaneType.valueOf(parts[1]);
  }

  /**
   * {@code condConst:TRUTH}, with {@code :long} or another lane after it off the int lane: a head
   * with no children, so the closing parenthesis follows it.
   */
  private static CondConst condConst(String[] parts) {
    if (parts.length < 2 || parts.length > 3) {
      throw new IllegalArgumentException("not a condition constant: '" + String.join(":", parts)
          + "'");
    }
    LaneType lane = parts.length == 3
        ? LaneType.valueOf(parts[2].toUpperCase(Locale.ROOT)) : LaneType.INT;
    return new CondConst(Truth.valueOf(parts[1]), lane);
  }

  /**
   * {@code col:N}, {@code lit:N} or {@code bool:N}, each with {@code :long} on the long lane, or
   * {@code dec:N:long:pP} or {@code dec:N:int:pP}, a decimal column, which always names its lane
   * and its precision, or
   * {@code decw:N:lo:pP} and {@code decw:N:hi:pP}, the two words of a 128-bit one,
   * {@code decp:N:pP}, the pair they project, which no analysed tree holds (it parses so that
   * the renderer's round trip covers every record), or
   * {@code wconst:V:long}, a lowering's word constant.
   */
  private static VarkaVectorIR leaf(String token) {
    String[] parts = token.split(":");
    if (parts[0].equals("decp")) {
      if (parts.length != 3 || !parts[2].startsWith("p")) {
        throw new IllegalArgumentException("not a decimal pair: '" + token + "'");
      }
      // The record refuses a precision outside 19 to 38.
      return new VarkaLeafNodes.DecimalPair(Integer.parseInt(parts[1]),
          Integer.parseInt(parts[2].substring(1)));
    }
    if (parts[0].equals("decw")) {
      if (parts.length != 4 || !parts[3].startsWith("p")
          || !(parts[2].equals("lo") || parts[2].equals("hi"))) {
        throw new IllegalArgumentException("not a decimal word leaf: '" + token + "'");
      }
      // The record refuses a precision outside 19 to 38.
      return new VarkaLeafNodes.DecimalWord(Integer.parseInt(parts[1]),
          parts[2].equals("lo") ? VarkaVectorIR.Word.LOW : VarkaVectorIR.Word.HIGH,
          Integer.parseInt(parts[3].substring(1)));
    }
    if (parts[0].equals("wconst")) {
      if (parts.length != 3) {
        throw new IllegalArgumentException("not a word constant: '" + token + "'");
      }
      // The record refuses a lane other than the long one.
      return new VarkaLeafNodes.WordConst(Long.parseLong(parts[1]),
          LaneType.valueOf(parts[2].toUpperCase(Locale.ROOT)));
    }
    if (parts[0].equals("dec")) {
      if (parts.length != 4 || !parts[3].startsWith("p")) {
        throw new IllegalArgumentException("not a decimal leaf: '" + token + "'");
      }
      // The record refuses a lane other than the long or the int one, and a precision outside 1 to
      // 18 (9 on the int lane).
      return new DecimalColumn(Integer.parseInt(parts[1]),
          LaneType.valueOf(parts[2].toUpperCase(Locale.ROOT)),
          Integer.parseInt(parts[3].substring(1)));
    }
    if (parts.length < 2 || parts.length > 3) {
      throw new IllegalArgumentException("not a leaf: '" + token + "'");
    }
    int index = Integer.parseInt(parts[1]);
    LaneType lane = parts.length == 3
        ? LaneType.valueOf(parts[2].toUpperCase(Locale.ROOT)) : LaneType.INT;
    return switch (parts[0]) {
      case "col" -> new ColumnRef(index, lane);
      case "lit" -> new LiteralSlot(index, lane);
      case "bool" -> new BoolColumn(index, lane);
      default -> throw new IllegalArgumentException("not a leaf: '" + token + "'");
    };
  }

  /** {@code lo-hi,lo-hi,...}, either bound possibly negative. */
  private static List<Integer> ranges(String text) {
    var bounds = new ArrayList<Integer>();
    for (String range : text.split(",")) {
      Matcher m = RANGE.matcher(range);
      if (!m.matches()) {
        throw new IllegalArgumentException("not a range: '" + range + "'");
      }
      bounds.add(Integer.parseInt(m.group(1)));
      bounds.add(Integer.parseInt(m.group(2)));
    }
    return bounds;
  }

  /** The hex bits of a lookup table's entries, comma separated. */
  private static List<Long> table(String text) {
    var bits = new ArrayList<Long>();
    for (String entry : text.split(",")) {
      bits.add(Long.parseUnsignedLong(entry, 16));
    }
    return bits;
  }
}
