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

import java.io.FileWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The option configuration matrix (VARKA-248 step 2, {@code m7/VARKA-248.md} 3.2): the Varka
 * suites rerun once per configuration - the defaults with one option changed - and every kernel
 * they emit carries it, so a reference form or a machine's alternative meets every test rather
 * than only the few that set it.
 *
 * <p>A JVM runs under one configuration, named by {@code -Dvarka.matrix.config=<name>=<value>}
 * (several pairs comma separated), and under the defaults without it. Tests start from
 * {@link #BASE} where they would start from {@code VarkaEmitOptions.DEFAULTS}, and the SQL suites'
 * emit hook starts there too, so the configuration reaches every kernel while production code
 * reads no property. {@code dev/varka_matrix.sh} runs the configurations, several JVMs at a time.
 *
 * <p>This class is the matrix's logic, free of any test framework: a test framework's face
 * ({@code VarkaMatrix} for ScalaTest) supplies how a test is cancelled and failed, through
 * {@link Outcomes} (VARKA-312).
 */
public final class VarkaMatrixRuns {

  private VarkaMatrixRuns() {}

  /** The system property naming this JVM's configuration. */
  public static final String PROPERTY = "varka.matrix.config";

  /**
   * The system property naming this JVM's platform (VARKA-505), {@code isa=avx2}, {@code isa=w128}
   * or {@code isa=arm}: the defaults under fixed JVM flags. It is not an emit option, so
   * {@link #CONFIG} stays empty and the JVM is a defaults JVM in every other respect; only the
   * skip list reads it, so that a test listed under the platform is expected to fail there.
   */
  public static final String PLATFORM_PROPERTY = "varka.matrix.platform";

  /** This JVM's platform, {@code ""} for none. */
  public static final String PLATFORM = System.getProperty(PLATFORM_PROPERTY, "").trim();

  /** The system property naming the file each test's fused-batch count is appended to. */
  public static final String REPORT_PROPERTY = "varka.matrix.report";

  /** This JVM's configuration, {@code ""} for the defaults. */
  public static final String CONFIG = System.getProperty(PROPERTY, "").trim();

  /**
   * The JIT tier split this JVM runs under, {@code ""} for none: {@code dev/varka_tier_split.py}
   * sets {@code -Dvarka.tierSplit=<configuration>}, which names the kernel body it holds back
   * from C2 first ({@code masked-interpreted}, {@code dense-c1}, ...). A test whose subject is a
   * body's C2 code reads it to cancel itself where that body never gets any (VARKA-557).
   */
  public static final String TIER_SPLIT = System.getProperty("varka.tierSplit", "").trim();

  /** Whether this JVM's tier split keeps the dense body from C2. */
  public static boolean denseHeldFromC2() {
    return TIER_SPLIT.startsWith("dense-");
  }

  /**
   * The name of the batch-size axis (VARKA-301): {@code arrowBatchSize=<rows>} sets the rows per
   * Arrow cached batch ({@code spark.sql.execution.arrow.maxRecordsPerBatch}; the Arrow cache
   * ignores {@code spark.sql.inMemoryColumnarStorage.batchSize}) in the SQL suites' sessions. It
   * is not an emit option: {@link #parse} passes over it, and the sessions read
   * {@link #ARROW_BATCH_SIZE_ROWS}.
   */
  public static final String ARROW_BATCH_SIZE = "arrowBatchSize";

  /**
   * The batch sizes the axis runs: one row; three, a batch that is all epilogue at any width;
   * and seventeen, just past two lane groups of eight.
   */
  public static final List<Integer> ARROW_BATCH_SIZES = List.of(1, 3, 17);

  /** This JVM's rows per Arrow cached batch, when its configuration names one. */
  public static final OptionalInt ARROW_BATCH_SIZE_ROWS = arrowBatchSizeOf(CONFIG);

  /**
   * The options every test starts from: the defaults with this JVM's configuration applied.
   * Declared after the axis's names, which {@code parse} reads while this class initialises.
   */
  public static final VarkaEmitOptions BASE = parse(CONFIG);

  /**
   * The tag of a test whose subject is the defaults' emitted structure - op counts, a method
   * count, a {@code HugeMethodLimit} crossing, bytes compared byte for byte, the size a shape
   * declines at. Under a configuration it would measure nothing new, so the matrix cancels it
   * there.
   */
  public static final String PINS_DEFAULTS_TAG = "org.apache.spark.sql.varka.PinsDefaults";

  /** The message a {@code PinsDefaults} test is cancelled with under {@code config}. */
  public static String pinsDefaultsMessage(String config) {
    return "pins the defaults' structure; not run under " + config;
  }

  /**
   * The tag of a test whose subject is the C2 code a kernel compiles to - its tiers, its traps,
   * its answers on the way up - which checks the lowerings as the JIT runs them for users, at the
   * defaults; every row is checked so each night. Under a configuration it runs only where the
   * configuration changes what C2 is given beyond the bytes ({@link #C2_OPTIONS}), and is
   * cancelled elsewhere (VARKA-517).
   */
  public static final String C2_CODE_TAG = "org.apache.spark.sql.varka.C2Code";

  /**
   * The options that change what C2 compiles a kernel against, not only its bytes: a second
   * vector species in the JVM (the lane count, the half species), the instructions C2 may use,
   * or a construction of several Vector API calls in place of each {@code fromLong} intrinsic,
   * which C2 compiles otherwise (VARKA-375). The narrow store's form changes which calls a
   * kernel makes, not the species or the instructions; its configuration reaches C2 through its
   * table subject's {@code lanesOverride=4} ({@code VarkaEmitOption.TABLE}). Whether C2 counts
   * the main loop ({@code uncountedMainLoop}, VARKA-383) decides the loop nest and its traps. A
   * math port (the options named {@code mathPort...}) is a sequence of Vector API calls in place
   * of a per-lane call (of the row path, for hypot): its int lanes add the half-width int species
   * to a 64-bit kernel, and its blends are masks, which box where C2 lowers none (VARKA-636).
   * The decimal int arm ({@code decimalIntLane}) drives a qualifying condition's kernel at the
   * int species in place of the long one, a second species in the JVM (VARKA-347 2.3), and a
   * checked int multiply's other form ({@code checkedIntMultiply}) drives an int kernel at the long
   * species (VARKA-95). The strip
   * ({@code stripCalls}, VARKA-784) rewrites the main loop into a chunk loop of stages over a
   * scratch plane, and a scalar loop of library calls in place of unrolled lane reads. A copy of
   * long columns a row at a time ({@code nanosForm}, VARKA-699) is a scalar loop for C2 to unroll
   * in place of a loop of vectors.
   */
  public static final Set<String> C2_OPTIONS = Set.of(
      "lanesOverride",
      "narrowHalfSpecies",
      "useAVX",
      "maskFromWord",
      "uncountedMainLoop",
      "mathPortSinh",
      "mathPortCosh",
      "mathPortTanh",
      "mathPortExp",
      "mathPortExpm1",
      "mathPortLog",
      "mathPortLog10",
      "mathPortLog1p",
      "mathPortPow",
      "mathPortAsin",
      "mathPortAcos",
      "mathPortAtan",
      "mathPortAtan2",
      "mathPortHypot",
      "mathPortDispatch",
      "mathPortSin",
      "mathPortCos",
      "decimalIntLane",
      "checkedIntMultiply",
      "stripCalls",
      "nanosForm");

  /** Whether {@code config} sets an option of {@link #C2_OPTIONS}. */
  public static boolean changesC2(String config) {
    for (String part : config.split("[,_]")) {
      int eq = part.indexOf('=');
      if (eq > 0 && C2_OPTIONS.contains(part.substring(0, eq))) {
        return true;
      }
    }
    return false;
  }

  /** The message a {@code C2Code} test is cancelled with under {@code config}. */
  public static String c2CodeMessage(String config) {
    return "checks the C2 code of the defaults' kernels; " + config + " changes only their bytes";
  }

  private static OptionalInt arrowBatchSizeOf(String config) {
    for (String pair : config.split(",")) {
      String[] kv = pair.trim().split("=", 2);
      if (kv.length == 2 && kv[0].equals(ARROW_BATCH_SIZE)) {
        return OptionalInt.of(Integer.parseInt(kv[1].trim()));
      }
    }
    return OptionalInt.empty();
  }

  /**
   * {@code name=value[,name=value]} applied over the defaults, each name looked up in
   * {@code VarkaEmitOption.TABLE}. A flag takes only {@code true} or {@code false}, and an enum
   * only one of its constants, so a typo is refused rather than silently selecting the default.
   */
  public static VarkaEmitOptions parse(String spec) {
    return parseOver(VarkaEmitOptions.DEFAULTS, spec);
  }

  /** {@link #parse}'s values applied over {@code base} rather than over the defaults. */
  public static VarkaEmitOptions parseOver(VarkaEmitOptions base, String spec) {
    VarkaEmitOptions options = base;
    if (spec.isEmpty()) {
      return options;
    }
    for (String pair : spec.split(",")) {
      String[] kv = pair.trim().split("=", 2);
      if (kv.length != 2) {
        throw new IllegalArgumentException("expected name=value, got '" + pair + "'");
      }
      String name = kv[0].trim();
      String value = kv[1].trim();
      if (kv[0].equals(ARROW_BATCH_SIZE) && Integer.parseInt(value) > 0) {
        continue;
      }
      options = switch (VarkaEmitOption.named(name)) {
        case VarkaEmitOption.Count count -> count.with(options, Integer.parseInt(value));
        case VarkaEmitOption.Flag flag -> switch (value.toLowerCase(Locale.ROOT)) {
          case "true" -> flag.with(options, true);
          case "false" -> flag.with(options, false);
          default -> throw new IllegalArgumentException(
              kv[0] + ": expected true or false, got " + value.toLowerCase(Locale.ROOT));
        };
        case VarkaEmitOption.Choice<?> choice -> choice.withNamed(options, value);
      };
    }
    return options;
  }

  /**
   * The lane counts the matrix emits for besides the machine's own: the widths either side of
   * the laptop's eight. {@code lanesOverride} has no audit values - the bytes oracle emits every
   * shape at two widths already - so its matrix values are named here.
   */
  private static final List<Integer> LANE_COUNTS = List.of(4, 16);

  /**
   * Every configuration, in table order: each non-default arm of each option the fuzzer's
   * general draws vary ({@link VarkaEmitOption#drawnInGeneral}: not a fault injector or a
   * miscompiled form, and not an option that changes only a shape holding one node kind, which
   * changes no kernel without that node, unless the compiler builds that node,
   * {@link #compiledNodeReads}) - a flag's other value, an enum's other constants, a
   * count's audit values - and the lane counts above. Derived from the table, so a new option
   * joins with its entry. Then the batch-size axis, which changes the sessions' cached batches
   * rather than an option.
   *
   * <p>A flag or choice whose {@code VarkaEmitOption.Subject} is not the defaults runs over
   * that subject, {@code denseValidityOnce=false,validityByBitmap=false,validityOrFirst=false}:
   * at the defaults the value emits the defaults' bytes, and the configuration would test nothing
   * (VARKA-247).
   *
   * <p>An arm runs only if it emits something the defaults and the option's other arms do not, by
   * {@link #emissionKey}: see {@link #distinctArms}.
   */
  public static List<String> configurations() {
    VarkaEmitOptions defaults = VarkaEmitOptions.DEFAULTS;
    var out = new ArrayList<String>();
    for (VarkaEmitOption option : VarkaEmitOption.TABLE) {
      if (!VarkaEmitOption.drawnInGeneral(option) && !compiledNodeReads(option)) {
        continue;
      }
      List<String> arms = distinctArms(option.arms(), defaults).stream()
          .map(VarkaEmitOption.Arm::name)
          .toList();
      if (option.name().equals("lanesOverride")) {
        LANE_COUNTS.forEach(n -> out.add("lanesOverride=" + n));
      } else if (!VarkaEmitOption.subject(option).equals(VarkaEmitOption.Subject.DEFAULTS)) {
        arms.forEach(arm -> out.add(VarkaEmitOption.subject(option).label() + "," + arm));
      } else {
        out.addAll(arms);
      }
    }
    ARROW_BATCH_SIZES.forEach(rows -> out.add(ARROW_BATCH_SIZE + "=" + rows));
    return List.copyOf(out);
  }

  /**
   * The node kinds the compiler builds end to end whose own options the matrix runs, though the
   * general draws leave such an option out ({@link VarkaEmitOption#readOnlyBy}): a coverage row
   * holds the node, so a configuration of its option reruns suites that emit it. A
   * {@code WidenDecimal} is every decimal output's root since the TIME producers (VARKA-157), so
   * {@code decimalStore=SELECT_FROM} runs; a {@code ConvertLane} is every floating cast's, so
   * {@code wideConversionForm}'s two other arms, {@code roundToOddByShifts} and
   * {@code narrowConversionForm}'s two other arms run, over {@code useAVX=2}, where the forms are
   * read; a {@code MathUnary} is every math row's, so each one-operand {@code mathPort*} flag
   * runs, the compiler building the function's port in its place; a {@code MathBinary} is
   * {@code pow}'s and {@code atan2}'s, so {@code mathPortPow} and {@code mathPortAtan2} run, and
   * {@code mathPortHypot} with them, the same family reading it where it decides whether to
   * build hypot's port. A {@code WideMul} is every widening product's and every rescale's word
   * pair since row 361a, so {@code decimalWideMulLow=MULVL} and
   * {@code decimalSignWord}'s two other arms run (VARKA-361.md 361b). A {@code Zoned} node is
   * what a field of a {@code TIMESTAMP} compiles to in a zone whose offset changes, so
   * {@code zoneForm}'s, {@code zoneStep}'s, {@code zoneIndex}'s, {@code zoneStepMask}'s and {@code
   * materializeZoneLocal}'s other arms run. A {@code PairRemainder} is every remainder of 128-bit
   * decimals, so {@code decimalRemainderTwoLane} runs, over the two long lanes its form is for. An
   * {@code IntArith} is what every int {@code *} compiles to, so {@code checkedIntMultiply}'s
   * other arm runs (VARKA-95). A {@code ClockField} is what a clock's fields compile to, so
   * {@code clockTurns}'s other arm runs (VARKA-879).
   */
  static final Set<Class<? extends VarkaVectorIR>> COMPILED_NODE_KINDS = Set.of(
      VarkaDecimalNodes.WidenDecimal.class, VarkaConversionNodes.ConvertLane.class,
      VarkaMathNodes.MathUnary.class, VarkaMathNodes.MathBinary.class,
      VarkaDecimalNodes.WideMul.class, VarkaVectorIR.Zoned.class,
      VarkaDivisionNodes.PairRemainder.class, VarkaIntNodes.IntArith.class,
      VarkaDivisionNodes.ClockField.class);

  /**
   * The options of a {@code DecimalColumn} the matrix runs: the decimal load's forms, which every
   * kernel over a 64-bit decimal column reads, so every decimal coverage row reruns under each
   * (VARKA-347 3 item 3), and the int arm, which the precision-9 condition rows reach. The
   * column's other option, {@code decimalAbsLanewise}, is read only by an {@code abs} over its
   * value, and stays out.
   */
  static final Set<String> DECIMAL_LOAD_FORMS =
      Set.of("decimalLoad", "decimalCheckShuffleFree", "decimalIntLane");

  /**
   * Whether {@code option} is one of a node kind's own (it is not {@code drawnInGeneral}) whose
   * node the compiler builds ({@link #COMPILED_NODE_KINDS}), or one of the decimal load's forms
   * ({@link #DECIMAL_LOAD_FORMS}), with a drawn reason.
   */
  static boolean compiledNodeReads(VarkaEmitOption option) {
    return option.reason().drawn() && (VarkaEmitOption.readOnlyBy(option)
        .map(COMPILED_NODE_KINDS::contains).orElse(false)
        || DECIMAL_LOAD_FORMS.contains(option.name()));
  }

  /** The {@code -XX:UseAVX} level that stands for every level whose converts fall back. */
  static final int FALLBACK_USE_AVX = 2;

  /**
   * The level that stands for the levels whose converts fall back and that have no hardware
   * gather, those below {@link VarkaTableLookup#GATHER_MIN_AVX}: a {@code TableLookup} reads its
   * table by one load a lane there, and by a gather at {@link #FALLBACK_USE_AVX}.
   */
  static final int NO_GATHER_USE_AVX = 0;

  /**
   * The emit level the generated records that credit a fused form are written at
   * ({@code casts_fused.tsv}, {@code casts_suites.tsv}, the coverage table and the census
   * read from them), and the harnesses that hold those rows run at: the level an x86
   * session without AVX512DQ resolves to at a 256-bit species, as the runners' EPYC 7763
   * does ({@code VarkaSessionEmit.FALLBACK_LEVEL}). A record's "fused" means fused on an
   * x86 host at this level. The defaults' unknown level, which a session keeps on a host
   * it cannot read, still declines a {@code BIGINT} conversion to a floating lane
   * (`VARKA-343.md` A.4.5, part 343L). Production code does not read it.
   */
  public static final int CREDIT_USE_AVX = FALLBACK_USE_AVX;

  /**
   * {@code options} at {@link #CREDIT_USE_AVX} where they name no level, and unchanged
   * where they name one (a matrix configuration of {@code useAVX}). Where the form is
   * {@code wideConversionForm=AUTO} it is the {@code MAGIC} that value is at a 256-bit species,
   * the width the records are written at: the generated files read the same on a JVM at 128
   * bits, where {@code AUTO} would be the scalar lanes (VARKA-796).
   */
  public static VarkaEmitOptions credited(VarkaEmitOptions options) {
    var named = options.levelUnknown() ? options.withUseAVX(CREDIT_USE_AVX) : options;
    return named.wideConversionForm() == VarkaEmitOptions.WideConversionForm.AUTO
        ? named.withWideConversionForm(VarkaEmitOptions.WideConversionForm.MAGIC) : named;
  }

  /** The defaults at {@link #CREDIT_USE_AVX}: what the records compile under. */
  public static final VarkaEmitOptions CREDIT = credited(VarkaEmitOptions.DEFAULTS);

  /**
   * Whether {@code o} takes the bounded forms: {@code wideConversionForm} resolving to
   * {@code MAGIC}, as the default does at every long lane count but two, where the converts fall
   * back (levels 1 and 2). From level 3 one instruction converts every value and no window
   * stands, whatever the option holds.
   */
  public static boolean boundedForms(VarkaEmitOptions o) {
    return o.convertsFallBack()
        && o.resolvedWideConversionForm() == VarkaEmitOptions.WideConversionForm.MAGIC;
  }

  /**
   * Whether a {@code D2L} or {@code F2L} under {@code o} takes the scalar lanes, which the plan
   * admits at the unknown level too: {@code wideConversionForm} resolving to {@code SCALAR},
   * as the default does at two long lanes (VARKA-796). Public for the benchmarks and the sql/core
   * suites, which cannot reach the lowering.
   */
  public static boolean scalarToLong(VarkaEmitOptions o) {
    return o.resolvedWideConversionForm() == VarkaEmitOptions.WideConversionForm.SCALAR;
  }

  /** A BIGINT cast's domain bound under {@code o}: inside MAGIC's 2^51 window, or the long's. */
  public static String bigintCastBound(VarkaEmitOptions o) {
    boolean magic = boundedForms(o);
    return magic ? "2.0E15" : "9.0E18";
  }

  /**
   * A day-time interval's whole-second bound under {@code o}, for a row that converts its
   * microseconds to a double: inside MAGIC's 2^51-microsecond window (2.2E9 seconds), or past
   * every interval (the long's 9.2E12 seconds).
   */
  public static String intervalSecondsBound(VarkaEmitOptions o) {
    boolean magic = boundedForms(o);
    return magic ? "2.2E9" : "9.3E12";
  }

  /**
   * The domain of a row that converts a long to a double and has no other guard: the bounded
   * {@code L2D}'s window, {@code |v| <= 2^51}. It stands under {@code wideConversionForm=MAGIC},
   * the default; any other form converts every long, so {@link #atRunDomain} drops it.
   */
  public static final String LONG_WINDOW_DOMAIN =
      "l BETWEEN -2251799813685248 AND 2251799813685247";

  /**
   * The rows whose one guard is the bounded forms' window: a long or the microseconds of a
   * {@code TIMESTAMP} converted to a double, and a {@code try_cast} to {@code BIGINT}, a
   * {@code timestamp_seconds} of a floating value or a {@code try_} product or quotient of a
   * day-time interval by a double, whose own guards only null a lane. Another form guards nothing
   * there, so the recorded domain stands only where {@link #boundedForms} holds.
   */
  private static final Set<String> WINDOW_ONLY_ROWS =
      Set.of("CAST(l AS DOUBLE)", "CAST(ts AS DOUBLE)", "CAST(ts AS FLOAT)",
          "try_cast(x AS BIGINT)", "try_cast(f AS BIGINT)",
          "timestamp_seconds(x)", "timestamp_seconds(f)",
          "try_multiply(dt, x)", "try_divide(dt, x)");

  /**
   * The domain of {@code floor(x)} and {@code ceil(x)} to a bigint under the bounded forms: the
   * doubles inside {@code |x| < 2^51}, with a NaN, which the emission blends to 0 before the
   * window.
   */
  public static final String ROUNDING_WINDOW_DOMAIN = "CASE WHEN x IS NOT NULL THEN "
      + "(x > -2.251799813685248E15 AND x < 2.251799813685248E15) OR isnan(x) END";

  /**
   * The same under any other form: the doubles Spark's ANSI floor and ceil to a bigint pass,
   * {@code [-2^63, 2^63 - 1024]}, with a NaN inside, which {@code MathUtils.doubleToLong} sends
   * to 0.
   */
  public static final String ROUNDING_WHOLE_DOMAIN = "CASE WHEN x IS NOT NULL THEN "
      + "(x >= -9.223372036854776E18 AND x <= 9.223372036854775E18) OR isnan(x) END";

  /**
   * The row {@code sql}'s recorded {@code domain} as this run holds it: {@link
   * #atRunBigintCastBound} of it, or empty where the row's only guard is a window this run's
   * forms do not take.
   */
  public static String atRunDomain(String sql, String domain) {
    if (domain.equals(ROUNDING_WINDOW_DOMAIN) && !boundedForms(credited(BASE))) {
      return ROUNDING_WHOLE_DOMAIN;
    }
    return domainDropped(sql) ? "" : atRunBigintCastBound(domain);
  }

  /** Whether this run's forms leave the row {@code sql} with no guard, so with no domain. */
  public static boolean domainDropped(String sql) {
    return WINDOW_ONLY_ROWS.contains(sql) && !boundedForms(credited(BASE));
  }

  /**
   * {@code domain}, recorded at the defaults' bounds, with this run's ({@code BASE}'s) bounds:
   * the BIGINT cast's and the interval's seconds.
   */
  public static String atRunBigintCastBound(String domain) {
    String at = domain.replace(bigintCastBound(CREDIT), bigintCastBound(credited(BASE)));
    if (!boundedForms(credited(BASE))) {
      return at;
    }
    // The day-time product's recorded domain is Spark's; under MAGIC the bounded L2D tests the
    // count first, whatever the factor holds, and the D2L the product: the count's bound stands
    // alone, so a count past the window beside a null factor is outside, not unknown.
    String b = intervalSecondsBound(credited(BASE));
    return withWindow(DT_PRODUCT, "try_multiply", withWindow(DT_QUOTIENT, "try_divide", at, b),
        b);
  }

  /**
   * {@code domain} with each day-time row's Spark-only clause over {@code function} replaced by
   * the clause inside MAGIC's window of {@code b} whole seconds: the count's bound first and
   * alone, then the result's.
   */
  private static String withWindow(java.util.regex.Pattern pattern, String function,
      String domain, String b) {
    return pattern.matcher(domain).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
        "CAST(dt AS BIGINT) BETWEEN -" + b + " AND " + b + " AND if(dt IS NULL OR " + m.group(1)
            + " IS NULL, NULL, " + function + "(dt, " + m.group(1) + ") IS NOT NULL AND CAST("
            + function + "(dt, " + m.group(1) + ") AS BIGINT) BETWEEN -" + b + " AND " + b
            + ")"));
  }

  private static final java.util.regex.Pattern DT_PRODUCT = java.util.regex.Pattern.compile(
      "if\\(dt IS NULL OR (\\w+) IS NULL, NULL, try_multiply\\(dt, \\1\\) IS NOT NULL\\)");

  private static final java.util.regex.Pattern DT_QUOTIENT = java.util.regex.Pattern.compile(
      "if\\(dt IS NULL OR (\\w+) IS NULL, NULL, try_divide\\(dt, \\1\\) IS NOT NULL\\)");

  /**
   * Whether {@code reason} is the kernel plan's refusal of a conversion at the unknown level.
   */
  public static boolean isUnknownLevelDecline(String reason) {
    return reason.contains("at an unknown emit level");
  }

  /**
   * {@code options} as the compiler and the emitter can tell them apart. {@code useAVX} reaches
   * them through three predicates of the level: {@link VarkaEmitOptions#convertsFallBack}, which
   * picks the 64-bit constant division's form and a {@code BIGINT} conversion's AVX2 form and so
   * moves the bytes; {@link VarkaEmitOptions#levelUnknown}, at which the kernel plan declines
   * a {@code BIGINT} conversion to {@code FLOAT} or {@code DOUBLE} and so moves which shapes have
   * a kernel at all, and at which the default {@code longDivide} has no mask at two long lanes, as
   * below AVX-512; and {@link VarkaTableLookup#gatherPays}, which reads a {@code TableLookup}
   * (the Intel sin and cos ports') by a gather only from {@link VarkaTableLookup#GATHER_MIN_AVX},
   * and by one load a lane below it (VARKA-774). Together they make four classes: the levels
   * below AVX-512 that have a gather emit as {@link #FALLBACK_USE_AVX} does, and those below
   * that, 0 and 1, as {@link #NO_GATHER_USE_AVX} does; the unknown level, the defaults', divides
   * as AVX-512 does at any lane count but two and declines the conversions; and level 3 and above
   * convert in one instruction, and key as {@link VarkaEmitOptions#AVX512_LEVEL}. Level 3 emits
   * the unknown level's bytes for a shape both admit only where {@code longDivide} and
   * {@code wideConversionForm} resolve alike, as they do by default at four long lanes and more.
   * {@code VarkaEmittedBytesSuite} holds each arm the key
   * moves to its key's bytes over the oracle's shapes, so a new reader of the level that tells two
   * of one class apart fails there.
   */
  static VarkaEmitOptions emissionKey(VarkaEmitOptions options) {
    int level;
    if (options.convertsFallBack()) {
      level = options.useAVX() < VarkaTableLookup.GATHER_MIN_AVX
          ? NO_GATHER_USE_AVX : FALLBACK_USE_AVX;
    } else if (options.levelUnknown()) {
      level = VarkaEmitOptions.USE_AVX_UNKNOWN;
    } else {
      level = VarkaEmitOptions.AVX512_LEVEL;
    }
    return options.withUseAVX(level);
  }

  /**
   * The arms of one option that emit something new: an arm whose {@link #emissionKey} is the
   * defaults' is left out, and of arms that share a key one runs, the one whose options are the
   * key itself where there is one, else the first. So {@code useAVX=0} and {@code 1} run once, as
   * {@code useAVX=0}, {@code useAVX=2} runs once, and {@code useAVX=3} runs as the one level that
   * admits the {@code BIGINT} conversions as one instruction.
   */
  static List<VarkaEmitOption.Arm> distinctArms(List<VarkaEmitOption.Arm> arms,
      VarkaEmitOptions defaults) {
    VarkaEmitOptions defaultsKey = emissionKey(defaults);
    var byKey = new LinkedHashMap<VarkaEmitOptions, VarkaEmitOption.Arm>();
    for (VarkaEmitOption.Arm arm : arms) {
      VarkaEmitOptions options = arm.apply().apply(defaults);
      VarkaEmitOptions key = emissionKey(options);
      if (options.equals(defaults) || key.equals(defaultsKey)) {
        continue;
      }
      if (!byKey.containsKey(key) || options.equals(key)) {
        byKey.put(key, arm);
      }
    }
    return List.copyOf(byKey.values());
  }

  // ---------------------------------------------------------------------------------------------
  // The declines a configuration explains
  // ---------------------------------------------------------------------------------------------

  /**
   * Whether {@code options} themselves explain a decline the compiler gave as {@code reason}: a
   * narrow value needs a narrow species named at a baked lane count, and these options bake none
   * for the lane that would read or store it - {@code validityByWidth} off bakes no lane, and a
   * {@code lanesOverride} past a lane's widest species (sixteen long lanes) bakes none for that
   * lane. The row engine answers such a row (VARKA-329, `VARKA-332.md` 2.5). The same reason under
   * options that do bake the lane is not explained, so a test that admits it still fails there.
   */
  public static boolean isUnbakedWidthDecline(VarkaEmitOptions options, String reason) {
    return (reason.startsWith(VarkaKernelPlan.NO_BAKED_INT_LANES)
            && Lane.emitLanes(options, Lane.INT) == 0)
        || (reason.startsWith(VarkaKernelPlan.NO_BAKED_LONG_LANES)
            && Lane.emitLanes(options, Lane.LONG) == 0)
        // A per-lane math call is unrolled over the double lanes, so it needs them baked too.
        || (reason.startsWith(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL)
            && Lane.emitLanes(options, Lane.DOUBLE) == 0);
  }

  /**
   * Whether {@code options} or this JVM explain a decline the compiler gave as {@code reason}
   * for a function that fuses only as its port, with no per-lane call to keep (row 751's
   * {@code hypot}): {@code mathPortHypot} off, {@code cse} off, {@code methodByteBudget} 0 or an
   * explicit {@code maxChainDepth} (the port with its operands does not fit the budgets),
   * {@code lanesOverride} at two 64-bit lanes or fewer, where the port's blends would box, or a
   * JVM other than JDK 25. A host whose 64-bit masks fall back is the compile's admission, which
   * these suites leave off. The row engine answers such a row, so a pool that draws the rows
   * fusing alone leaves it out, as {@link #isUnbakedWidthDecline} leaves out a narrow value. The
   * same reason under options that explain none of it is not explained, so a test that admits it
   * there still fails.
   */
  public static boolean isPortOnlyDecline(VarkaEmitOptions options, String reason) {
    return (reason.contains("hypot fuses only as its port") && !options.mathPortHypot())
        || (reason.contains("hypot's port needs cse") && !options.cse())
        || (reason.contains("hypot's port does not fit the budgets")
            && (options.methodByteBudget() == 0 || options.maxChainDepth() != 0))
        || (reason.contains("hypot's port would box")
            && options.lanesOverride() != 0 && options.lanesOverride() <= 2)
        || (reason.contains("hypot's port is Spark's bits on JDK 25 only")
            && !VarkaMathPort.hypotAnswersSparksCall());
  }

  // ---------------------------------------------------------------------------------------------
  // The skip list
  // ---------------------------------------------------------------------------------------------

  /**
   * What a configuration is expected to do to a test: fail it, leave it fusing nothing, or fail
   * it on some draws of a seed. A {@code fails} line whose test passes is stale and fails it; a
   * {@code draws} line cancels a failure and lets a pass pass, so it never goes stale. That is
   * for a test whose cases follow a seed's draws from the coverage table, where a row the table
   * gains moves which draw meets what the configuration breaks, so the test fails on one table
   * and passes on the next; {@link #SEEDED_DRAWS} names the tests, and the lint refuses the kind
   * on any other.
   */
  public enum Kind {
    FAILS("fails"),
    DECLINES("declines"),
    DRAWS("draws");

    /** The word the skip list uses. */
    public final String word;

    Kind(String word) {
      this.word = word;
    }

    @Override
    public String toString() {
      return word;
    }

    /** The kind the skip list's word names; {@link NoSuchElementException} for any other. */
    public static Kind named(String word) {
      for (Kind k : values()) {
        if (k.word.equals(word)) {
          return k;
        }
      }
      throw new NoSuchElementException("no skip kind named '" + word + "'");
    }
  }

  /** One line of the skip list: a test a configuration is expected to break, and why. */
  public record Skip(String config, String suite, String test, Kind kind, String reason) {}

  // varka-lint: seeded-draws-begin
  /**
   * The tests whose cases are drawn from the coverage table by a seed, by suite, each named by
   * the start of its name (the seed and the count follow it): the only tests a {@code draws}
   * line may name. {@code dev/varka_lint.py} reads this block.
   */
  public static final Map<String, List<String>> SEEDED_DRAWS = Map.of(
      "VarkaSparkFuzzSuite", List.of("random compositions agree with the row engine"),
      "VarkaCoverageCompositionFuzzSuite", List.of(
          "random projections of coverage rows are fused or declined in bytes",
          "random conjunctions of coverage predicates are fused or declined in bytes",
          "random projections over more columns than a kernel reads are fused or declined"));
  // varka-lint: seeded-draws-end

  /** Whether {@code test} of {@code suite} draws its cases from a seed ({@link #SEEDED_DRAWS}). */
  public static boolean isSeeded(String suite, String test) {
    return SEEDED_DRAWS.getOrDefault(suite, List.of()).stream().anyMatch(test::startsWith);
  }

  /** The committed skip list, relative to {@code spark.test.home}. */
  public static final String SKIPS_PATH = "sql/varka/matrix/skips.tsv";

  /**
   * {@code sql/varka/matrix/skips.tsv}: tab separated configuration, suite (simple name), test
   * name, kind and reason; {@code #} starts a comment line.
   */
  public static List<Skip> parseSkips(String text) {
    var out = new ArrayList<Skip>();
    for (String raw : text.split("\n")) {
      String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      String[] f = line.split("\t");
      if (f.length != 5) {
        throw new IllegalArgumentException(SKIPS_PATH + ": malformed line '" + line + "'");
      }
      out.add(new Skip(f[0], f[1], f[2], Kind.named(f[3]), f[4]));
    }
    return List.copyOf(out);
  }

  // The committed list once read; null until a read succeeds. A read that fails throws its own
  // exception to that caller and leaves the next to read again, as a Scala lazy val does.
  private static volatile List<Skip> skips;

  /** The committed skip list, read once. */
  public static List<Skip> skips() {
    List<Skip> list = skips;
    if (list == null) {
      synchronized (VarkaMatrixRuns.class) {
        list = skips;
        if (list == null) {
          Path file = Path.of(System.getProperty("spark.test.home", "."), SKIPS_PATH);
          try {
            list = Files.exists(file)
                ? parseSkips(Files.readString(file, StandardCharsets.UTF_8))
                : List.of();
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
          skips = list;
        }
      }
    }
    return list;
  }

  /**
   * The {@code fails} or {@code draws} entry for this test under {@code config}, if the skip list
   * has one.
   */
  public static Optional<Skip> expectedFailure(List<Skip> entries, String config, String suite,
      String test) {
    return expectedFailure(entries, config, "", suite, test);
  }

  /**
   * {@link #expectedFailure(List, String, String, String)} for a JVM that also runs under a
   * platform: an entry under the platform's name counts as well as one under {@code config}.
   */
  public static Optional<Skip> expectedFailure(List<Skip> entries, String config, String platform,
      String suite, String test) {
    return entries.stream()
        .filter(s -> (s.kind() == Kind.FAILS || s.kind() == Kind.DRAWS)
            && (s.config().equals(config) || (!platform.isEmpty() && s.config().equals(platform)))
            && s.suite().equals(suite) && s.test().equals(test))
        .findFirst();
  }

  // ---------------------------------------------------------------------------------------------
  // Running one test
  // ---------------------------------------------------------------------------------------------

  // Batches the Varka kernels have processed in this JVM so far, or -1 where nothing counts them.
  private static volatile LongSupplier fusedBatches = () -> -1L;

  /**
   * Batches the Varka kernels have processed in this JVM so far, or -1 where nothing counts
   * them. The SQL suites' sessions set it; the emitter suites run their kernels directly and a
   * decline there fails the test, so they need no count.
   */
  public static LongSupplier fusedBatches() {
    return fusedBatches;
  }

  public static void setFusedBatches(LongSupplier counter) {
    fusedBatches = counter;
  }

  /** A test body, which may throw anything a test may. */
  @FunctionalInterface
  public interface Body<T> {
    T run() throws Throwable;
  }

  /**
   * How a test framework cancels and fails a test, and how it tells a cancel: the body's own
   * cancel passes through {@link #around} untouched, as a cancel and not a failure. The two
   * factories return a {@code Throwable}, not a {@code RuntimeException}, because JUnit's failure,
   * opentest4j's {@code AssertionFailedError}, is an {@code Error}.
   */
  public record Outcomes(
      Function<String, Throwable> cancel,
      Function<String, Throwable> fail,
      Class<? extends Throwable> cancelled) {}

  /**
   * Runs one test under the matrix. A test the skip list expects to fail under this JVM's
   * configuration is cancelled with the entry's reason when it fails, and fails as a stale entry
   * when it passes, unless the entry is a {@code draws} one, which lets a pass pass. Every test's
   * fused-batch count goes to the report file when one is named.
   */
  public static <T> T around(String suite, String test, Outcomes outcomes, Body<T> body)
      throws Throwable {
    return around(skips(), CONFIG, Optional.ofNullable(System.getProperty(REPORT_PROPERTY)),
        suite, test, outcomes, body);
  }

  /** {@link #around} with its skip list, configuration and report named: the seam its tests use. */
  public static <T> T around(List<Skip> entries, String config, Optional<String> report,
      String suite, String test, Outcomes outcomes, Body<T> body) throws Throwable {
    Optional<Skip> expected = expectedFailure(entries, config, PLATFORM, suite, test);
    // A test nothing of which this configuration changes was run by the defaults' run already
    // (VarkaTestReach): it passes here unrun, with no fused count for the declining check.
    if (VarkaTestReach.skips(config, suite, test, expected.isPresent())) {
      return null;
    }
    VarkaTestReach.begin();
    long before = fusedBatches.getAsLong();
    boolean cancelled = false;
    try {
      if (expected.isEmpty()) {
        return body.run();
      }
      Skip skip = expected.get();
      Throwable failure = null;
      T result = null;
      try {
        result = body.run();
      } catch (Throwable t) {
        if (outcomes.cancelled().isInstance(t)) {
          throw t;
        }
        failure = t;
      }
      if (failure != null) {
        throw outcomes.cancel().apply("expected to fail under " + skip.config() + ": "
            + skip.reason() + " (" + failure.getClass().getSimpleName() + ")");
      }
      if (skip.kind() == Kind.DRAWS) {
        // This seed's draws met nothing the configuration breaks; the next table's may.
        return result;
      }
      throw outcomes.fail().apply("stale entry in " + SKIPS_PATH + ": '" + test + "' of " + suite
          + " passes under " + skip.config() + "; remove the line");
    } catch (Throwable t) {
      cancelled = outcomes.cancelled().isInstance(t);
      throw t;
    } finally {
      VarkaTestReach.end(suite, test, cancelled);
      if (report.isPresent()) {
        long after = fusedBatches.getAsLong();
        long fused = before < 0 || after < 0 ? -1L : after - before;
        synchronized (VarkaMatrixRuns.class) {
          try (var writer = new FileWriter(report.get(), StandardCharsets.UTF_8, true)) {
            writer.write(suite + "\t" + test + "\t" + fused + "\n");
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        }
      }
    }
  }
}
