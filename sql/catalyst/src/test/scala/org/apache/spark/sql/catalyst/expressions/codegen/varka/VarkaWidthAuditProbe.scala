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

import java.io.File
import java.lang.foreign.{Arena, ValueLayout}
import java.lang.management.ManagementFactory

import scala.jdk.CollectionConverters._

import jdk.incubator.vector.IntVector

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaWidthAuditShapes.{
  Declined, Entry, Shape}

/**
 * The child process behind [[VarkaWidthAuditSuite]] (VARKA-153). Launched in a forked JVM under
 * `-Xbatch` and a `PrintIntrinsics` directive scoped to the emitted classes, it emits every
 * audited shape, runs each one hot enough for C2 to compile both its bodies, and prints a
 * marker before and after. What HotSpot prints in between - the `** not supported: ...` lines
 * C2 writes when it refuses to lower a Vector API call and leaves the Java fallback in place -
 * is the answer the parent reads.
 *
 * `-Xbatch` is what makes the markers mean something: compilation then happens on the thread
 * that triggered it, inside the calls between the two markers, rather than on a background
 * compiler thread whose output would land under whichever shape happened to be running. The
 * shape's class name carries its index, so the directive matches nothing else and a refusal
 * inside a shared Vector API method compiled on its own is not mistaken for one of ours.
 *
 * Both bodies are compiled on purpose: the dense body is what a null-free batch runs, the
 * masked body is what a batch with nulls runs, and they load and store differently. So is the
 * epilogue, in a second phase: every lane count divides [[rows]], so the first phase's batches
 * never reach it, and the second phase's [[raggedRows]] divides by none, so every batch does.
 * Its refusals print after [[EPILOGUE_PHASE]], which C2 reaches by recompiling the methods whose
 * remainder branch the first phase left cold (VARKA-550). A forced probe may run that phase
 * alone, `-Dvarka.audit.phases=ragged`: a batch no lane count divides reaches the loop body and
 * the epilogue together. That batch's lines are not always the two batches' union, since C2 can
 * print a call site's refusal only when it compiles the loop body on the aligned first batch
 * (VARKA-732); the census records which phases ran, and two censuses compare only at equal state.
 */
object VarkaWidthAuditProbe {

  val PREFERRED_BITS_PREFIX = "VARKA_AUDIT_PREFERRED_BITS="
  /** The host's `UseAVX` as `VarkaEmitOptions.HOST_USE_AVX` reads it, -1 where there is no flag. */
  val USE_AVX_PREFIX = "VARKA_AUDIT_USE_AVX="
  /** `VarkaHostIsa.conversionsFallBack()` in the probe's JVM: whether L2D and D2L fall back. */
  val CONVERSIONS_FALL_BACK_PREFIX = "VARKA_AUDIT_CONVERSIONS_FALL_BACK="
  /** HotSpot's feature list as `VarkaHostIsa` read it, for the log; empty where unread. */
  val FEATURES_PREFIX = "VARKA_AUDIT_FEATURES="
  /**
   * Why `VarkaHostIsa` could not read the list in the probe's JVM; empty where it read it.
   * Folded onto one line by [[oneLine]] and closed with [[FEATURES_FAILURE_END]], since the
   * line is shared with C2's output and a parser reads `** ` at a line's start as a refusal.
   */
  val FEATURES_FAILURE_PREFIX = "VARKA_AUDIT_FEATURES_FAILURE="
  val FEATURES_FAILURE_END = " VARKA_AUDIT_FAILURE_END"
  /** How [[featuresFailureIn]]'s answer for a garbled failure line starts. */
  val FEATURES_FAILURE_UNKNOWN = "failure text unknown: "
  val SHAPE_BEGIN_PREFIX = "VARKA_AUDIT_SHAPE_BEGIN "
  val SHAPE_END_PREFIX = "VARKA_AUDIT_SHAPE_END "
  val SHAPE_NAME_END = " VARKA_AUDIT_NAME_END"
  /** A shape this width has no lowering for, with the compiler's reason (VARKA-329). */
  val DECLINED_PREFIX = "VARKA_AUDIT_DECLINED "
  val DONE = "VARKA_AUDIT_DONE"
  /**
   * Printed inside a shape's markers between its two phases: what C2 refuses after it is in the
   * code a batch of [[raggedRows]] reaches and a batch of [[rows]] does not, the epilogue's.
   */
  val EPILOGUE_PHASE = "VARKA_AUDIT_EPILOGUE_PHASE"
  /** The JVM's uptime once every audited shape is built, in ms: its start plus the shape build. */
  val SETUP_MS_PREFIX = "VARKA_AUDIT_SETUP_MS="
  /**
   * One shape's five times in ms, inside the shape's markers: emit, the first phase, its
   * compiling, the second phase and its compiling. The end mark keeps a compile record glued
   * after the line out of the numbers (`VarkaProbeOutput`).
   */
  val TIMES_PREFIX = "VARKA_AUDIT_TIMES "
  val TIMES_END = " VARKA_AUDIT_TIMES_END"
  /** The shard this probe runs as `k/n`, printed so the parent checks it ran what it asked for. */
  val SHARD_PREFIX = "VARKA_AUDIT_SHARD="

