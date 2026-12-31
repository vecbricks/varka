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

import scala.util.control.NonFatal

import org.apache.spark.SparkThrowable
import org.apache.spark.sql.catalyst.analysis.{SimpleAnalyzer, UnresolvedAttribute}
import org.apache.spark.sql.catalyst.expressions.{Alias, Attribute, AttributeReference,
  BindReferences, Cast, Expression, In, InSet, Literal, NamedExpression, RuntimeReplaceable}
import org.apache.spark.sql.catalyst.optimizer.{ComputeCurrentTime, ConstantFolding, OptimizeIn,
  RewriteWithExpression, UnwrapCastInBinaryComparison}
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser
import org.apache.spark.sql.catalyst.plans.logical.{Filter, LocalRelation, LogicalPlan, Project}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{AnyTimestampNanoType, DataType, DoubleType, FloatType,
  StringType, TimestampNTZType, TimestampType}

/**
 * One resolver for the SQL-to-expression tools in this package (`VarkaEmitDump`,
 * `VarkaWordCensus`), shared so that the tools cannot resolve differently.
 *
 * Binding attributes by name and looking functions up in the registry is enough for a function
 * call and not enough for an operator: `d + ym` parses to `Add(date, yearmonthinterval)` and
 * only becomes `DateAddYMInterval` when the analyzer's type coercion rewrites it, so without
 * that pass the compiler sees an `Add` over two types it has no arm for and declines - and a
 * tool reports "declined" for an expression `Surface` times as fused, or silently drops every
 * date/interval shape from its corpus.
 */
object VarkaSqlResolve {

  /** The session time zone an expression is resolved in where the caller's conf names none. */
  private val defaultZone = "America/Los_Angeles"

  /**
   * Runs `body` under `defaultZone` unless the current conf names a session time zone. A
   * zone-aware expression keeps the zone it is resolved in, and that zone decides the tree it
   * compiles to. Without a setting it is the JVM's: a ScalaTest suite makes that
   * America/Los_Angeles, and a JUnit suite or a tool leaves the machine's, so one row of SQL would
   * be one tree here and another there.
   */
  private def inZone[T](body: => T): T = {
    val key = SQLConf.SESSION_LOCAL_TIMEZONE.key
    if (SQLConf.get.contains(key)) {
      body
    } else {
      val conf = SQLConf.get.clone()
      conf.setConfString(key, defaultZone)
      SQLConf.withExistingConf(conf)(body)
    }
  }

  /**
   * A column the tools declare, for the Java tools: `AttributeReference`'s expression id and
   * qualifier sit in a second parameter list whose defaults Java cannot reach.
   */
  def column(name: String, dataType: DataType): AttributeReference =
    AttributeReference(name, dataType)()

  /** `text` parsed by Catalyst's parser and resolved against `columns`, as [[resolve]] does. */
  def parse(text: String, columns: Seq[Attribute]): Expression =
    inZone(resolve(CatalystSqlParser.parseExpression(text), columns))

  /** [[parse]] as [[resolveAsWritten]] resolves: before the current-time rewrite. */
  def parseAsWritten(text: String, columns: Seq[Attribute]): Expression =
    inZone(resolveAsWritten(CatalystSqlParser.parseExpression(text), columns))

  /**
   * Spark's own answer to whether a query may hold `text` over `columns`: the type of its
   * result, or the condition (the error class) of the error Spark raises for it. The analyzer
   * runs as [[resolveAsWritten]] runs it, and then the check every analyzed plan passes
   * (`CheckAnalysis.checkAnalysis`: each expression's `checkInputDataTypes` and the checks of
   * whole operators, the nanosecond subtraction's among them), which no other method of this
   * object runs. An error that carries no condition is no answer, and is thrown as it is.
   */
  def check(text: String, columns: Seq[Attribute]): VarkaChecked = inZone {
    try {
      val byName = columns.map(a => a.name -> a).toMap
      val bound = CatalystSqlParser.parseExpression(text).transformUp {
        case UnresolvedAttribute(Seq(name)) if byName.contains(name) => byName(name)
      }
      val analyzed =
        SimpleAnalyzer.execute(Project(Seq(Alias(bound, "a")()), LocalRelation(columns)))
      SimpleAnalyzer.checkAnalysis(analyzed)
      VarkaChecked(analyzed.output.head.dataType, null, operandTypes(analyzed))
    } catch {
      case NonFatal(e) if conditionOf(e) != null => VarkaChecked(null, conditionOf(e), "")
    }
  }

