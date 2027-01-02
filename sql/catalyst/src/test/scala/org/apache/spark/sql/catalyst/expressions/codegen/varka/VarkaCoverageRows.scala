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

package org.apache.spark.sql.catalyst.expressions.codegen.varka

import java.nio.file.{Files, Path}

import org.json4s.{DefaultFormats, JObject, JString}
import org.json4s.jackson.JsonMethods.parse

import org.apache.spark.sql.catalyst.expressions.{Attribute, AttributeReference, Expression}
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser

/**
 * The coverage table (`sql/varka/coverage.json`) as the suites that compose its rows read it:
 * its columns as attributes, and each row's executable SQL with whether it is a predicate. One
 * reader, so the composition fuzzer and the grouping bound draw from the same table.
 */
object VarkaCoverageRows {

  case class Row(executable: String, predicate: Boolean)

  private val booleanColumn = "\\bb2?\\b".r

  /**
   * Whether an executable row reads one of the table's BOOLEAN columns, `b` or `b2`. The
   * composition fuzzer (`VarkaCoverageCompositionFuzzSuite`) leaves these rows out: a boolean
   * input is a bitmap its batches and oracles do not build (drawing them there is VARKA-352's
   * step 2c).
   */
  def readsBoolean(executable: String): Boolean = booleanColumn.findFirstIn(executable).isDefined

  private val narrowColumn = "\\b(y1|y2|s1|s2)\\b".r

  /**
   * Whether an executable row reads one of the table's narrow columns, `y1` and `y2` (TINYINT) or
   * `s1` and `s2` (SMALLINT, VARKA-329). The composition fuzzer leaves these rows out for
   * {@link #readsBoolean}'s reason and one more: a narrow column is one or two bytes a row, which
   * its batches and oracles do not build; the Spark-level fuzzer draws them (VARKA-352). The
   * raw test: the narrow filter in {@link #compositionFilters} is this and no decimal column, so
   * a caller after a row's owner asks the filters.
   */
  def readsNarrow(executable: String): Boolean = narrowColumn.findFirstIn(executable).isDefined

  private val decimalColumn =
    ("\\b(d9|d9b|d18|d18b|d9s4|d16s9|d8|d19|d20|d38|d38b|d3810|d19s8|d19s8b|d3810b|"
      + "d38s10|d38s10b|d20s10|d20s10b|d38s38|d38s38b|d30s2|d38s9)\\b").r

  /**
   * Whether an executable row reads one of the table's DECIMAL columns, `d9`, `d9b`, `d18`,
   * `d18b`, `d9s4`, `d16s9` (VARKA-347, VARKA-348), `d8` (VARKA-349), the 128-bit pair's
   * `d19`, `d38`, `d38b` and `d3810` (VARKA-359), `d20` (VARKA-362b2), `d19s8`, `d19s8b`
   * and `d3810b` (VARKA-363a3), `d38s10`, `d38s10b`, `d20s10`, `d20s10b`, `d38s38` and
   * `d38s38b` (VARKA-363b2), `d30s2` (VARKA-363c1) or `d38s9` (VARKA-363c2). The composition
   * fuzzer leaves these rows out for {@link #readsNarrow}'s reason: a decimal column is Arrow's
   * sixteen-byte slot a row, which its batches and oracles do not build; the Spark-level fuzzer
   * draws them (VARKA-352).
   */
  def readsDecimal(executable: String): Boolean = decimalColumn.findFirstIn(executable).isDefined

  private val nanosValue =
    "\\b([nz][789]b?|t9|timestamp_nanos)\\b|\\bTIMESTAMP_[NL]TZ\\([789]\\)".r

  /**
   * Whether an executable row reads or makes a nanosecond timestamp (VARKA-699). The composition
   * fuzzer leaves these rows out for {@link #readsNarrow}'s reason: a value is the two children of
   * an Arrow struct, which its batches and oracles do not build; the Spark-level fuzzer draws them.
   */
  def readsNanos(executable: String): Boolean = nanosValue.findFirstIn(executable).isDefined

  // The second form makes a TIMESTAMP of six fields of 2021, from columns of no zone.
  private val zoned =
    "\\b(ltzy|ntzy|dy)\\b|\\b(try_)?make_timestamp(_ltz)?\\(2021\\b".r