  /** The prefix every emitted class is named with; the `PrintIntrinsics` directive matches it. */
  val CLASS_PREFIX = "org.apache.spark.sql.varka.execution.VarkaAudit"

  /** The first phase's batch length, which every lane count from 2 to 64 divides. */
  private val rows = 256
  /** The second phase's, which no lane count from 2 to 64 divides: every batch has a remainder. */
  private[varka] val raggedRows = 255
  private val calls = 20000

  /**
   * `<coverage.json> [substring]`: the second argument keeps only the shapes whose name
   * contains it, for running one shape by hand under extra flags (`-XX:+PrintInlining` says
   * which inlined method a refusal came from; the suite's scoped directive does not).
   */
  def main(args: Array[String]): Unit = {
    require(args.length == 1 || args.length == 2,
      "usage: VarkaWidthAuditProbe <path to coverage.json> [name substring]")
    // scalastyle:off println
    println(PREFERRED_BITS_PREFIX + IntVector.SPECIES_PREFERRED.vectorBitSize())
    println(USE_AVX_PREFIX + VarkaEmitOptions.HOST_USE_AVX)
    println(CONVERSIONS_FALL_BACK_PREFIX + VarkaHostIsa.conversionsFallBack())
    println(FEATURES_PREFIX + VarkaHostIsa.features())
    println(featuresFailureLine(VarkaHostIsa.host().failure()))
    val (shard, shards) = parseShard(sys.props.getOrElse("varka.audit.shard", "0/1"))
    println(SHARD_PREFIX + s"$shard/$shards")
    val entries: Seq[Entry] = VarkaWidthAuditShapes.all(new File(args(0)))
      .filter(s => args.length == 1 || s.name.contains(args(1)))
    // The JVM's start plus the build of every audited shape, before the first one runs: the
    // setup a shard JVM pays whatever shapes it then runs (VARKA-695).
    println(SETUP_MS_PREFIX + ManagementFactory.getRuntimeMXBean.getUptime)
    System.out.flush()
    val loader = new VarkaGeneratedClassLoader(getClass.getClassLoader)
    try {
      entries.zipWithIndex.filter { case (_, index) => inShard(index, shard, shards) }
        .foreach { case (entry, k) =>
        // The name holds spaces, so it is closed with a mark the reader stops at: a compiler
        // thread's record can run into the line (`VarkaProbeOutput`).
        println(SHAPE_BEGIN_PREFIX + entry.name + SHAPE_NAME_END)
        System.out.flush()
        entry match {
          case shape: Shape => runHot(shape, k, loader)
          // The compiler refused the row at this width, so there is no kernel to emit or run;
          // the reason is the width's answer and the parent pins it beside the refusals.
          case Declined(_, reason) =>
            println(DECLINED_PREFIX + reason)
            System.out.flush()
        }
        println(SHAPE_END_PREFIX + entry.name)
        System.out.flush()
      }
    } finally {
      loader.release()
    }
    println(DONE)
    // scalastyle:on println
  }