  private def conditionOf(e: Throwable): String = e match {
    case s: SparkThrowable => s.getCondition
    case _ => null
  }

  /**
   * The timestamp types at which the nodes of `plan` that have two or more timestamp operands
   * read them, as SQL names joined by commas: one name where the analyzer brought the operands of
   * every such node to one type, and the empty string where no node has two.
   */
  private def operandTypes(plan: LogicalPlan): String =
    plan.flatMap(_.expressions).flatMap(_.collect {
      case e if e.children.count(c => isTimestamp(c.dataType)) > 1 =>
        e.children.map(_.dataType).filter(isTimestamp).map(_.sql)
    }).flatten.distinct.mkString(",")

  private def isTimestamp(t: DataType): Boolean = t match {
    case TimestampType | TimestampNTZType | _: AnyTimestampNanoType => true
    case _ => false
  }

  /** `e` as a projection entry named `name`, for the Java tools, as [[column]] is. */
  def named(e: Expression, name: String): NamedExpression = Alias(e, name)()

  /**
   * `e` with its attributes bound to their ordinals in `columns`, as the compiler binds an entry,
   * for the Java tools: the implicit `AttributeSeq` the binding takes is not nameable from Java.
   */
  def bind(e: Expression, columns: Seq[Attribute]): Expression =
    BindReferences.bindReference(e, columns)

  /**
   * `e` with each `RuntimeReplaceable` swapped for its replacement, as the optimizer's
   * `ReplaceExpressions` does, so that Spark's interpreted `eval` can answer it over a row for
   * the Java tests: a `RuntimeReplaceable`'s `eval` answers only a constant, asserting it is
   * given no row, so `nvl`, `nullif` and every other one fails over a row.
   */
  def replaced(e: Expression): Expression = {
    val next = e.transformDown { case r: RuntimeReplaceable => r.replacement }
    if (next.fastEquals(e)) e else replaced(next)
  }

  /**
   * The filter condition `e` after the optimizer rules that rewrite an `IN`, in their batch's
   * order: the literals folded, a cast over the value unwrapped where every literal fits the
   * value's own type (`UnwrapCastInBinaryComparison`), and a list longer than
   * `spark.sql.optimizer.inSetConversionThreshold` turned into an `InSet` (`OptimizeIn`).
   */
  def optimizeIn(e: Expression, columns: Seq[Attribute]): Expression = {
    val rules = Seq(ConstantFolding, UnwrapCastInBinaryComparison, ConstantFolding, OptimizeIn)
    rules.foldLeft[LogicalPlan](Filter(e, LocalRelation(columns)))((p, r) => r(p)) match {
      case Filter(c, _) => c
      case other => throw new IllegalStateException(s"not a filter: $other")
    }
  }

  /**
   * `e` as the optimizer hands a coverage row to the compiler when the table records it as an
   * `InSet` (`claimsInSet`): `OptimizeIn`'s rewrite, hand-applied, each element folded with `eval`
   * first, as `ConstantFolding` folds the cast coercion puts over a decimal literal of another
   * type. The cast-unwrapping rule that runs before `OptimizeIn` in production is not applied, so
   * a row whose column and literals differ only by a widening cast resolves here to the cast form;
   * no such row is in the table, and one would need this helper to run that rule first. A row that
   * claims an `InSet` and is not an `In` of foldable elements throws, since the rewrite is all
   * that stands between it and the compiler's `In` arm; any other row is returned as it is.
   */
  def inSetAsClaimed(e: Expression, claimsInSet: Boolean): Expression = e match {
    case In(value, list) if claimsInSet && list.forall(_.foldable) =>
      InSet(value, list.map(_.eval()).toSet)
    case other if claimsInSet =>
      throw new IllegalArgumentException("a row the table records as an InSet resolved to " +
        s"${other.getClass.getSimpleName} rather than an In of foldable elements: the " +
        "executable spelling and the catalyst field disagree")
    case other => other
  }

