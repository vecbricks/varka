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
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.internal.SQLConf$;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;

/**
 * Spark's own answer to which census entries take a nanosecond timestamp (VARKA-661): for each
 * line of {@code nanos_admission.tsv}, an entry and one of the two nanosecond census types, the
 * entry's call is analyzed and checked over a column of the type at each precision, with
 * {@code spark.sql.timestampNanosTypes.enabled} set on and under both settings of
 * {@code spark.sql.ansi.enabled}. {@code dev/varka_census.py} admits a nanosecond type for an
 * entry from these answers and from no list, where Spark takes the call under at least one of the
 * two settings, so a sync of Spark that moves an answer fails this suite with the command that
 * writes the file again.
 *
 * <p>The file's lines are the census's: {@code python3 dev/varka_census.py --asked} writes one
 * for each entry it asks and each type. This suite fails where an asked entry has no line, answers
 * the lines it finds and adds none. While it regenerates it does not compare the lines with the
 * asked entries: {@code --asked} has just written them from the curated file, and
 * {@code census.tsv} is rewritten only afterwards.
 */
@VarkaSuite
public final class VarkaNanosAdmissionSuite {

  private static final String FILE = "nanos_admission.tsv";

  private static final String HEADER = "entry\ttype\tp7\tp8\tp9\tresult";

  /** A cell of an answer: Spark takes the call. Any other cell is the condition it raises. */
  private static final String ACCEPTED = "accepted";

  /** The regeneration command, which a failure names. */
  private static final String REGEN = "VARKA_NANOS_ADMISSION_REGEN=true build/sbt "
      + "'catalyst/testOnly *VarkaNanosAdmissionSuite'";

  /**
   * Each asked entry's call, over a column {@code c} of the line's type and, where the entry
   * takes two timestamps, a second column {@code c2} of the same type; every other argument is a
   * literal. An entry with no SQL of its own is asked through the SQL that builds its node:
   * {@code in_set} through the {@code IN} the optimizer rewrites. {@code try_eval} has no call:
   * no SQL builds it, and the census does not ask it. {@code timestampadd} is asked with a unit
   * both the microsecond and the nanosecond types take.
   */
  static final Map<String, String> CALLS = calls();

  private static Map<String, String> calls() {
    var m = new LinkedHashMap<String, String>();
    m.put("coalesce", "coalesce(c, c2)");
    m.put("if", "if(c IS NULL, c2, c)");
    m.put("ifnull", "ifnull(c, c2)");
    m.put("nullif", "nullif(c, c2)");
    m.put("nvl", "nvl(c, c2)");
    m.put("nvl2", "nvl2(c, c2, c)");
    m.put("when", "CASE WHEN c IS NULL THEN c2 ELSE c END");
    m.put("between", "c BETWEEN c2 AND c2");
    m.put("isnull", "isnull(c)");
    m.put("isnotnull", "isnotnull(c)");
    m.put("equal_null", "equal_null(c, c2)");
    m.put("in", "c IN (c2)");
    m.put("<=>", "c <=> c2");
    m.put("=", "c = c2");
    m.put("==", "c == c2");
    m.put(">", "c > c2");
    m.put(">=", "c >= c2");
    m.put("<", "c < c2");
    m.put("<=", "c <= c2");
    m.put("greatest", "greatest(c, c2)");
    m.put("least", "least(c, c2)");
    m.put("add_months", "add_months(c, 1)");
    m.put("datediff", "datediff(c, c2)");
    m.put("date_diff", "date_diff(c, c2)");
    m.put("date_add", "date_add(c, 1)");
    m.put("dateadd", "dateadd(c, 1)");
    m.put("date_sub", "date_sub(c, 1)");
    m.put("day", "day(c)");
    m.put("dayofyear", "dayofyear(c)");
    m.put("dayofmonth", "dayofmonth(c)");
    m.put("from_utc_timestamp", "from_utc_timestamp(c, 'Europe/Paris')");
    m.put("hour", "hour(c)");
    m.put("last_day", "last_day(c)");
    m.put("minute", "minute(c)");
    m.put("month", "month(c)");
    m.put("months_between", "months_between(c, c2)");
    m.put("next_day", "next_day(c, 'MO')");
    m.put("quarter", "quarter(c)");
    m.put("second", "second(c)");
    m.put("to_utc_timestamp", "to_utc_timestamp(c, 'Europe/Paris')");
    m.put("trunc", "trunc(c, 'MM')");
    m.put("date_trunc", "date_trunc('HOUR', c)");
    m.put("dayofweek", "dayofweek(c)");
    m.put("weekday", "weekday(c)");
    m.put("weekofyear", "weekofyear(c)");
    m.put("year", "year(c)");
    m.put("extract", "extract(SECOND FROM c)");
    m.put("date_part", "date_part('SECOND', c)");
    m.put("datepart", "datepart('SECOND', c)");
    m.put("unix_seconds", "unix_seconds(c)");
    m.put("unix_millis", "unix_millis(c)");
    m.put("unix_micros", "unix_micros(c)");
    m.put("unix_nanos", "unix_nanos(c)");
    m.put("convert_timezone", "convert_timezone('UTC', 'Europe/Paris', c)");
    m.put("time_bucket", "time_bucket(INTERVAL '1' HOUR, c)");
    m.put("hash", "hash(c)");
    m.put("xxhash64", "xxhash64(c)");
    m.put("in_set", "c IN (c2)");
    m.put("ntz_minus_ntz", "c - c2");
    m.put("datetime_sub", "c - INTERVAL '1' DAY");
    m.put("ntz_plus_dt", "c + INTERVAL '1' DAY");
    m.put("ntz_plus_ym", "c + INTERVAL '1' MONTH");
    m.put("timestampadd", "timestampadd(HOUR, 1, c)");
    m.put("timestampdiff", "timestampdiff(HOUR, c, c2)");
    return m;
  }