  /**
   * `text` read as a shard `k/n`, `k` counted from zero: (k, n) for `1 <= n <= 8` and
   * `0 <= k < n`, and an `IllegalArgumentException` quoting `text` otherwise.
   */
  private[varka] def parseShard(text: String): (Int, Int) = {
    val parts = text.split("/", -1)
    val parsed =
      if (parts.length == 2) {
        for {
          k <- parts(0).trim.toIntOption
          n <- parts(1).trim.toIntOption
          if 1 <= n && n <= 8 && 0 <= k && k < n
        } yield (k, n)
      } else {
        None
      }
    parsed.getOrElse(throw new IllegalArgumentException(
      s"'$text' is not a shard of the form k/n with 1 <= n <= 8 and 0 <= k < n"))
  }

  /** Whether the shape at `index` (its index after the name filter) runs in shard `k` of `n`. */
  private[varka] def inShard(index: Int, k: Int, n: Int): Boolean = index % n == k

  /**
   * The line `main` prints for the feature read: `failure` (null where the list was read, so
   * nothing stands between the marks) folded by [[oneLine]] and closed with the end mark.
   */
  private[varka] def featuresFailureLine(failure: String): String =
    FEATURES_FAILURE_PREFIX + oneLine(Option(failure).getOrElse("")) + FEATURES_FAILURE_END

  /**
   * The feature read `line` reports, as the parent reads it: None where the line carries no
   * [[FEATURES_FAILURE_PREFIX]], `Some(None)` where nothing stands between the marks (the list
   * was read), `Some(Some(text))` for the failure text between them. A line with the prefix and
   * no end mark was garbled by another writer, so whatever follows the prefix may be a glued
   * record rather than the failure: the answer is then a text saying the failure is unknown,
   * which no failure kind matches, never the rest of the line.
   */
  private[varka] def featuresFailureIn(line: String): Option[Option[String]] =
    VarkaProbeOutput.after(line, FEATURES_FAILURE_PREFIX).map { rest =>
      val at = rest.indexOf(FEATURES_FAILURE_END)
      if (at < 0) {
        Some(FEATURES_FAILURE_UNKNOWN + "the probe's line had the start mark but no end mark: " +
          line.trim)
      } else {
        Some(rest.substring(0, at).trim).filter(_.nonEmpty)
      }
    }

  /**
   * `line` read as a times line: the five numbers between [[TIMES_PREFIX]] and [[TIMES_END]], or
   * None for a line without the marks or with anything but five whole numbers between them.
   */
  private[varka] def timesIn(line: String): Option[Seq[Long]] =
    if (!line.contains(TIMES_END)) {
      None
    } else {
      VarkaProbeOutput.between(line, TIMES_PREFIX, TIMES_END).flatMap { text =>
        val numbers = text.split("\\s+").filter(_.nonEmpty).map(_.toLongOption)
        if (numbers.length == 5 && numbers.forall(_.isDefined)) Some(numbers.map(_.get).toSeq)
        else None
      }
    }

  /**
   * `text` with its backslashes, line breaks and other control characters written as escapes,
   * so a multi-line exception message prints as one line the parent can read back whole.
   */
  private[varka] def oneLine(text: String): String = {
    val out = new StringBuilder
    text.foreach {
      case '\\' => out ++= "\\\\"
      case '\n' => out ++= "\\n"
      case '\r' => out ++= "\\r"
      case '\t' => out ++= "\\t"
      case c if Character.isISOControl(c) =>
        out += '\\'
        out ++= f"u${c.toInt}%04x"
      case c => out += c
    }
    out.toString
  }