  /**
   * Bind `e` against `columns` and run the analyzer over the result, so operators get the type
   * coercion they need.
   *
   * Throws rather than casting when the analyzer rewrites the projection into something else -
   * `ExtractGenerator` replaces an aliased `explode` with the generator's output attributes,
   * `ExtractWindowExpressions` lifts a window function out - because those are not expressions
   * this emitter can take, and a caller that reports declines should report them rather than
   * die of a `ClassCastException`.
   *
   * A string literal cast to `DOUBLE` or `FLOAT` is folded to its value, as Spark's optimizer
   * folds it before Varka sees a plan: it is how SQL writes NaN and the infinities, which have
   * no literal of their own, and the compiler declines a floating cast. A cast of a `NULL`
   * literal is folded to the typed null for the same reason: `if(c, x, NULL)` arrives at Varka
   * as `If(c, x, Literal(null, t))`. And a cast to its child's own type is its child, as the
   * optimizer's `SimplifyCasts` makes it: the analyzer writes one over the datetime arithmetic
   * it rewrites (`ntz + dt` arrives as `Cast(TimestampAddInterval(ntz, dt), TIMESTAMP_NTZ)`), and
   * no plan Varka sees still holds it.
   *
   * A `With`, which `nullif` and `between` resolve to, is rewritten by the optimizer's own
   * `RewriteWithExpression`, as a session's optimizer rewrites it before Varka sees a plan: over
   * a column the common expression is inlined (`nullif(i, 3)` is `If(i = 3, NULL, i)`), and
   * over a computed one it moves to a projection of its own below, a plan of two projections,
   * so there the `With` is kept as the analyzer left it (`VARKA-333.md` 2.1).
   *
   * And the current date and time are the query's, as the optimizer's `ComputeCurrentTime` makes
   * them: `CAST(t AS TIMESTAMP_NTZ)` reaches Varka as `make_timestamp_ntz` of today's date
   * literal and `t` (VARKA-340). [[resolveAsWritten]] leaves them as written.
   */
  def resolve(e: Expression, columns: Seq[Attribute]): Expression =
    inZone(ComputeCurrentTime.applyForExpression(resolveAsWritten(e, columns)))

  /** [[resolve]] without the current-time rewrite: the casts a query writes, before it. */
  def resolveAsWritten(e: Expression, columns: Seq[Attribute]): Expression = inZone {
    val byName = columns.map(a => a.name -> a).toMap
    val bound = e.transformUp {
      case UnresolvedAttribute(Seq(name)) =>
        byName.getOrElse(name, throw new IllegalArgumentException(
          s"unknown column $name; declare it with --columns"))
    }
    // Functions are left to the analyzer, whose registry is the builtin one: a lookup before it
    // runs would hand `hour(t + dt)` its argument still uncoerced, and the builder-backed
    // functions assert that their arguments are resolved.
    val analyzed =
      SimpleAnalyzer.execute(Project(Seq(Alias(bound, "a")()), LocalRelation(columns)))
    // Only a rewrite that stays one projection is taken: one that moves a common expression
    // into a projection below leaves the `With` in place, which the compiler declines, and a
    // domain that resolves through this method still resolves.
    val rewritten = RewriteWithExpression(analyzed) match {
      case p @ Project(Seq(_: Alias), _: LocalRelation) => p
      case _ => analyzed
    }
    rewritten match {
      case Project(Seq(a: Alias), _) => a.child.transformUp {
        case c @ Cast(Literal(_, StringType), DoubleType | FloatType, _, _) =>
          Literal.create(c.eval(), c.dataType)
        case Cast(Literal(null, _), t, _, _) => Literal(null, t)
        case Cast(child, dataType, _, _) if child.dataType == dataType => child
      }
      case other =>
        throw new IllegalArgumentException(
          s"the analyzer rewrote this into ${other.nodeName}; the emitter takes projections of "
            + "one expression, so this shape has no IR to dump")
    }
  }
}

/**
 * [[VarkaSqlResolve.check]]'s answer: the type of the result where Spark takes the call, with
 * the timestamp types its two-timestamp nodes read (`operands`), or the condition it rejects the
 * call with. One of `dataType` and `condition` is null.
 */
final case class VarkaChecked(dataType: DataType, condition: String, operands: String)
