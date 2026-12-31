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
package org.apache.spark.sql.execution.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.VarkaSessionEmit;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The baseline for {@code DECIMAL} before Varka has a lane for it (VARKA-377): Spark's row path
 * over an Arrow-cached table, in four sections per precision and null density, so that the
 * decimal lanes' rows report what they change against a committed file.
 *
 * <p>The three precisions are {@code DECIMAL(9, 2)}, {@code DECIMAL(18, 4)} and
 * {@code DECIMAL(38, 10)}: the widest that fits an int, the widest that fits a long, and one that
 * needs 128 bits, so the 18-to-19 boundary is inside the baseline. Spark's generated code keeps a
 * decimal of precision 18 or less as an unscaled long and a wider one as a {@code BigDecimal},
 * but reading the cached table through {@code ArrowColumnVector} builds a {@code BigDecimal} for
 * every value at every precision, and a {@code Decimal} made from one keeps it rather than the
 * long, so compares and arithmetic take the {@code BigDecimal} path at every precision too. A gap
 * between the precisions here is the cost of larger {@code BigDecimal}s, not of a long against
 * 128 bits; the boundary is in the baseline for the lanes, which do change representation there.
 *
 * <p>The sections are a comparison ({@code x < y} as a filter), an arithmetic chain of three nodes
 * ({@code (x + y) * z - x}, whose result type Spark widens at each node, so that even at
 * {@code DECIMAL(9, 2)} its product is {@code DECIMAL(20, 2)}, past a long), a cast and a choice
 * ({@code CASE WHEN x < y THEN x ELSE y END}), each with no nulls and with one row in ten null.
 * The cast goes to the next precision up: {@code DECIMAL(9, 2)} to {@code DECIMAL(18, 4)} and
 * {@code DECIMAL(18, 4)} to {@code DECIMAL(38, 10)}. {@code DECIMAL(38, 10)} has no wider decimal,
 * so it is cast down to {@code DECIMAL(18, 4)}, which crosses the same boundary the other way
 * and rounds away six digits of scale by {@code ROUND_HALF_UP}, as Spark's cast does. The three
 * casts are the baselines of the rows that build them: the 64-bit cast (row 350), the widening
 * into the 128-bit pair (row 360) and the narrowing back to a long (row 364). No value overflows
 * its target, since an overflow raises under ANSI and is null under LEGACY, and either would stop
 * the timed run or fail the queries suite's check that no section over the null-free columns
 * answers a null.
 *
 * <p>Four more sections time the two {@code TIME} producers whose result is a decimal of
 * precision 18 or less, the first output a kernel would write into Arrow's sixteen-byte slots
 * (VARKA-157): {@code time_to_seconds(t)}, a {@code DECIMAL(14, 6)}, and {@code extract(SECOND
 * FROM t)}, a {@code DECIMAL(8, 6)} at {@code TIME(6)}, each as a projection over a
 * {@code TIME(6)} column with no nulls and with one row in ten null. Spark computes the first
 * through a {@code Decimal} division and the second through a {@code Double} turned into a
 * {@code BigDecimal}, per row. The times spread over the whole day and fill all six digits of the
 * fraction, so the second's fraction is never zero by construction. {@code TIME} is behind a flag
 * whose default is whether the JVM is a test's, which a benchmark's is not, so both sessions turn
 * it on.
 *
 * <p>Twenty-four more sections time the operators of the 128-bit lane pair (VARKA-359) that the
 * four above leave out, at {@code DECIMAL(38, 10)} and at {@code DECIMAL(20, 2)}, a precision just
 * past a long, each with no nulls and with one row in ten null: {@code x IN (c1, c2, c3)}, {@code x
 * <=> y}, {@code x IS NULL} (over the column with no null with the scan's batch pruning off),
 * {@code -x < y} and {@code abs(x) < y} as filters, and {@code x < y} as a projected value. A
 * negation or {@code abs} is timed under a comparison, since alone it is as fast as a copy. The
 * three literals of {@code IN} are of the column's scale, so coercion leaves the column as it is;
 * like {@code x <=> y} over independent columns, the filter selects next to no row, and the time is
 * the test's. The {@code DECIMAL(20, 2)} columns are an {@code x} and a {@code y} whose integer
 * parts reach five times ten to the seventeenth, so most unscaled values are past a long and the
 * high word holds real bits there too.
 *
 * <p>Thirty-six more sections time the 64-bit decimal forms the equal-scale comparison leaves out
 * (VARKA-348, VARKA-349), each with no nulls and with one row in ten null. At {@code DECIMAL(9,
 * 2)} and at {@code DECIMAL(18, 4)}: {@code x < w}, with {@code w} at another scale
 * ({@code DECIMAL(9, 4)} and {@code DECIMAL(10, 2)}, so that the common type is {@code
 * DECIMAL(11, 4)} and {@code DECIMAL(18, 4)} and one side is rescaled), {@code x IN (c1, c2,
 * c3)}, {@code x <=> y}, {@code -x < y} and {@code abs(x) < y} as filters, and {@code x < y} as a
 * projected value, the same shapes as the lane pair's but for the null test. At {@code DECIMAL(9,
 * 2)} only, the arithmetic whose result stays within 18 digits: {@code x + y < z}, {@code x - w >
 * 0} and {@code x8 * y < z} as filters, {@code x8} a {@code DECIMAL(8, 2)} whose product with
 * {@code y} is a {@code DECIMAL(18, 4)}, and {@code x + y}, {@code x - w} and {@code x8 * y} as
 * projections. The columns {@code w9}, {@code w18} and {@code x8} come after {@code x20} and
 * {@code y20} in the table, with integer parts at half their types' ranges.
 *
 * <p>Sixteen more sections time the decimal remainders by a column (VARKA-577), {@code x % y}
 * and {@code pmod(x, y)} as projections at {@code DECIMAL(9, 2)}, {@code DECIMAL(18, 4)},
 * {@code DECIMAL(38, 10)} and {@code DECIMAL(20, 2)}, each with no nulls and with one row in ten
 * null. Spark computes them through {@code BigDecimal.remainder} per row at every precision.
 *
 * <p>Twenty-two more sections time the decimal arithmetic whose result is past a long while its
 * operands are not, or are just past one (VARKA-360, VARKA-361), each with no nulls and with one
 * row in ten null. Row 360's sums: {@code x + y} and {@code x - w} at {@code DECIMAL(20, 2)},
 * {@code w} a {@code DECIMAL(20, 4)}, {@code x + y} at {@code DECIMAL(38, 2)}, whose sum Spark
 * caps at precision 38, and {@code l + x9} and {@code l + x18}, {@code l} a {@code BIGINT} that
 * type coercion casts to {@code DECIMAL(20, 0)}, as projections, and {@code x + y < z} at
 * {@code DECIMAL(20, 2)} as a filter. Row 361's products: {@code x * y} and {@code x * (1 - y)}
 * at {@code DECIMAL(15, 2)}, TPC-H's price and discount type, a {@code DECIMAL(31, 4)} and,
 * {@code 1 - y} being a {@code DECIMAL(16, 2)}, a {@code DECIMAL(32, 4)}, the second being TPC-H
 * q1's form, and {@code l * x9} and {@code l * x18}, a {@code DECIMAL(30, 2)} and a {@code
 * DECIMAL(38, 4)}, as projections, and {@code x * y < z} at {@code DECIMAL(15, 2)} as a filter.
 * Their columns ({@link #WIDE_COLUMNS} and {@code l}) come after the earlier sections' columns,
 * so the values of those sections stay as their results files have them.
 *
 * <p>Forty more sections time the casts of a decimal of precision 18 or less to and from the
 * other numeric types (VARKA-350, VARKA-366), each with no nulls and with one row in ten null,
 * every one in range for the mode it runs in, since an ANSI section that raised would time the
 * error. At {@code DECIMAL(9, 2)}: {@code CAST(x AS BIGINT)}, {@code CAST(x AS INT)} under
 * LEGACY and ANSI, {@code try_cast(x AS SMALLINT)}, past the range on most rows by design, as the
 * integer parts reach five million, {@code CAST(x AS DOUBLE)}, {@code CAST(x AS FLOAT)},
 * {@code CAST(x AS DECIMAL(9, 0))}, a rescale down by two digits that rounds {@code HALF_UP},
 * and {@code CAST(x AS BOOLEAN)} as a filter, with constraint propagation off so that no
 * inferred {@code IS NOT NULL} test sits beside it. At {@code DECIMAL(18, 4)}, whose unscaled
 * values mostly lie above {@code 2^53}: {@code CAST(x AS BIGINT)}, {@code CAST(x AS INT)} under
 * LEGACY only, its values being past the int range, {@code CAST(x AS DOUBLE)},
 * {@code CAST(x AS FLOAT)} and {@code CAST(x AS DECIMAL(18, 2))}, a rescale down by two digits.
 * Over {@link #CAST_COLUMNS}: {@code CAST(x AS FLOAT)} at {@code DECIMAL(15, 4)}, and at
 * {@code DECIMAL(18, 14)} {@code CAST(x AS INT)} under ANSI, {@code try_cast(x AS INT)},
 * {@code CAST(x AS DOUBLE)} and {@code CAST(x AS FLOAT)}; and over the {@code BIGINT} column
 * {@code l16}, below {@code 10^16} in magnitude, {@code CAST(l AS DECIMAL(18, 2))} under LEGACY
 * and ANSI. Their columns come after {@code l}. The casts to an integral type, the casts
 * between decimals, the filter and the {@code BIGINT} casts into a decimal fuse whole (VARKA-350)
 * where the session takes a 64-bit kernel's masks; so does {@code CAST(x AS DOUBLE)} at
 * {@code DECIMAL(9, 2)}, where the session's emit level admits a BIGINT conversion (VARKA-350);
 * the other floating targets run on the row path. Of the fused ones,
 * {@code CAST(x AS DECIMAL(18, 2))} at {@code DECIMAL(18, 4)} times the fallback: its
 * rounding division guards the magnitude below {@code 2^54}, which most of {@code x18}'s values
 * lie past, so its kernel declines every batch to the row engine.
 *
 * <p>Eight more sections time the decimal products past a long whose scale Spark keeps
 * (VARKA-362), each with no nulls and with one row in ten null: {@code x20 * y17s2}, a
 * {@code DECIMAL(38, 4)} that always fits 128 bits, {@code w20 * l}, a {@code DECIMAL(38, 2)} of
 * a lane pair times a {@code BIGINT}, and {@code x38s2 * w38s2}, a {@code DECIMAL(38, 4)} of two
 * full-width types, as projections, and {@code x20 * y17s2 < z20} as a filter. The shortcut
 * product, whose operands' digits sum to 38 or fewer, and its filter fuse whole where the session
 * takes a 64-bit kernel's masks; the two checked products run on the row path until part 362b.
 * The last two products' types allow more than 38 digits, so Spark checks them against
 * {@code 10^38}; their columns' integer parts keep every value inside the type, since an
 * overflow would raise under ANSI. Their columns ({@link #PRODUCT_COLUMNS}) come after
 * {@code l16}.
 *
 * <p>Six more time the shapes whose scale Spark cuts past 38 digits (VARKA-363), as projections
 * at both null densities: {@code x19s8 * y19s8}, a {@code DECIMAL(39, 16)} capped to
 * {@code DECIMAL(38, 15)}, its product within 128 bits and rounded by one digit;
 * {@code x38 * y38} at {@code DECIMAL(38, 10)}, a {@code DECIMAL(77, 20)} capped to
 * {@code DECIMAL(38, 6)}, a 256-bit product rounded by fourteen digits with a live {@code 10^38}
 * check; and {@code x38 + y38}, a {@code DECIMAL(39, 10)} capped to {@code DECIMAL(38, 9)}, the
 * equal-scale capped sum rounded by one digit. Part 363a3 fuses the product within 128 bits and
 * the one-scale sum, each cut by one digit, where the session takes a 64-bit kernel's masks, and
 * part 363b2 fuses the 256-bit cut product. Their columns
 * ({@link #CUT_COLUMNS}) come after those of {@link #PRODUCT_COLUMNS}.
 *
 * <p>Four more time the casts of a decimal to an interval (VARKA-103) at both null densities:
 * {@code CAST(x AS INTERVAL DAY)} at {@code DECIMAL(9, 2)}, a product, and
 * {@code CAST(x AS INTERVAL SECOND)} at {@code DECIMAL(18, 14)}, the day split's two divisions.
 *
 * <p>Each section has two arms, named so the labels survive the lanes landing:
 * {@code spark row path (varka off)}, a session without the Varka rule, and {@code varka on}, a
 * session with it. Where nothing fuses both are the row path, so they should tie.
 *
 * <p>A baseline is only one while nothing fuses: before any section is timed, the run checks
 * each section's plan on the Varka session against the section's {@link Fusion} class, the
 * record of how much of it a row has fused, and fails when the plan's class differs
 * ({@link VarkaSqlBenchmarkBase#requireBaseline(SparkSession, String, String, Fusion)}). A
 * section is {@code NONE} when no Varka node plans it and {@code WHOLE} when no row operator
 * evaluates any of it. Row 347's reader fuses the
 * comparison at precisions 9 and 18, whose two columns share a scale, and {@code x <=> y}
 * there, and with row 27's boolean output the projected {@code x < y}, so those twelve
 * sections are {@code WHOLE} and time a kernel on the varka on arm. Row 348 fuses the rescaled
 * comparison, {@code -x < y} and {@code abs(x) < y} at both precisions, twelve more
 * {@code WHOLE} sections. The two TIME producers fuse through the decimal store (VARKA-157), so
 * their sections, one of each in every density, are {@code WHOLE} too, and so are the three
 * arithmetic filters at both densities (VARKA-349). The lane pair's reading half (VARKA-359)
 * fuses whole the comparison at precision 38 and, at 38 and 20, {@code x <=> y},
 * {@code x IS NULL} and the projected {@code x < y}, its value half's conditions
 * {@code x IN (c1, c2, c3)}, {@code -x < y} and {@code abs(x) < y}, and the choice at precision
 * 38 as an output, through the pair's store. Row 360's sum at one scale fuses whole, its words
 * added with the carry (VARKA-360): the filter {@code x20 + y20 < z20} and, through the pair's
 * store, the value {@code x20 + y20}; its four other sums fuse too, the three rescaled past a
 * long through a constant {@code WideMul} (VARKA-360b2) and the one capped at 38 digits behind
 * its check against {@code 10^38 - 1} (VARKA-360c1). Row 361's products of two 64-bit values
 * past 18 digits fuse whole, the words of one {@code WideMul}: the filter
 * {@code x15 * y15 < z15}, its four values through the pair's store, and the
 * {@code DECIMAL(9, 2)} chain's product. A session that refuses
 * a filter's condition in a kernel driven at 64 bits ({@code declinesLongConditions},
 * VARKA-503), the 128-bit companion's host by default, leaves every fused filter to the
 * row path, the lane pair's among them, since its words are on the long lane, and every
 * projection entry that reads a decimal column too, a boolean output among them (VARKA-597), so
 * they are {@code NONE} there; the time producers stay {@code WHOLE}. The decimal store writes
 * every 64-bit decimal value (VARKA-348b), so the choice at precisions 9 and 18, the cast from 9
 * to {@code DECIMAL(18, 4)} and the three arithmetic projections at precision 9 are {@code WHOLE}
 * where the session takes a 64-bit condition and {@code NONE} where it refuses one, the decimal
 * readers declining there.
 * The cast sections to an integral type and from a {@code BIGINT} (VARKA-350), their
 * {@code CAST(x AS BOOLEAN)} filter and the two casts between decimals are {@code WHOLE} where
 * the session takes a 64-bit condition and {@code NONE} where it refuses one, a decimal cast's
 * value declining there with the condition; the cast to {@code DECIMAL(18, 2)} times the
 * fallback (above), so its kernel check is that no batch runs as a kernel. Every
 * other section is {@code NONE}. A row that fuses more of a section sets its new class,
 * so that its fusion cannot turn a baseline section into a fused one unnoticed, and the results
 * file notes the class of each section that fuses.
 *
 * <p>The classes above are those of a long vector of 256 bits or more. Under 256 the default
 * chain-depth cap of a tree of the long lane is 16 (VARKA-697), and twelve sections have deeper
 * trees: the {@code DECIMAL(18, 4)} chain, the two checked products and the three cut scales,
 * each at both null densities. They are {@code NONE} there, also where nothing else is refused,
 * as on aarch64.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaDecimalBaselineBenchmark -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaDecimalBaselineBenchmark extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = 2_000_000;

  /**
   * The in-memory scan's batch pruning off, so that a filter no cached batch's statistics pass
   * still reads every row.
   */
  static final Map<String, String> NO_PRUNING =
      Map.of("spark.sql.inMemoryColumnarStorage.partitionPruning", "false");

  /**
   * A section: its title, its query, how much of it the Varka session fuses today, the
   * {@link VarkaSqlBenchmarkBase.Fusion} class the run checks its plan against before timing, and
   * the SQL settings both sessions run it under, an evaluation mode for the casts that have more
   * than one answer. Last, whether the section times a fallback on purpose: one that fuses whole
   * but whose values its kernel's guard declines at every batch, so that the kernel check a
   * {@code WHOLE} section otherwise passes is replaced by the check that no batch runs as a
   * kernel ({@link VarkaSqlBenchmarkBase.BatchCheck#ALL_FALL_BACK}).
   */
  record Section(String title, String query, Fusion fusion, Map<String, String> conf,
      boolean timesFallback) {

    /** A section run under the sessions' own settings. */
    Section(String title, String query, Fusion fusion) {
      this(title, query, fusion, Map.of());
    }

    /** A section whose kernel, where it fuses whole, computes its batches. */
    Section(String title, String query, Fusion fusion, Map<String, String> conf) {
      this(title, query, fusion, conf, false);
    }

    /** The kernel check of the section where it plans {@code WHOLE}. */
    BatchCheck batchCheck() {
      return timesFallback ? BatchCheck.ALL_FALL_BACK : BatchCheck.KERNEL;
    }
  }

  /**
   * A precision the class measures: the column type, the suffix of its columns, the largest
   * integer part its values take, the type its cast section converts to, if it has one, and the
   * column at another scale its {@code x} is compared with, if it has one. The type of a column
   * of {@link #OPERAND_COLUMNS}, which is named whole, has an empty suffix.
   */
  record Precision(int precision, int scale, String suffix, long maxIntegerPart,
      Optional<String> castTo, Optional<OperandColumn> rescaled) {

    /** A precision with a cast section and a rescaled comparison. */
    Precision(int precision, int scale, String suffix, long maxIntegerPart, String castTo,
        OperandColumn rescaled) {
      this(precision, scale, suffix, maxIntegerPart, Optional.of(castTo), Optional.of(rescaled));
    }

    /** A precision with a cast section and no rescaled comparison. */
    Precision(int precision, int scale, String suffix, long maxIntegerPart, String castTo) {
      this(precision, scale, suffix, maxIntegerPart, Optional.of(castTo), Optional.empty());
    }

    /** A precision with neither. */
    Precision(int precision, int scale, String suffix, long maxIntegerPart) {
      this(precision, scale, suffix, maxIntegerPart, Optional.empty(), Optional.empty());
    }

    String type() {
      return "DECIMAL(" + precision + ", " + scale + ")";
    }
  }

  /** A column the 64-bit sections add, with its own name, and its type. */
  record OperandColumn(String name, Precision type) {}

  /**
   * The columns the 64-bit sections add after the lane pair's: {@code w9}, a {@code DECIMAL(9,
   * 4)} compared with and subtracted from {@code x9}; {@code w18}, a {@code DECIMAL(10, 2)}
   * compared with {@code x18}; and {@code x8}, a {@code DECIMAL(8, 2)} multiplied by {@code y9}.
   * Their integer parts reach half their types' ranges. A value is its integer part plus a
   * fraction of at most {@code 0.99} at scale 2, so {@code x8 * y9} is at most
   * {@code 500000.99 * 5000000.99 = 2500005445000.9801} in magnitude, the negative extreme
   * being {@code 500000 * 5000000}, inside the fourteen integer digits of its
   * {@code DECIMAL(18, 4)}.
   */
  static final OperandColumn W9 = new OperandColumn("w9", new Precision(9, 4, "", 50_000L));

  /** {@code w18}, see {@link #W9}. */
  static final OperandColumn W18 = new OperandColumn("w18", new Precision(10, 2, "", 50_000_000L));

  /** {@code x8}, see {@link #W9}. */
  static final OperandColumn X8 = new OperandColumn("x8", new Precision(8, 2, "", 500_000L));

  /**
   * The integer parts are wide but leave every section in range. At {@code DECIMAL(9, 2)} they
   * reach half the range of the type's seven integer digits. At the two wider precisions they
   * reach five times ten to the twelfth, bound by the cast of {@code DECIMAL(38, 10)} to
   * {@code DECIMAL(18, 4)}, whose 14 integer digits must hold them. At {@code DECIMAL(18, 4)} that
   * is an unscaled value of seventeen digits, one short of the precision, and at
   * {@code DECIMAL(38, 10)} an unscaled value above a long's range, so the high word of its
   * 128-bit slot holds real bits rather than the sign. The chain's product then stays below 10
   * to the 26th, well inside the 30 and 32 integer digits Spark gives it at the two wider
   * precisions. The two 64-bit precisions are compared with {@link #W9} and {@link #W18}.
   */
  static final List<Precision> PRECISIONS = List.of(
      new Precision(9, 2, "9", 5_000_000L, "DECIMAL(18, 4)", W9),
      new Precision(18, 4, "18", 5_000_000_000_000L, "DECIMAL(38, 10)", W18),
      new Precision(38, 10, "38", 5_000_000_000_000L, "DECIMAL(18, 4)"));

  /**
   * The two precisions of the lane pair's sections: {@code DECIMAL(38, 10)}, whose columns the
   * table already has, and {@code DECIMAL(20, 2)}, whose {@code x} and {@code y} come after the
   * {@code TIME} columns. No section casts the second, so it has no cast type.
   */
  static final List<Precision> PAIR_PRECISIONS = List.of(
      precision(38),
      new Precision(20, 2, "20", 500_000_000_000_000_000L));

  /**
   * The precisions of the remainder sections, {@code x % y} and {@code pmod(x, y)} as values:
   * the two 64-bit ones, then the lane pair's two. Both operands share a type, so the result has
   * it too ({@code min(p - s, p - s) + s = p}) and no operand is rescaled. A zero divisor would
   * raise under ANSI and stop the run; the queries suite checks that no {@code y} is zero at
   * {@link #NUM_ROWS} rows.
   */
  static final List<Precision> REMAINDER_PRECISIONS = List.of(
      precision(9), precision(18), precision(38), PAIR_PRECISIONS.get(1));

  /** The columns of the 64-bit sections, in the order the table adds them. */
  static final List<OperandColumn> OPERAND_COLUMNS = List.of(W9, W18, X8);

  /**
   * The row of ten each column of {@link #OPERAND_COLUMNS} is null at in its nullable copy: none
   * of the rows of {@code x}, {@code y} and {@code z} (1, 4 and 7), so that a section over a
   * nullable {@code x} and {@code w} has two rows in ten null, as one over {@code x} and
   * {@code y} has.
   */
  static final int OPERAND_NULL_ROW = 5;

  /**
   * A column the widening sections of rows 360 and 361 add: its name, its type, and the row of
   * ten its nullable copy is null at, chosen so that two columns a section reads together are
   * null at different rows.
   */
  record WideColumn(String name, Precision type, int nullRow) {}

  /**
   * {@code DECIMAL(15, 2)}, TPC-H's price and discount type, with integer parts at half its
   * thirteen digits' range, so that {@code x15 * y15} is below {@code 2.6 * 10^25}, inside the
   * 27 integer digits of its {@code DECIMAL(31, 4)}.
   */
  static final Precision D15 = new Precision(15, 2, "", 5_000_000_000_000L);

  /** {@code DECIMAL(20, 2)}, at the integer parts of {@code x20} and {@code y20}. */
  static final Precision D20 = new Precision(20, 2, "", 500_000_000_000_000_000L);

  /**
   * The widening sections' columns, in the order the table adds them after
   * {@link #OPERAND_COLUMNS}: {@code x15}, {@code y15} and {@code z15} at {@link #D15}; {@code
   * z20}, compared with {@code x20 + y20}; {@code y20s4}, a {@code DECIMAL(20, 4)} with integer
   * parts at half its sixteen digits' range, subtracted from {@code x20}; and {@code x38s2} and
   * {@code y38s2}, {@code DECIMAL(38, 2)} with {@code x20}'s integer parts, so that most unscaled
   * values are past a long and the capped sum, at most {@code 10^18} in magnitude, stays far
   * inside its 36 integer digits.
   */
  static final List<WideColumn> WIDE_COLUMNS = List.of(
      new WideColumn("x15", D15, 1),
      new WideColumn("y15", D15, 4),
      new WideColumn("z15", D15, 7),
      new WideColumn("z20", D20, 7),
      new WideColumn("y20s4", new Precision(20, 4, "", 5_000_000_000_000_000L), 5),
      new WideColumn("x38s2", new Precision(38, 2, "", 500_000_000_000_000_000L), 1),
      new WideColumn("y38s2", new Precision(38, 2, "", 500_000_000_000_000_000L), 4));

  /**
   * The {@code BIGINT} column of the widening sections, after {@link #WIDE_COLUMNS} and ahead of
   * {@link #CAST_COLUMNS}. Its nullable copy is null at row 5 of ten, where neither {@code x9} nor
   * {@code x18} is.
   */
  static final String BIGINT_COLUMN = "l";

  /** The row of ten the {@code BIGINT} column's nullable copy is null at. */
  static final int BIGINT_NULL_ROW = 5;

  /**
   * The decimal columns the cast sections add after {@code l} (VARKA-350): {@code x15s4}, a
   * {@code DECIMAL(15, 4)} with integer parts to five times ten to the tenth, so that its
   * unscaled values reach fifteen digits, past a float's exact range and within a double's, for
   * the cast to {@code FLOAT}; and {@code x18s14}, a {@code DECIMAL(18, 14)} with integer parts
   * below {@code 10^4}, inside the int range, whose unscaled values reach eighteen digits, for
   * the casts to {@code INT} under ANSI and TRY and to the floating types.
   */
  static final List<WideColumn> CAST_COLUMNS = List.of(
      new WideColumn("x15s4", new Precision(15, 4, "", 50_000_000_000L), 1),
      new WideColumn("x18s14", new Precision(18, 14, "", 9_999L), 4));

  /** The {@code BIGINT} column of the cast sections, after {@link #CAST_COLUMNS}. */
  static final String CAST_BIGINT_COLUMN = "l16";

  /** The largest magnitude of {@link #CAST_BIGINT_COLUMN}, {@code 10^16 - 1}. */
  static final long CAST_BIGINT_MAX = 9_999_999_999_999_999L;

  /**
   * The columns of row 362's products, in the order the table adds them after {@code l16}:
   * {@code y17s2}, a {@code DECIMAL(17, 2)} with integer parts at half its fifteen digits' range,
   * so that {@code x20 * y17s2} is below {@code 2.6 * 10^32}, inside the 34 integer digits of its
   * {@code DECIMAL(38, 4)}; {@code w20}, a {@code DECIMAL(20, 2)} with integer parts to
   * {@code 10^17}, so that {@code w20 * l} is below {@code (10^17 + 1) * 2^63 < 9.3 * 10^35},
   * inside the 36 integer digits of its {@code DECIMAL(38, 2)}, where {@code x20}'s would not be;
   * and {@code w38s2}, a {@code DECIMAL(38, 2)} with integer parts to {@code 1.9 * 10^16}, so that
   * {@code x38s2 * w38s2} is below {@code 9.6 * 10^33}, inside the 34 integer digits of its
   * {@code DECIMAL(38, 4)}. Each is null at a row of ten its partners are not.
   */
  static final List<WideColumn> PRODUCT_COLUMNS = List.of(
      new WideColumn("y17s2", new Precision(17, 2, "", 500_000_000_000_000L), 4),
      new WideColumn("w20", new Precision(20, 2, "", 100_000_000_000_000_000L), 7),
      new WideColumn("w38s2", new Precision(38, 2, "", 19_000_000_000_000_000L), 4));

  /**
   * The columns of row 363's cut product, after those of {@link #PRODUCT_COLUMNS}: {@code x19s8}
   * and {@code y19s8}, {@code DECIMAL(19, 8)}s with integer parts at half their eleven digits'
   * range, so that {@code x19s8 * y19s8} is below {@code 2.6 * 10^21}, inside the 23 integer
   * digits of its {@code DECIMAL(38, 15)}. Their unscaled values stay below {@code 5.1 * 10^18},
   * inside a long, so their pairs' high words hold the sign only: this section times the cut
   * of a product, and {@code x20} and {@code x38} are the columns with bits in the high word.
   * The other two cut sections read {@code x38} and
   * {@code y38}, whose integer parts of {@code 5 * 10^12} keep their product below
   * {@code 2.6 * 10^25}, inside the 32 integer digits of its {@code DECIMAL(38, 6)}.
   */
  static final List<WideColumn> CUT_COLUMNS = List.of(
      new WideColumn("x19s8", new Precision(19, 8, "", 50_000_000_000L), 2),
      new WideColumn("y19s8", new Precision(19, 8, "", 50_000_000_000L), 6));

  /**
   * The two null densities every section is timed at: the suffix of the columns a section reads,
   * empty for those with no null and {@code n} for their copies with one row in ten null, and
   * the end of its title.
   */
  enum Density {
    NO_NULLS("", "no nulls"),
    ONE_IN_TEN("n", "one row in ten null");

    private final String suffix;
    private final String words;

    Density(String suffix, String words) {
      this.suffix = suffix;
      this.words = words;
    }

    /** The column {@code name} at this density. */
    String column(String name) {
      return name + suffix;
    }

    /** The end of a section's title at this density. */
    String words() {
      return words;
    }
  }

  /**
   * The shapes of the comparison sections, the lane pair's and the 64-bit ones: {@code x < w}
   * with {@code w} at another scale, {@code x IN (c1, c2, c3)}, {@code x <=> y}, {@code x IS
   * NULL}, {@code -x < y} and {@code abs(x) < y} as filters, and {@code x < y} as a value.
   */
  enum ComparisonShape { RESCALED, IN, NULL_SAFE, IS_NULL, NEGATED, ABS, VALUE }

  /** The precision of the {@code TIME} column the two time sections read. */
  static final int TIME_PRECISION = 6;

  /** The microseconds in a day, the range the {@code TIME} column's values spread over. */
  static final long MICROS_PER_DAY = 86_400_000_000L;

  /** The three operands of every section, in the order a shape uses them. */
  static final List<String> ROLES = List.of("x", "y", "z");

  /** The two operands of the lane pair's sections, the columns a pair precision adds. */
  static final List<String> PAIR_ROLES = ROLES.subList(0, 2);

  /** The entry of {@link #PRECISIONS} of {@code precision} digits. */
  static Precision precision(int precision) {
    return PRECISIONS.stream().filter(p -> p.precision() == precision).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no measured precision " + precision));
  }

  /**
   * The lane pair's precisions whose columns the table adds: those of {@link #PAIR_PRECISIONS}
   * whose suffix, the name of their columns, no entry of {@link #PRECISIONS} already has, in
   * their order.
   */
  static List<Precision> pairOnlyPrecisions() {
    return PAIR_PRECISIONS.stream()
        .filter(p -> PRECISIONS.stream().noneMatch(q -> q.suffix().equals(p.suffix())))
        .toList();
  }

  /**
   * One column's value: an integer part spread evenly over {@code -max} to {@code max}, plus a
   * fraction filling every digit of the scale, both from a hash of the row id, so that each
   * column's values are independent of the others' and the comparisons select about half the rows.
   * The sum is computed exactly, as decimals no wider than 38, and then cast to the column type.
   */
  static String valueSql(Precision p, int seed) {
    String unit = "0." + "0".repeat(p.scale() - 1) + "1";
    long fractions = 1;
    for (int i = 0; i < p.scale(); i++) {
      fractions *= 10;
    }
    return "cast(cast(pmod(xxhash64(id, " + seed + "), " + (2 * p.maxIntegerPart() + 1) + ") - "
        + p.maxIntegerPart() + " as decimal(18, 0)) + cast(pmod(xxhash64(id, " + (seed + 100)
        + "), " + fractions + ") as decimal(18, 0)) * " + unit + " as " + p.type() + ")";
  }

  /**
   * The {@code BIGINT} column's value: a hash of the row id shifted right by a second hash's
   * count, from 0 to 63, so the magnitudes spread over every bit length, as the floating cast
   * baseline's {@code l} does, and the full range is reached. Every section over it stays in
   * range: {@code |l| <= 2^63}, so {@code l * x18} is below {@code 4.7 * 10^31}, inside the 34
   * integer digits of its {@code DECIMAL(38, 4)}.
   */
  static String bigintSql(int seed) {
    return "shiftright(xxhash64(id, " + seed + "), cast(pmod(xxhash64(id, " + (seed + 100)
        + "), 64) as int))";
  }

  /**
   * The cast sections' {@code BIGINT} column's value: spread evenly over {@code -(10^16 - 1)} to
   * {@code 10^16 - 1}, so that {@code CAST(l16 AS DECIMAL(18, 2))}, whose sixteen integer digits
   * hold it, is in range in every mode.
   */
  static String castBigintSql(int seed) {
    return "pmod(xxhash64(id, " + seed + "), " + (2 * CAST_BIGINT_MAX + 1) + ") - "
        + CAST_BIGINT_MAX;
  }

  /**
   * The {@code TIME(6)} column's value: microseconds of the day from a hash of the row id, so the
   * values cover the whole day and every digit of the fraction.
   */
  static String timeSql(int seed) {
    return "time_from_micros(pmod(xxhash64(id, " + seed + "), " + MICROS_PER_DAY + "))";
  }

  /**
   * The table: for each precision, {@code x}, {@code y} and {@code z} with the precision as their
   * suffix ({@code x9}, {@code y18}, ...) and no null, and the same values with one row in ten
   * null ({@code x9n}, ...), at a different row in each column; then {@code t}, a
   * {@code TIME(6)}, and {@code tn}, the same values with one row in ten null; then {@code x20}
   * and {@code y20}, the {@code DECIMAL(20, 2)} pair, each with its nullable copy; then the
   * columns of {@link #OPERAND_COLUMNS}, then those of {@link #WIDE_COLUMNS}, then the
   * {@code BIGINT} column {@code l}, then those of {@link #CAST_COLUMNS} and the {@code BIGINT}
   * column {@code l16}, then those of {@link #PRODUCT_COLUMNS}, then those of
   * {@link #CUT_COLUMNS}, each with its nullable copy.
   */
  static String tableSql(int rows) {
    List<String> values = new ArrayList<>();
    List<String> columns = new ArrayList<>();
    int seed = 0;
    for (Precision p : PRECISIONS) {
      seed = addColumns(p, ROLES, seed, values, columns);
    }
    values.add(timeSql(seed) + " as t");
    columns.add("t");
    columns.add("case when id % 10 = 2 then null else t end as tn");
    seed++;
    for (Precision p : pairOnlyPrecisions()) {
      seed = addColumns(p, PAIR_ROLES, seed, values, columns);
    }
    for (OperandColumn c : OPERAND_COLUMNS) {
      addColumn(c.name(), c.type(), seed++, OPERAND_NULL_ROW, values, columns);
    }
    for (WideColumn c : WIDE_COLUMNS) {
      addColumn(c.name(), c.type(), seed++, c.nullRow(), values, columns);
    }
    addColumn(BIGINT_COLUMN, bigintSql(seed++), BIGINT_NULL_ROW, values, columns);
    for (WideColumn c : CAST_COLUMNS) {
      addColumn(c.name(), c.type(), seed++, c.nullRow(), values, columns);
    }
    addColumn(CAST_BIGINT_COLUMN, castBigintSql(seed++), BIGINT_NULL_ROW, values, columns);
    for (WideColumn c : PRODUCT_COLUMNS) {
      addColumn(c.name(), c.type(), seed++, c.nullRow(), values, columns);
    }
    for (WideColumn c : CUT_COLUMNS) {
      addColumn(c.name(), c.type(), seed++, c.nullRow(), values, columns);
    }
    return "select " + String.join(", ", columns) + " from (select id, "
        + String.join(", ", values) + " from range(0, " + rows + "))";
  }

  /**
   * Adds a column of precision {@code p} for each of {@code roles}, the role and the precision's
   * suffix its name, each from its own seed starting at {@code seed}, and its copy with one row
   * in ten null, at a different row in each column. Returns the next unused seed.
   */
  private static int addColumns(Precision p, List<String> roles, int seed, List<String> values,
      List<String> columns) {
    int next = seed;
    int nullRow = 1;
    for (String role : roles) {
      addColumn(role + p.suffix(), p, next++, nullRow, values, columns);
      nullRow += 3;
    }
    return next;
  }

  /**
   * Adds the column {@code name} of precision {@code p} from {@code seed}, and its copy null at
   * row {@code nullRow} of every ten.
   */
  private static void addColumn(String name, Precision p, int seed, int nullRow,
      List<String> values, List<String> columns) {
    addColumn(name, valueSql(p, seed), nullRow, values, columns);
  }

  /**
   * Adds the column {@code name} whose value is {@code valueSql}, and its copy null at row
   * {@code nullRow} of every ten.
   */
  private static void addColumn(String name, String valueSql, int nullRow, List<String> values,
      List<String> columns) {
    values.add(valueSql + " as " + name);
    columns.add(name);
    columns.add("case when id % 10 = " + nullRow + " then null else " + name + " end as "
        + name + "n");
  }

  /**
   * The three literals of an {@code IN} section over {@code p}, at its scale so that coercion
   * leaves the column as it is: two inside the range and the largest integer part but one.
   */
  static String inLiterals(Precision p) {
    return "1234567." + "1".repeat(p.scale()) + ", -42." + "5".repeat(p.scale()) + ", "
        + (p.maxIntegerPart() - 1) + "." + "9".repeat(p.scale());
  }

  /**
   * Every section, in the order they run: each precision, then each null density, then each
   * shape; then the two time producers at each null density; then the lane pair's six shapes,
   * each precision, then each null density, then each shape; then the 64-bit comparisons' six
   * shapes in the same order; then the 64-bit arithmetic's six at each null density; then the
   * two remainders, each remainder precision, then each null density; then the widening
   * arithmetic's eleven at each null density; then the casts' twenty, row 362's four products
   * and row 363's three cut scales, each group at each null density; then the two casts to an
   * interval at each null density. Every filter that fuses
   * and every projection entry that reads a decimal column is {@code NONE} when the session
   * refuses a 64-bit condition ({@code declinesLongConditions}), since every decimal lane, the
   * lane pair's words among them, is a 64-bit one and the decimal readers decline there
   * (VARKA-597). The cast to {@code DOUBLE}
   * at {@code DECIMAL(9, 2)} converts the unscaled long, so it fuses only where the session's
   * emit level admits a BIGINT conversion ({@code fusesLongCasts}, as
   * {@link VarkaFloatingCastBaselineBenchmark#fusesLongCasts} answers it).
   */
  static List<Section> sections(boolean declinesLongConditions, boolean fusesLongCasts) {
    return sections(declinesLongConditions, fusesLongCasts, 0, false);
  }

  /**
   * {@link #sections(boolean, boolean)} for a session whose long vector is {@code longBits} wide,
   * 0 where that is not known. Under 256 bits the sections whose trees are deeper than the long
   * lane's cap there are {@code NONE}. The 64-bit remainders fuse where the session admits a
   * {@code BIGINT} division by a column ({@code fusesLongColumns}, as
   * {@link VarkaIntegralDivisionBaselineBenchmark#fusesLongColumns} answers it).
   */
  static List<Section> sections(boolean declinesLongConditions, boolean fusesLongCasts,
      int longBits, boolean fusesLongColumns) {
    // A form that reads a decimal column, a filter's condition or a value root, fuses whole, or
    // not at all where the session refuses a 64-bit condition (VARKA-597).
    Fusion fusedFilter = declinesLongConditions ? Fusion.NONE : Fusion.WHOLE;
    // The class of a section whose tree is deeper than 16 levels (VARKA-697's cap).
    Fusion fusedDeep = longBits != 0 && longBits < 256 ? Fusion.NONE : fusedFilter;
    List<Section> out = new ArrayList<>();
    for (Precision p : PRECISIONS) {
      for (Density d : Density.values()) {
        String x = d.column("x" + p.suffix());
        String y = d.column("y" + p.suffix());
        String z = d.column("z" + p.suffix());
        String density = d.words();
        String type = p.type();
        out.add(new Section(type + " comparison, " + density,
            "SELECT " + x + " FROM varka_decimal WHERE " + x + " < " + y,
            fusedFilter));
        // The chain's last node is a sum of two scales: at DECIMAL(9, 2) an uncapped one, built
        // by the pair (widePair), and at DECIMAL(18, 4) one Spark caps at 38 digits with its
        // scale cut, built by the split form (VARKA-363.md 11.4.6, part 363c1). Either is a pair
        // output, so the chain fuses whole where the session admits the pair output and declines
        // with it at the two-lane refusal. At DECIMAL(18, 4) the split form's tree is also past
        // the long lane's cap under 256 bits (fusedDeep).
        out.add(new Section(type + " arithmetic chain, " + density,
            "SELECT (" + x + " + " + y + ") * " + z + " - " + x + " AS a FROM varka_decimal",
            p.precision() == 9 ? fusedFilter : p.precision() == 18 ? fusedDeep : Fusion.NONE));
        String castTo = p.castTo().orElseThrow(() -> new IllegalStateException(p.type()
            + " has no cast type, so its cast section has nothing to cast to"));
        // A value that reads a decimal column fuses whole where the session takes a 64-bit
        // condition and is NONE where it refuses one, the decimal readers declining there
        // (VARKA-597): the cast from 9 to DECIMAL(18, 4), which only rescales, the cast from 18
        // to DECIMAL(38, 10), an infallible rescale into the pair (VARKA-360b2), and the choice
        // at both precisions.
        out.add(new Section(type + " cast to " + castTo + ", " + density,
            "SELECT CAST(" + x + " AS " + castTo + ") AS a FROM varka_decimal",
            p.precision() <= 18 ? fusedFilter : Fusion.NONE));
        // The choice as an output over the lane pair's words and its store (VARKA-359) reads a
        // decimal column too, so it declines at two long lanes with the rest.
        Fusion choice = fusedFilter;
        out.add(new Section(type + " choice, " + density,
            "SELECT CASE WHEN " + x + " < " + y + " THEN " + x + " ELSE " + y
                + " END AS a FROM varka_decimal", choice));
      }
    }
    for (Density d : Density.values()) {
      String t = d.column("t");
      String density = d.words();
      String time = "TIME(" + TIME_PRECISION + ")";
      out.add(new Section("time_to_seconds over " + time + ", " + density,
          "SELECT time_to_seconds(" + t + ") AS a FROM varka_decimal", Fusion.WHOLE));
      out.add(new Section("extract(SECOND) over " + time + ", " + density,
          "SELECT extract(SECOND FROM " + t + ") AS a FROM varka_decimal", Fusion.WHOLE));
    }
    // The lane pair's IN, <=>, IS NULL, negation, abs and projected comparison fuse whole over
    // the words (VARKA-359). Every filter declines where the session refuses a 64-bit
    // condition, and so does the projected comparison, a boolean output over a decimal column
    // (VARKA-596).
    Map<ComparisonShape, Fusion> pairFusion = Map.of(
        ComparisonShape.IN, fusedFilter,
        ComparisonShape.NULL_SAFE, fusedFilter,
        ComparisonShape.IS_NULL, fusedFilter,
        ComparisonShape.NEGATED, fusedFilter,
        ComparisonShape.ABS, fusedFilter,
        ComparisonShape.VALUE, fusedFilter);
    for (Precision p : PAIR_PRECISIONS) {
      addComparisons(out, p, Optional.empty(), pairFusion::get);
    }
    // The rescaled comparison, IN, the negation, abs, <=> and the projected comparison fuse
    // whole (VARKA-348), each only where the session takes a 64-bit condition, the projected
    // comparison as a boolean output over a decimal column (VARKA-596).
    Map<ComparisonShape, Fusion> longFusion = Map.of(
        ComparisonShape.RESCALED, fusedFilter,
        ComparisonShape.IN, fusedFilter,
        ComparisonShape.NULL_SAFE, fusedFilter,
        ComparisonShape.NEGATED, fusedFilter,
        ComparisonShape.ABS, fusedFilter,
        ComparisonShape.VALUE, fusedFilter);
    for (Precision p : List.of(precision(9), precision(18))) {
      addComparisons(out, p, Optional.of(rescaledPartner(p)), longFusion::get);
    }
    Precision p9 = precision(9);
    String w9 = rescaledPartner(p9).name();
    for (Density d : Density.values()) {
      String x = d.column("x" + p9.suffix());
      String y = d.column("y" + p9.suffix());
      String z = d.column("z" + p9.suffix());
      String w = d.column(w9);
      String x8 = d.column(X8.name());
      String density = d.words();
      String type = p9.type();
      String from = " FROM varka_decimal WHERE ";
      // The three filters fuse whole, the arithmetic under the comparison (VARKA-349), and so
      // do the three projections, each value written by the decimal store (VARKA-348b), where
      // the session takes a 64-bit condition: they read a decimal column, so the readers
      // decline them at two long lanes (VARKA-597).
      out.add(new Section(type + " x + y < z filter, " + density,
          "SELECT " + x + from + x + " + " + y + " < " + z, fusedFilter));
      out.add(new Section(type + " x - w > 0 filter, w at another scale, " + density,
          "SELECT " + x + from + x + " - " + w + " > 0", fusedFilter));
      out.add(new Section(type + " x8 * y < z filter, x8 a DECIMAL(8, 2), " + density,
          "SELECT " + x + from + x8 + " * " + y + " < " + z, fusedFilter));
      out.add(new Section(type + " x + y as a value, " + density,
          "SELECT " + x + " + " + y + " AS a FROM varka_decimal", fusedFilter));
      out.add(new Section(type + " x - w as a value, w at another scale, " + density,
          "SELECT " + x + " - " + w + " AS a FROM varka_decimal", fusedFilter));
      out.add(new Section(type + " x8 * y as a value, x8 a DECIMAL(8, 2), " + density,
          "SELECT " + x8 + " * " + y + " AS a FROM varka_decimal", fusedFilter));
    }
    // The remainders by a column (VARKA-577): the lane pair's fuse whole, as every value over a
    // decimal column does where the session takes a 64-bit condition, and the 64-bit ones do
    // where it takes a BIGINT division by a column as well.
    for (Precision p : REMAINDER_PRECISIONS) {
      Fusion remainder = p.precision() > 18 || fusesLongColumns ? fusedFilter : Fusion.NONE;
      for (Density d : Density.values()) {
        String x = d.column("x" + p.suffix());
        String y = d.column("y" + p.suffix());
        String tail = " as a value, " + d.words();
        out.add(new Section(p.type() + " x % y" + tail,
            "SELECT " + x + " % " + y + " AS a FROM varka_decimal", remainder));
        out.add(new Section(p.type() + " pmod(x, y)" + tail,
            "SELECT pmod(" + x + ", " + y + ") AS a FROM varka_decimal", remainder));
      }
    }
    for (Density d : Density.values()) {
      addWidening(out, d, fusedFilter);
    }
    for (Density d : Density.values()) {
      addCasts(out, d, fusedFilter, fusesLongCasts);
    }
    for (Density d : Density.values()) {
      addFullProducts(out, d, fusedFilter, fusedDeep);
    }
    for (Density d : Density.values()) {
      addCutScales(out, d, fusedDeep);
    }
    // The casts to an interval (VARKA-103): a product, and the day split's two divisions.
    for (Density d : Density.values()) {
      String tail = ", " + d.words();
      String value = " AS a FROM varka_decimal";
      out.add(new Section("DECIMAL(9, 2) CAST(x AS INTERVAL DAY)" + tail,
          "SELECT CAST(" + d.column("x9") + " AS INTERVAL DAY)" + value, fusedFilter));
      out.add(new Section("DECIMAL(18, 14) CAST(x AS INTERVAL SECOND)" + tail,
          "SELECT CAST(" + d.column("x18s14") + " AS INTERVAL SECOND)" + value, fusedFilter));
    }
    return out;
  }

  /**
   * Adds the cast sections at density {@code d} (VARKA-350, VARKA-366), in the order the class
   * javadoc lists them. The casts to an integral type, the casts between decimals, the
   * {@code BIGINT} casts into a decimal and the filter are {@code fused} whole (VARKA-350), but
   * {@code NONE} on a session that refuses a 64-bit kernel's masks, where a decimal cast's value
   * declines too. The rescale of {@code x18} to {@code DECIMAL(18, 2)} times the fallback, its
   * division's guard declining every batch of the column's values. A cast to a floating type,
   * but {@code DECIMAL(9, 2)}'s to {@code DOUBLE} where {@code fusesLongCasts} holds, runs on
   * the row path, {@code NONE}. The ANSI
   * and LEGACY sections name their mode, and the filter runs with constraint propagation off, so
   * that it is the cast alone.
   */
  private static void addCasts(List<Section> out, Density d, Fusion fused,
      boolean fusesLongCasts) {
    Map<String, String> legacy = Map.of(SQLConf.ANSI_ENABLED().key(), "false");
    Map<String, String> ansi = Map.of(SQLConf.ANSI_ENABLED().key(), "true");
    Map<String, String> noConstraints =
        Map.of(SQLConf.CONSTRAINT_PROPAGATION_ENABLED().key(), "false");
    String x9 = d.column("x9");
    String x18 = d.column("x18");
    String x15s4 = d.column("x15s4");
    String x18s14 = d.column("x18s14");
    String l16 = d.column(CAST_BIGINT_COLUMN);
    String tail = ", " + d.words();
    String value = " AS a FROM varka_decimal";
    String d9 = "DECIMAL(9, 2) ";
    String d18 = "DECIMAL(18, 4) ";
    String d18s14 = "DECIMAL(18, 14) ";
    out.add(new Section(d9 + "CAST(x AS BIGINT)" + tail,
        "SELECT CAST(" + x9 + " AS BIGINT)" + value, fused));
    out.add(new Section(d9 + "CAST(x AS INT), LEGACY" + tail,
        "SELECT CAST(" + x9 + " AS INT)" + value, fused, legacy));
    out.add(new Section(d9 + "CAST(x AS INT), ANSI" + tail,
        "SELECT CAST(" + x9 + " AS INT)" + value, fused, ansi));
    out.add(new Section(d9 + "try_cast(x AS SMALLINT), past the range on most rows" + tail,
        "SELECT try_cast(" + x9 + " AS SMALLINT)" + value, fused));
    out.add(new Section(d9 + "CAST(x AS DOUBLE)" + tail,
        "SELECT CAST(" + x9 + " AS DOUBLE)" + value,
        fusesLongCasts ? fused : Fusion.NONE));
    out.add(new Section(d9 + "CAST(x AS FLOAT)" + tail,
        "SELECT CAST(" + x9 + " AS FLOAT)" + value, Fusion.NONE));
    out.add(new Section(d9 + "CAST(x AS DECIMAL(9, 0))" + tail,
        "SELECT CAST(" + x9 + " AS DECIMAL(9, 0))" + value, fused));
    out.add(new Section(d9 + "filter CAST(x AS BOOLEAN)" + tail,
        "SELECT " + x9 + " FROM varka_decimal WHERE CAST(" + x9 + " AS BOOLEAN)", fused,
        noConstraints));
    out.add(new Section(d18 + "CAST(x AS BIGINT)" + tail,
        "SELECT CAST(" + x18 + " AS BIGINT)" + value, fused));
    out.add(new Section(d18 + "CAST(x AS INT), LEGACY" + tail,
        "SELECT CAST(" + x18 + " AS INT)" + value, fused, legacy));
    out.add(new Section(d18 + "CAST(x AS DOUBLE)" + tail,
        "SELECT CAST(" + x18 + " AS DOUBLE)" + value, Fusion.NONE));
    out.add(new Section(d18 + "CAST(x AS FLOAT)" + tail,
        "SELECT CAST(" + x18 + " AS FLOAT)" + value, Fusion.NONE));
    // The rounding division at precision 18 and k = 2 guards the magnitude below 2^54 and
    // declines a batch past it; x18's unscaled values reach 5 * 10^16, past 2^54 on most rows,
    // so every batch goes to the row engine and the varka on arm times the fallback.
    out.add(new Section(d18 + "CAST(x AS DECIMAL(18, 2))" + tail,
        "SELECT CAST(" + x18 + " AS DECIMAL(18, 2))" + value, fused, Map.of(),
        fused == Fusion.WHOLE));
    out.add(new Section("DECIMAL(15, 4) CAST(x AS FLOAT)" + tail,
        "SELECT CAST(" + x15s4 + " AS FLOAT)" + value, Fusion.NONE));
    out.add(new Section(d18s14 + "CAST(x AS INT), ANSI" + tail,
        "SELECT CAST(" + x18s14 + " AS INT)" + value, fused, ansi));
    out.add(new Section(d18s14 + "try_cast(x AS INT)" + tail,
        "SELECT try_cast(" + x18s14 + " AS INT)" + value, fused));
    out.add(new Section(d18s14 + "CAST(x AS DOUBLE)" + tail,
        "SELECT CAST(" + x18s14 + " AS DOUBLE)" + value, Fusion.NONE));
    out.add(new Section(d18s14 + "CAST(x AS FLOAT)" + tail,
        "SELECT CAST(" + x18s14 + " AS FLOAT)" + value, Fusion.NONE));
    out.add(new Section("BIGINT CAST(l AS DECIMAL(18, 2)), LEGACY" + tail,
        "SELECT CAST(" + l16 + " AS DECIMAL(18, 2))" + value, fused, legacy));
    out.add(new Section("BIGINT CAST(l AS DECIMAL(18, 2)), ANSI" + tail,
        "SELECT CAST(" + l16 + " AS DECIMAL(18, 2))" + value, fused, ansi));
  }

  /**
   * Adds the widening arithmetic's sections at density {@code d}: row 360's five sums and its
   * filter, then row 361's four products and its filter. Row 360's sum of two columns of one
   * scale, within 38 digits, fuses whole as the filter and as the value, {@code fused}, the value
   * through the pair's store, which a session at two long lanes declines as it declines the
   * condition, and so do {@code x - w} and the two {@code BIGINT} sums, which rescale an operand
   * by a constant {@code WideMul} (VARKA-360b2), and the {@code DECIMAL(38, 2)} sum, capped at
   * 38 digits with its scale kept, whose check nulls or declines (VARKA-360c1).
   * Row 361's four products and its filter fuse whole as well, {@code fused}: two 64-bit
   * values multiplied into the pair's two words (VARKA-361), the values through its store.
   */
  private static void addWidening(List<Section> out, Density d, Fusion fused) {
    String x9 = d.column("x9");
    String x18 = d.column("x18");
    String x20 = d.column("x20");
    String y20 = d.column("y20");
    String z20 = d.column("z20");
    String y20s4 = d.column("y20s4");
    String x38s2 = d.column("x38s2");
    String y38s2 = d.column("y38s2");
    String x15 = d.column("x15");
    String y15 = d.column("y15");
    String z15 = d.column("z15");
    String l = d.column(BIGINT_COLUMN);
    String tail = ", " + d.words();
    String value = " AS a FROM varka_decimal";
    String filter = " FROM varka_decimal WHERE ";
    String d20 = "DECIMAL(20, 2) ";
    String d15 = "DECIMAL(15, 2) ";
    out.add(new Section(d20 + "x + y as a value" + tail,
        "SELECT " + x20 + " + " + y20 + value, fused));
    out.add(new Section(d20 + "x - w as a value, w a DECIMAL(20, 4)" + tail,
        "SELECT " + x20 + " - " + y20s4 + value, fused));
    out.add(new Section("DECIMAL(38, 2) x + y as a value" + tail,
        "SELECT " + x38s2 + " + " + y38s2 + value, fused));
    out.add(new Section("BIGINT l + x as a value, x a DECIMAL(9, 2)" + tail,
        "SELECT " + l + " + " + x9 + value, fused));
    out.add(new Section("BIGINT l + x as a value, x a DECIMAL(18, 4)" + tail,
        "SELECT " + l + " + " + x18 + value, fused));
    out.add(new Section(d20 + "x + y < z filter" + tail,
        "SELECT " + x20 + filter + x20 + " + " + y20 + " < " + z20, fused));
    out.add(new Section(d15 + "x * y as a value" + tail,
        "SELECT " + x15 + " * " + y15 + value, fused));
    out.add(new Section(d15 + "x * (1 - y) as a value" + tail,
        "SELECT " + x15 + " * (1 - " + y15 + ")" + value, fused));
    out.add(new Section("BIGINT l * x as a value, x a DECIMAL(9, 2)" + tail,
        "SELECT " + l + " * " + x9 + value, fused));
    out.add(new Section("BIGINT l * x as a value, x a DECIMAL(18, 4)" + tail,
        "SELECT " + l + " * " + x18 + value, fused));
    out.add(new Section(d15 + "x * y < z filter" + tail,
        "SELECT " + x15 + filter + x15 + " * " + y15 + " < " + z15, fused));
  }

  /**
   * Adds row 362's sections at density {@code d}: the four products past a long whose scale
   * Spark keeps. The shortcut product, whose operands' digits sum to 38 or fewer, and its
   * filter fuse whole, {@code fusedFilter} (VARKA-362); so do the two products over an operand
   * that is itself a 128-bit pair, form C's checked column sum (VARKA-362b2): the check costs a
   * guard, not a row path. Those two are deeper than 16 levels, so they take {@code fusedDeep}.
   */
  private static void addFullProducts(List<Section> out, Density d, Fusion fusedFilter,
      Fusion fusedDeep) {
    String x20 = d.column("x20");
    String z20 = d.column("z20");
    String y17s2 = d.column("y17s2");
    String w20 = d.column("w20");
    String x38s2 = d.column("x38s2");
    String w38s2 = d.column("w38s2");
    String l = d.column(BIGINT_COLUMN);
    String tail = ", " + d.words();
    String value = " AS a FROM varka_decimal";
    out.add(new Section("DECIMAL(20, 2) x * y as a value, y a DECIMAL(17, 2)" + tail,
        "SELECT " + x20 + " * " + y17s2 + value, fusedFilter));
    out.add(new Section("DECIMAL(20, 2) w * l as a value, l a BIGINT" + tail,
        "SELECT " + w20 + " * " + l + value, fusedDeep));
    out.add(new Section("DECIMAL(38, 2) x * w as a value" + tail,
        "SELECT " + x38s2 + " * " + w38s2 + value, fusedDeep));
    out.add(new Section("DECIMAL(20, 2) x * y < z filter, y a DECIMAL(17, 2)" + tail,
        "SELECT " + x20 + " FROM varka_decimal WHERE " + x20 + " * " + y17s2 + " < " + z20,
        fusedFilter));
  }

  /**
   * Adds row 363's sections at density {@code d}: the cut product within 128 bits, the 256-bit
   * one, and the equal-scale capped sum, as projections. Part 363a3 fuses the product within 128
   * bits and the one-scale sum, each cut by one digit, and part 363b2 fuses the 256-bit cut
   * product. All three are deeper than 16 levels, so they are {@code fusedDeep}.
   */
  private static void addCutScales(List<Section> out, Density d, Fusion fusedDeep) {
    String x19s8 = d.column("x19s8");
    String y19s8 = d.column("y19s8");
    String x38 = d.column("x38");
    String y38 = d.column("y38");
    String tail = ", " + d.words();
    String value = " AS a FROM varka_decimal";
    out.add(new Section("DECIMAL(19, 8) x * y as a value, its scale cut" + tail,
        "SELECT " + x19s8 + " * " + y19s8 + value, fusedDeep));
    out.add(new Section("DECIMAL(38, 10) x * y as a value, its scale cut" + tail,
        "SELECT " + x38 + " * " + y38 + value, fusedDeep));
    out.add(new Section("DECIMAL(38, 10) x + y as a value, its scale cut" + tail,
        "SELECT " + x38 + " + " + y38 + value, fusedDeep));
  }

  /** The column at another scale {@code p}'s {@code x} is compared with, which it must have. */
  static OperandColumn rescaledPartner(Precision p) {
    return p.rescaled().orElseThrow(() -> new IllegalStateException(p.type()
        + " has no column at another scale, so its rescaled comparison has nothing to compare"));
  }

  /**
   * Adds the comparison sections of {@code p}, at each null density in turn: {@code x IN (c1,
   * c2, c3)}, {@code x <=> y}, {@code -x < y} and {@code abs(x) < y} as filters, and {@code x <
   * y} as a value, with one more shape. Given {@code rescaled}, the column at another scale, the
   * first section is {@code x < w} over it as a filter; without it, the third is {@code x IS
   * NULL} as a filter, the lane pair's order, which over the column with no null runs with the
   * in-memory scan's batch pruning off, since the scan would otherwise prune every cached batch of
   * that filter by its null count and both arms would time an empty scan.
   * {@code fusion} gives each shape's class.
   */
  private static void addComparisons(List<Section> out, Precision p,
      Optional<OperandColumn> rescaled, Function<ComparisonShape, Fusion> fusion) {
    List<ComparisonShape> shapes = rescaled.isPresent()
        ? List.of(ComparisonShape.RESCALED, ComparisonShape.IN, ComparisonShape.NULL_SAFE,
            ComparisonShape.NEGATED, ComparisonShape.ABS, ComparisonShape.VALUE)
        : List.of(ComparisonShape.IN, ComparisonShape.NULL_SAFE, ComparisonShape.IS_NULL,
            ComparisonShape.NEGATED, ComparisonShape.ABS, ComparisonShape.VALUE);
    String literals = inLiterals(p);
    for (Density d : Density.values()) {
      String x = d.column("x" + p.suffix());
      String y = d.column("y" + p.suffix());
      String head = p.type() + " ";
      String tail = ", " + d.words();
      String filter = "SELECT " + x + " FROM varka_decimal WHERE ";
      for (ComparisonShape shape : shapes) {
        Fusion expected = Objects.requireNonNull(fusion.apply(shape),
            () -> p.type() + " has no fusion class for " + shape);
        out.add(switch (shape) {
          case RESCALED -> {
            String w = d.column(rescaled.orElseThrow().name());
            yield new Section(head + "x < w filter, w at another scale" + tail,
                filter + x + " < " + w, expected);
          }
          case IN -> new Section(head + "IN (c1, c2, c3) filter" + tail,
              filter + x + " IN (" + literals + ")", expected);
          case NULL_SAFE -> new Section(head + "<=> filter" + tail,
              filter + x + " <=> " + y, expected);
          // Over a column with no null the in-memory scan would prune every cached batch of an
          // IS NULL filter by its null count, so both arms would time an empty scan: the section
          // runs with that pruning off, on both sessions, so each arm reads every row.
          case IS_NULL -> new Section(head + "IS NULL filter" + tail,
              filter + x + " IS NULL", expected,
              d == Density.NO_NULLS ? NO_PRUNING : Map.of());
          case NEGATED -> new Section(head + "-x < y filter" + tail,
              filter + "-" + x + " < " + y, expected);
          case ABS -> new Section(head + "abs(x) < y filter" + tail,
              filter + "abs(" + x + ") < " + y, expected);
          case VALUE -> new Section(head + "x < y as a value" + tail,
              "SELECT " + x + " < " + y + " AS a FROM varka_decimal", expected);
        });
      }
    }
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-decimal-baseline-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-decimal-baseline-on", true, false, "local[1]");
    clearSessions();
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.conf().set("spark.sql.timeType.enabled", "true");
        session.sql(tableSql(NUM_ROWS)).createOrReplaceTempView("varka_decimal");
        VarkaArrowSessions.cache(session, "varka_decimal");
      }
      // The two-lane refusal and the emit level as the Varka session resolves them.
      VarkaSessionEmit emit = VarkaSessionEmit.of(varka.sessionState().conf());
      List<Section> sections = sections(emit.declineTwoLaneConditions(),
          VarkaFloatingCastBaselineBenchmark.fusesLongCasts(emit), emit.longBits(),
          VarkaIntegralDivisionBaselineBenchmark.fusesLongColumns(emit));
      for (Section s : sections) {
        withConf(varka, s.conf(),
            () -> requireBaseline(varka, s.title(), s.query(), s.fusion(), s.batchCheck()));
      }
      for (Section s : sections) {
        section(s.title(), () -> withConf(baseline, s.conf(), () -> withConf(varka, s.conf(),
            () -> {
              VarkaBenchmark benchmark = benchmark(
                  s.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS)
                  .timed().build();
              benchmark.addCase("spark row path (varka off)", i -> noop(baseline.sql(s.query())));
              benchmark.addCase("varka on", i -> noop(varka.sql(s.query())));
              runCases(benchmark);
            })));
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
