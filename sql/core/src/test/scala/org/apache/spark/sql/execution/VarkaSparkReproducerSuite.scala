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

package org.apache.spark.sql.execution

import java.nio.file.Files

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.execution.VarkaSparkFuzz._

/**
 * Replays every reproducer in `sql/varka/fuzz/spark/` (VARKA-262): a file marked
 * `status: regression` must agree between Varka off and on, and one marked
 * `status: known <row>` must still disagree, so that the list cannot outlive its bugs.
 */
class VarkaSparkReproducerSuite extends VarkaSparkDifferential {

  private lazy val files: Seq[java.nio.file.Path] = {
    val dir = getWorkspaceFilePath("sql", "varka", "fuzz", "spark")
    if (!Files.isDirectory(dir)) Seq.empty
    else Files.list(dir).iterator().asScala.filter(_.toString.endsWith(".sql")).toSeq.sorted
  }

  /**
   * Why the reproducer is not what its status says, or None when it is. A check that raises is
   * compared again under the arm the reproducer was found under, which its note names when it is
   * not the default (`VarkaErrorRerun.ofNote`), whatever `-Dvarka.sparkfuzz.errorRerun` says:
   * the per-row arm's one-row batches can show a kind the default does not.
   */
  private def verdict(r: Reproducer): Option[String] = withSessionZone(r.zone) {
    // The options it was found under, and over them the pin a run of it would take, decided
    // under those options, unless they set `checkIntOverflow` themselves.
    val setsCheck = r.options.exists(_.split(',').exists(_.trim.startsWith("checkIntOverflow=")))
    def check(): Option[String] =
      disagreement(r.fixture, r.select, r.where, r.ansi, partitions = true, r.pivot,
        r.force.toSeq, rerun = VarkaErrorRerun.ofNote(r.note))
    def underOptions[T](body: => T): T = withEmitOptions(r.options) {
      val pin = if (setsCheck) None else pinnedOptions(r.fixture, r.select, r.where, r.ansi)
      withEmitOptions(pin)(body)
    }
    val now = underOptions(check())
    if (r.status == "regression") {
      now.map(kind => s"a regression disagrees again: $kind")
    } else if (!r.status.startsWith("known ")) {
      Some(s"status is 'regression' or 'known <row>': ${r.status}")
    } else if (!now.contains(r.kind)) {
      Some(s"a known disagreement is now ${now.getOrElse("agreement")}, not ${r.kind}: " +
        "delete the file or mark it a regression")
    } else {
      // A stored label must not outlive the class it names, as the status must not outlive its
      // bug (VARKA-545): a file written before labels has none and is not checked.
      r.label.flatMap { stored =>
        val label = underOptions(labelOf(check _, r.kind))
        if (label.name == stored) None
        else Some(s"a known disagreement's label moved from $stored to ${label.name}")
      }
    }
  }

  test("every saved reproducer is a regression that now agrees or a known one that still differs") {
    files.foreach { file =>
      val r = parse(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8))
      assert(verdict(r).isEmpty, s"$file: ${verdict(r).getOrElse("")}")
    }
  }

  private val agreeing = Reproducer("regression", "a query that always agrees", ansi = false,
    "values differ", "d AS c0", None,
    fixtureSql(Seq(Seq.fill(2)("DATE'2024-01-31'") ++ Seq("3") ++ Seq.fill(15)("NULL"))))

  test("a regression that agrees passes, and a known one that now agrees is stale") {
    assert(verdict(agreeing).isEmpty)
    val stale = verdict(agreeing.copy(status = "known VARKA-0"))
    assert(stale.exists(_.contains("is now agreement")), stale)
    assert(verdict(agreeing.copy(status = "wishful")).exists(_.contains("status is")))
  }

  test("a known reproducer whose label moved fails") {
    // A row-side raise the expected-errors list does not allow: both engines raise it, so the
    // case still disagrees, and its label reads Spark's two engines, which agree, as unrepeated.
    val data = Seq.fill(2)("DATE'2024-01-31'") ++ Seq("5") ++ Seq.fill(15)("NULL")
    val fixture = fixtureSql(Seq(data))
    val select = "element_at(array(1, 2), i) AS c0"
    def check(): Option[String] =
      disagreement(fixture, select, None, ansi = true, partitions = false)
    val found = check().getOrElse(fail("the constructed case does not disagree"))
    val r = Reproducer("known VARKA-0", "a constructed case", ansi = true, found, select, None,
      fixture, label = Some("spark-codegen"))
    val moved = verdict(r)
    assert(moved.exists(_.contains("label moved from spark-codegen to unrepeated")), moved)
    assert(verdict(r.copy(label = Some("unrepeated"))).isEmpty)
  }
}