  /** The inputs `roots` read as a decimal column, whose buffer is sixteen bytes a row. */
  private def decimalInputs(roots: Seq[VarkaVectorIR]): Set[Int] = {
    val seen = new java.util.IdentityHashMap[VarkaVectorIR, Unit]()
    def walk(n: VarkaVectorIR): Set[Int] = if (seen.containsKey(n)) Set.empty else {
      seen.put(n, ())
      val own = n match {
        case c: VarkaLeafNodes.DecimalColumn => Set(c.ordinal)
        case c: VarkaLeafNodes.DecimalWord => Set(c.ordinal)
        case c: VarkaLeafNodes.DecimalPair => Set(c.ordinal)
        case _ => Set.empty[Int]
      }
      own ++ VarkaVectorIR.childrenOf(n).flatMap(walk)
    }
    roots.flatMap(walk).toSet
  }

  /** The JVM's cumulative compilation time in ms, or -1 where the JVM has none to report. */
  private def compileTimeMs: Long = {
    val mx = ManagementFactory.getCompilationMXBean
    if (mx == null || !mx.isCompilationTimeMonitoringSupported) -1L else mx.getTotalCompilationTime
  }

  /** `to` minus `from` in ms, or -1 where the JVM does not report compilation time. */
  private def compileElapsed(from: Long, to: Long): Long = if (from < 0) -1L else to - from

  /** Nanoseconds as whole milliseconds, truncated. */
  private def ms(nanos: Long): Long = nanos / 1000000L

  /**
   * Whether this probe runs its ragged phase alone: `-Dvarka.audit.phases=ragged`, which the
   * suite sets on a forced probe's command line; absent, or `both`, runs both phases. A batch no
   * lane count divides reaches the loop body and the epilogue together, but its refusals are not
   * always the two phases' union: a call site C2 visits only when it compiles the loop body on the
   * aligned first batch prints nowhere here (VARKA-732).
   */
  private def onlyRaggedPhase: Boolean = sys.props.get("varka.audit.phases") match {
    case None | Some("both") => false
    case Some("ragged") => true
    case Some(other) => throw new IllegalArgumentException(
      s"-Dvarka.audit.phases=$other is neither both nor ragged")
  }