  /**
   * Whether an executable row reads one of the columns `ltzy`, `ntzy` and `dy`, which are there for
   * the rows that convert by the session time zone alone (VARKA-657, VARKA-690), or makes a
   * TIMESTAMP of 2021 from six fields, which does too (VARKA-670), or is of the
   * nanosecond timestamps ({@link #readsNanos}), whose columns lie in the same year.
   */
  def readsZoned(executable: String): Boolean =
    zoned.findFirstIn(executable).isDefined || readsNanos(executable)

  private val timeCast = "\\bCAST\\(t2? AS TIMESTAMP\\)".r

  /**
   * Whether an executable row converts by the session time zone: it reads a column of those rows,
   * or it casts a `TIME` to `TIMESTAMP`, which the optimizer rewrites to `make_timestamp` of the
   * current date in that zone (VARKA-670). The composition fuzzer leaves them out: the offsets of a
   * zone are arguments that a caller works out for each batch, and its harness passes a kernel its
   * literals alone. The Spark-level fuzzer, which runs whole queries, draws them.
   */
  def convertsByZone(executable: String): Boolean =
    readsZoned(executable) || timeCast.findFirstIn(executable).isDefined

  /**
   * A filter the composition fuzzer's kernel tests and forced-decline check apply to the coverage
   * rows (its random projections and conjunctions draw the rows it leaves out): `name` says what
   * a row it leaves out reads, `owedBy` the plan row whose work draws such rows (`None` when no
   * row owes it, which the fuzzer's accounting test fails on), and `reads` whether an executable
   * row is left out.
   */
  case class Filter(name: String, owedBy: Option[String], reads: String => Boolean)

  /**
   * The composition fuzzer's filters, in the order a row left out is counted against them. A row
   * is owned by exactly one filter (no row yet reads BOOLEAN beside another type). A row that
   * reads a narrow column beside a decimal one (an integral branch of a wide choice,
   * VARKA-359c) is the decimal filter's: the narrow filter names the rows that read a narrow
   * column and no decimal one. A row of the nanosecond timestamps is that filter's, whether or not
   * it reads a narrow column or converts by the session time zone.
   */
  val compositionFilters: Seq[Filter] = Seq(
    Filter("BOOLEAN", Some("VARKA-352"), readsBoolean),
    Filter("TINYINT or SMALLINT", Some("VARKA-352"),
      e => readsNarrow(e) && !readsDecimal(e) && !readsNanos(e)),
    Filter("DECIMAL", Some("VARKA-352"), readsDecimal),
    Filter("a nanosecond timestamp", Some("VARKA-699"), readsNanos),
    Filter("a TIMESTAMP in the session time zone", Some("VARKA-684"),
      e => convertsByZone(e) && !readsNanos(e)))

  case class Table(columns: Seq[Attribute], projections: Seq[Row], predicates: Seq[Row])

  /**
   * The table's columns, in the file's order, which is the order `VarkaCoverageSuite` declares
   * them in and so the kernels' input ordinals: the object's fields are walked as written,
   * whatever a `Map` would do with them.
   */
  def columns(path: Path): Seq[Attribute] =
    parse(new String(Files.readAllBytes(path), "UTF-8")) \ "columns" match {
      case JObject(fields) => fields.map {
        case (name, JString(t)) => AttributeReference(name, CatalystSqlParser.parseDataType(t))()
        case (name, other) => throw new IllegalArgumentException(
          s"column $name of $path has no SQL type: $other")
      }
      case other => throw new IllegalArgumentException(s"$path has no columns object: $other")
    }

  /** The table at `path`, the committed file the coverage suite keeps. */
  def read(path: Path): Table = {
    implicit val formats: DefaultFormats.type = DefaultFormats
    val json = parse(new String(Files.readAllBytes(path), "UTF-8"))
    val cols = columns(path)
    val rows = (json \ "expressions").children.map { row =>
      val executable = (row \ "executable") match {
        case JString(s) if s.nonEmpty => s
        case _ => (row \ "sql").extract[String]
      }
      Row(executable, (row \ "form").extract[String] == "predicate")
    }
    val (predicates, projections) = rows.partition(_.predicate)
    require(projections.size > 40 && predicates.size > 10, s"${rows.size} rows read from $path")
    Table(cols, projections, predicates)
  }

  /** `sql` bound against the table's columns and analysed, as the planner would hand it on. */
  def resolve(sql: String, columns: Seq[Attribute]): Expression =
    VarkaSqlResolve.resolve(CatalystSqlParser.parseExpression(sql), columns)
}