  /** The entries no microsecond timestamp is a control for: they take a nanosecond one alone. */
  private static final Set<String> NANOS_ONLY = Set.of("unix_nanos");

  /** The census types that hold a timestamp: an entry that admits one is asked. */
  private static final Set<String> STAMPS = Set.of("ntz", "ltz", "ntz_ns", "ltz_ns");

  /** The entry no SQL builds, which {@code NOT_ASKED} of {@code dev/varka_census.py} leaves out. */
  private static final Set<String> NOT_ASKED = Set.of("try_eval");

  /** The two microsecond timestamps: the control that tells a rejection of a type from a fault. */
  private static final List<DataType> MICROS =
      List.of(DataTypes.TimestampNTZType, DataTypes.TimestampType);

  /**
   * The conditions that are never Spark's answer about a type, by their first word: a fault of
   * Spark itself, and the preview flag off, which this suite sets on.
   */
  private static final List<String> NO_ANSWER = List.of("INTERNAL_ERROR", "FEATURE_NOT_ENABLED");

  /** The calls over two timestamps that are asked with two types (the test of mixed operands). */
  static final List<String> MIXED_CALLS = List.of("c = c2", "c IN (c2)", "coalesce(c, c2)",
      "greatest(c, c2)", "CASE WHEN c IS NULL THEN c2 ELSE c END");

  /** The registry's two nanosecond census types, each with its forms at precision 7, 8 and 9. */
  static final Map<String, List<DataType>> NANOS = new LinkedHashMap<>();

  static {
    for (VarkaTypes.Info i : VarkaTypes.all()) {
      if (i.id() == VarkaTypeId.TIMESTAMP_NTZ_NANOS || i.id() == VarkaTypeId.TIMESTAMP_LTZ_NANOS) {
        NANOS.put(i.census(), i.forms());
      }
    }
  }

  private static String home() {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    return home;
  }

  /**
   * Spark's answer to {@code call} over two columns {@code c} and {@code c2} of {@code type},
   * with the preview flag {@code nanos} and ANSI {@code ansi}: both are set here, on a copy of
   * the session's configuration, and neither is left to a default.
   */
  static VarkaChecked ask(String call, DataType type, boolean nanos, boolean ansi) {
    return ask(call, type, type, nanos, ansi);
  }