  private def runHot(shape: Shape, k: Int, loader: VarkaGeneratedClassLoader): Unit = {
    val w0 = System.nanoTime()
    val className = CLASS_PREFIX + k
    // A shape a width has no lowering for is a `Declined` entry, decided by the compiler before
    // this probe runs; one that reaches the emitter and still declines is a budget the forced
    // width was not meant to test, and fails the audit rather than being pinned as its answer.
    val bytes = VarkaLoopEmitter.emit(className, shape.roots.asJava, shape.numInputs,
      shape.numLiterals, null, null, shape.options)
    loader.defineGeneratedClass(className, bytes)
    val kernel = loader.loadClass(className).getConstructor().newInstance()
      .asInstanceOf[VarkaFusedKernel]
    val arena = Arena.ofConfined()
    try {
      // Eight-byte rows and the long table at every 64-bit lane, DOUBLE's included.
      val wide = shape.lane.bits() == java.lang.Long.SIZE
      val stride = if (wide) 8L else 4L
      // Small non-negative values: inside every guard, far from every overflow, so the
      // checked shapes compute rather than decline and both bodies run to the end.
      // A decimal column (VARKA-347) is Arrow's sixteen-byte slot a row, the low word and its
      // sign; its small values are inside every precision, so its slot check passes.
      val decimals = decimalInputs(shape.roots)
      val inputs = (0 until shape.numInputs).map { c =>
        if (decimals.contains(c)) {
          val seg = arena.allocate(rows * 16L, 64)
          for (r <- 0 until rows) {
            seg.set(ValueLayout.JAVA_LONG, r * 16L, r * 3L + c + 1)
            seg.set(ValueLayout.JAVA_LONG, r * 16L + 8L, 0L)
          }
          seg
        } else {
          val seg = arena.allocate(rows * stride, 64)
          for (r <- 0 until rows) {
            if (wide) seg.set(ValueLayout.JAVA_LONG, r * 8L, (r * 3L + c + 1) * 1000000L)
            else seg.set(ValueLayout.JAVA_INT, r * 4L, r * 3 + c + 1)
          }
          seg
        }
      }
      val validity = arena.allocate((rows + 7) / 8L, 8)
      validity.fill(0xFF.toByte)
      for (r <- 0 until rows if r % 7 == 3) {
        val off = r / 8L
        validity.set(ValueLayout.JAVA_BYTE, off,
          (validity.get(ValueLayout.JAVA_BYTE, off) & ~(1 << (r % 8))).toByte)
      }
      // A decimal output's store writes Arrow's sixteen-byte slot a row (VARKA-157).
      val outs = shape.roots.map {
        case _: VarkaDecimalNodes.WidenDecimal | _: VarkaDecimalNodes.InterleaveDecimal =>
          arena.allocate(rows * 16L, 64)
        case _ => arena.allocate(rows * stride, 64)
      }
      val outValidity = shape.roots.map(_ => arena.allocate((rows + 7) / 8L, 8))
      val dstData = shape.roots.zip(outs).map { case (root, o) =>
        if (root.isInstanceOf[Cond]) 0L else o.address()
      }.toArray
      val dstValidity = outValidity.map(_.address()).toArray
      val srcData = inputs.map(_.address()).toArray
      // Both tables at the long lane: a kernel that converts between lanes (VARKA-28) reads its
      // int literals from the int table beside the long one.
      val intLits = Array.fill(shape.numLiterals)(7)
      // A time zone node reads the arguments of a batch after them, all 0 here: no offset, and
      // changes of none, which run the instructions that any do.
      val longLits = VarkaBatchArgs.argsLength(
        Array.fill(if (wide) shape.numLiterals else 0)(7L), shape.numLiterals,
        VarkaBatchArgs.layout(shape.roots.asJava, shape.numLiterals, shape.options))
      // A batch of `length` rows reads the first `length` bits of the same bitmap, so its null
      // count is of those rows: the ragged batch leaves out row 255, which is a null.
      def call(masked: Boolean, length: Int, nulls: Int): Int = {
        val srcValidity = Array.fill(shape.numInputs)(if (masked) validity.address() else 0L)
        val nullCounts = Array.fill(shape.numInputs)(if (masked) nulls else 0)
        if (wide) {
          kernel.run(srcData, srcValidity, nullCounts, dstData, dstValidity, intLits, longLits,
            length)
        } else {
          kernel.run(srcData, srcValidity, nullCounts, dstData, dstValidity, intLits, length)
        }
      }
      var sink = 0
      def phase(length: Int): Unit = {
        val nulls = (0 until length).count(_ % 7 == 3)
        var n = 0
        while (n < calls) {
          sink += call(masked = false, length, nulls)
          sink += call(masked = true, length, nulls)
          n += 1
        }
      }
      val w1 = System.nanoTime()
      val c1 = compileTimeMs
      val raggedOnly = onlyRaggedPhase
      val (w2, c2) =
        if (raggedOnly) {
          (w1, c1)
        } else {
          phase(rows)
          (System.nanoTime(), compileTimeMs)
        }
      if (!raggedOnly) {
        // scalastyle:off println
        println(EPILOGUE_PHASE)
        // scalastyle:on println
        System.out.flush()
      }
      phase(raggedRows)
      val w3 = System.nanoTime()
      val c3 = compileTimeMs
      // scalastyle:off println
      println(s"$TIMES_PREFIX${ms(w1 - w0)} ${ms(w2 - w1)} ${compileElapsed(c1, c2)} " +
        s"${ms(w3 - w2)} ${compileElapsed(c2, c3)}$TIMES_END")
      // scalastyle:on println
      System.out.flush()
      // Keeps the calls' results live; a status of 42 does not exist.
      if (sink == 42) throw new IllegalStateException("unreachable: status 42")
    } finally {
      arena.close()
    }
  }
}