  /** {@link #ask(String, DataType, boolean, boolean)} with {@code c2} of a type of its own. */
  static VarkaChecked ask(String call, DataType type, DataType type2, boolean nanos,
      boolean ansi) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), Boolean.toString(nanos));
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    var cols = CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("c", type), VarkaSqlResolve.column("c2", type2))).toSeq();
    return SQLConf$.MODULE$.withExistingConf(conf, () -> VarkaSqlResolve.check(call, cols));
  }

  /** Whether Spark takes {@code call} over a microsecond timestamp of a kind under {@code ansi}. */
  static boolean controlTakes(String call, boolean ansi) {
    for (DataType micro : MICROS) {
      if (ask(call, micro, true, ansi).condition() == null) {
        return true;
      }
    }
    return false;
  }

  /**
   * Spark's answer to {@code call} over {@code type} under one ANSI setting: null where Spark
   * takes the call, with or without a cast that the analyzer put in; else the condition it
   * raises, whatever its class, which is a rejection of the type because the same call is taken
   * over a microsecond timestamp under the same setting. A condition of {@link #NO_ANSWER}, and
   * a condition over a call that no microsecond timestamp passes under that setting, fail: the
   * first is no answer, and the second says nothing of the type.
   */
  static String rejection(String entry, String call, DataType type, boolean ansi) {
    String condition = ask(call, type, true, ansi).condition();
    if (condition == null) {
      return null;
    }
    String what = entry + ": `" + call + "` over " + type.sql() + " with ANSI "
        + (ansi ? "on" : "off") + " is rejected with " + condition;
    for (String word : NO_ANSWER) {
      if (condition.startsWith(word)) {
        fail(what + ", which is no answer of Spark's about a type");
      }
    }
    if (!controlTakes(call, ansi)) {
      fail(what + ", and Spark takes the call over neither microsecond timestamp under that "
          + "setting, so the rejection says nothing of the type: the call in CALLS is at fault");
    }
    return condition;
  }

  /**
   * One cell, from the condition under each ANSI setting, null where Spark takes the call:
   * {@code accepted} where both take it; {@code ANSI:} or {@code LEGACY:} and the condition where
   * that setting alone rejects; the condition alone where both raise the same one; and both, each
   * after its setting, where the two differ.
   */
  static String cell(String legacy, String ansi) {
    if (legacy == null && ansi == null) {
      return ACCEPTED;
    }
    if (legacy == null) {
      return "ANSI:" + ansi;
    }
    if (ansi == null) {
      return "LEGACY:" + legacy;
    }
    return legacy.equals(ansi) ? ansi : "ANSI:" + ansi + ",LEGACY:" + legacy;
  }

  /** Whether a cell admits the type at its precision: Spark takes the call under a setting. */
  static boolean admits(String cell) {
    return cell.equals(ACCEPTED)
        || (cell.indexOf(',') < 0 && (cell.startsWith("ANSI:") || cell.startsWith("LEGACY:")));
  }

  /** The cell of {@code entry}'s {@code call} over {@code type}: both settings asked. */
  static String answer(String entry, String call, DataType type) {
    return cell(rejection(entry, call, type, false), rejection(entry, call, type, true));
  }

  /**
   * The census name of {@code call}'s result over {@code type} where it is a nanosecond type,
   * asked under ANSI, and under LEGACY where ANSI rejects the call.
   */
  private static String result(String call, DataType type) {
    DataType r = ask(call, type, true, true).dataType();
    if (r == null) {
      r = ask(call, type, true, false).dataType();
    }
    String census = r == null ? null
        : VarkaTypes.of(r).map(id -> VarkaTypes.info(id).census()).orElse(null);
    return census != null && NANOS.containsKey(census) ? census : "-";
  }

  /**
   * The lines the census asks for, each as {@code entry<tab>type}: every entry of
   * {@code census.tsv} that is in scope, is not a cast entry (the class {@code Cast}), is not in
   * {@link #NOT_ASKED} and admits a timestamp, over each nanosecond type.
   */
  private static Set<String> askedLines() throws IOException {
    var out = new LinkedHashSet<String>();
    List<String> census = Files.readAllLines(
        VarkaCensusFiles.of(home(), "census.tsv"), StandardCharsets.UTF_8);
    for (String line : census.subList(1, census.size())) {
      String[] f = line.split("\t", -1);
      if (f[3].equals("in") && !f[1].equals("Cast") && !NOT_ASKED.contains(f[0])
          && Arrays.stream(f[5].split(",")).anyMatch(STAMPS::contains)) {
        for (String type : NANOS.keySet()) {
          out.add(f[0] + "\t" + type);
        }
      }
    }
    return out;
  }

  /**
   * The file's lines with Spark's answers of today: the header, then each line of
   * {@code committed} in its order, its three answers and its result asked again. The result is
   * asked at precision 9 and only where each of the three cells admits the type.
   */
  static List<String> answered(List<String> committed) {
    var out = new ArrayList<String>();
    out.add(HEADER);
    for (String line : committed.subList(1, committed.size())) {
      String[] f = line.split("\t", -1);
      List<DataType> forms = f.length == 6 ? NANOS.get(f[1]) : null;
      assertTrue(forms != null && forms.size() == 3, "not a line of " + FILE + ": " + line);
      String call = CALLS.get(f[0]);
      assertTrue(call != null, "no call for the census entry " + f[0] + ": add it to CALLS");
      var cells = new ArrayList<String>();
      for (DataType form : forms) {
        cells.add(answer(f[0], call, form));
      }
      boolean all = cells.stream().allMatch(VarkaNanosAdmissionSuite::admits);
      out.add(String.join("\t", f[0], f[1], cells.get(0), cells.get(1), cells.get(2),
          all ? result(call, forms.get(2)) : "-"));
    }
    return out;
  }

  @Test
  @DisplayName("nanos_admission.tsv is Spark's answer for every entry the census asks")
  void committedFile() throws IOException {
    Path file = VarkaCensusFiles.of(home(), FILE);
    List<String> committed = Files.exists(file)
        ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
    assertTrue(committed.size() > 1 && committed.get(0).equals(HEADER), FILE + " holds no "
        + "line: python3 dev/varka_census.py --asked writes its lines");
    if ("true".equals(System.getenv("VARKA_NANOS_ADMISSION_REGEN"))) {
      Files.write(file, answered(committed), StandardCharsets.UTF_8);
      return;
    }
    var lines = new LinkedHashSet<String>();
    for (String line : committed.subList(1, committed.size())) {
      String[] f = line.split("\t", -1);
      lines.add(f[0] + "\t" + (f.length > 1 ? f[1] : ""));
    }
    assertEquals(askedLines(), lines, FILE + " does not hold a line for each asked entry and "
        + "type: run python3 dev/varka_census.py --asked");
    List<String> fresh = answered(committed);
    List<String> moved = VarkaCastMatrixSuite.fusionMoves(committed, fresh);
    if (!moved.isEmpty()) {
      fail("Spark's answers moved from " + FILE + ":\n  " + String.join("\n  ", moved)
          + "\nRegenerate it, then the census, with\n  " + REGEN + "\n  dev/varka_census.py");
    }
  }

  @Test
  @DisplayName("every call is taken over a microsecond timestamp, so a rejection is the type's")
  void callsAreWellFormed() {
    var broken = new ArrayList<String>();
    for (var e : CALLS.entrySet()) {
      if (NANOS_ONLY.contains(e.getKey())) {
        continue;
      }
      boolean taken = false;
      for (DataType micro : List.of(DataTypes.TimestampNTZType, DataTypes.TimestampType)) {
        for (boolean ansi : new boolean[] {false, true}) {
          taken |= ask(e.getValue(), micro, true, ansi).condition() == null;
        }
      }
      if (!taken) {
        broken.add(e.getKey() + ": " + e.getValue());
      }
    }
    assertTrue(broken.isEmpty(), "Spark takes these calls over neither microsecond timestamp, "
        + "under either ANSI setting, so a rejection over a nanosecond type would say nothing "
        + "of the type:\n  " + String.join("\n  ", broken));
  }

  @Test
  @DisplayName("the flag and ANSI are the ones this suite sets, and a broken call is no answer")
  void theFlagIsSetAndABrokenCallFails() {
    DataType ntz9 = NANOS.get("ntz_ns").get(2);
    // ANSI reaches the analyzer: beside a string, coalesce is the timestamp under it and the
    // string without it.
    assertEquals(ntz9, ask("coalesce(c, 'x')", ntz9, true, true).dataType());
    assertEquals(DataTypes.StringType, ask("coalesce(c, 'x')", ntz9, true, false).dataType());
    // A cast to a nanosecond type is parsed and checked under the flag: on, Spark takes it.
    String cast = "CAST(c AS TIMESTAMP_NTZ(8))";
    assertEquals(NANOS.get("ntz_ns").get(1), ask(cast, ntz9, true, true).dataType());
    // Off, the same text is refused by the flag's own condition, whatever the tests' default.
    assertEquals("FEATURE_NOT_ENABLED", ask(cast, ntz9, false, true).condition());
    // A call over a column the fixture lacks, a function Spark lacks and a text that does not
    // parse are faults of the call: no microsecond timestamp passes them either, so each fails
    // by name and is never written into the table as an answer.
    for (String broken : List.of("year(no_such_column)", "no_such_function(c)", "year(c")) {
      AssertionFailedError e = assertThrows(AssertionFailedError.class,
          () -> answer("planted", broken, ntz9));
      assertTrue(e.getMessage().contains("says nothing of the type"), e.getMessage());
    }
  }

  @Test
  @DisplayName("a cell names the ANSI setting that rejects, and one setting that takes admits")
  void cellsAndAdmission() {
    assertEquals("accepted", cell(null, null));
    assertEquals("ANSI:X.Y", cell(null, "X.Y"));
    assertEquals("LEGACY:X.Y", cell("X.Y", null));
    assertEquals("X.Y", cell("X.Y", "X.Y"));
    assertEquals("ANSI:Z,LEGACY:X.Y", cell("X.Y", "Z"));
    // Spark takes the call under at least one setting: the type is admitted at that precision.
    assertTrue(admits("accepted") && admits("ANSI:X.Y") && admits("LEGACY:X.Y"));
    // Both settings reject, or the cell is not answered yet: it is not.
    assertTrue(!admits("X.Y") && !admits("ANSI:Z,LEGACY:X.Y") && !admits("?"));
  }

  @Test
  @DisplayName("two timestamps of two types reach an entry as one type, behind a cast")
  void mixedOperandsReachAnEntryAsOneType() {
    List<DataType> ntz = NANOS.get("ntz_ns");
    List<DataType> ltz = NANOS.get("ltz_ns");
    // Each line: the type of c, the type of c2, and the one type Spark brings both to.
    List<List<DataType>> pairs = List.of(
        List.of(ntz.get(0), ntz.get(2), ntz.get(2)),
        List.of(ltz.get(1), ltz.get(0), ltz.get(1)),
        List.of(ntz.get(2), ltz.get(2), ltz.get(2)),
        List.of(DataTypes.TimestampNTZType, ntz.get(1), ntz.get(1)),
        List.of(DataTypes.TimestampType, ntz.get(0), ltz.get(0)));
    var wrong = new ArrayList<String>();
    for (List<DataType> p : pairs) {
      for (String call : MIXED_CALLS) {
        for (boolean ansi : new boolean[] {false, true}) {
          VarkaChecked got = ask(call, p.get(0), p.get(1), true, ansi);
          String now = got.condition() != null ? "rejected with " + got.condition()
              : "[" + got.operands() + "]";
          if (!now.equals("[" + p.get(2).sql() + "]")) {
            wrong.add("`" + call + "` over " + p.get(0).sql() + " and " + p.get(1).sql()
                + " with ANSI " + (ansi ? "on" : "off") + ": " + now + ", expected ["
                + p.get(2).sql() + "]");
          }
        }
      }
    }
    assertTrue(wrong.isEmpty(), "Spark no longer brings these operands to the one type:\n  "
        + String.join("\n  ", wrong));
  }
}
