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

import java.lang.foreign.{Arena, MemorySegment, ValueLayout}

import scala.util.Random

import org.apache.spark.SparkFunSuite

/**
 * [[SelectionVectorOps.compactInts]], both forms of `compactLongs` (VARKA-870), and
 * `compactFixed` at each of its widths (VARKA-915), against a
 * per-row scalar reference (VARKA-24's review):
 * end-to-end coverage through the differential suite is not enough, and the filter suite's
 * release test does not exercise compaction, since the all-selected fast path forwards. Lengths
 * straddle every lane and byte boundary the way `VarkaEmitterTestBase`'s do, so every remainder
 * runs at 4, 8 and 16 lanes alike.
 *
 * Named with the `Varka` prefix, unlike the class it tests, so the documented
 * `testOnly *Varka*` gate picks it up.
 */
class VarkaSelectionVectorOpsSuite extends SparkFunSuite with VarkaTestWatchdog {

  private val lanes = SelectionVectorOps.intLanes()

  /** An Arrow-layout bitmap (LSB of byte 0 is row 0) with `bit(i)` set for i < len. */
  private def bitmap(arena: Arena, len: Int, bit: Int => Boolean): MemorySegment = {
    val seg = arena.allocate(math.max((len + 7) / 8L, 1), 8)
    seg.fill(0.toByte)
    for (i <- 0 until len if bit(i)) {
      val off = i / 8L
      seg.set(ValueLayout.JAVA_BYTE, off,
        (seg.get(ValueLayout.JAVA_BYTE, off) | (1 << (i % 8))).toByte)
    }
    seg
  }

  private def isSet(seg: MemorySegment, i: Int): Boolean =
    (seg.get(ValueLayout.JAVA_BYTE, i / 8L) >>> (i % 8) & 1) != 0

  /** The source validity; with `staleTail` the bits past `len` in its last byte are set. */
  private def validity(
      arena: Arena, len: Int, isNull: Int => Boolean, staleTail: Boolean): MemorySegment = {
    if (staleTail) bitmap(arena, (len + 7) / 8 * 8, i => i >= len || !isNull(i))
    else bitmap(arena, len, i => !isNull(i))
  }

  /** The selection; with `staleTail` it has whole words and every bit past `len` is set. */
  private def selectionOf(
      arena: Arena, len: Int, selected: Int => Boolean, staleTail: Boolean): MemorySegment = {
    if (staleTail) bitmap(arena, (len + 63) / 64 * 64, i => i >= len || selected(i))
    else bitmap(arena, len, selected)
  }

  /**
   * Runs the kernel over one configuration and checks every output row against the scalar
   * reference: selected rows land at the front in order, each carrying its source validity;
   * validity bits at and above `count` stay clear (the kernel zeroes before ORing - the
   * destination is pre-filled with 0xFF here to prove it); rows written into the slack past
   * `count` are anyone's, so they are not asserted on. With `staleTail` the bits past `len` are
   * set, as [[checkLongs]] says.
   */
  private def check(
      len: Int,
      selected: Int => Boolean,
      nulls: Option[Int => Boolean],
      staleTail: Boolean = false): Unit = {
    val arena = Arena.ofConfined()
    try {
      val src = arena.allocate(math.max(len, 1) * 4L, 8)
      for (i <- 0 until len) {
        src.set(ValueLayout.JAVA_INT, i * 4L, i * 7 + 3)
      }
      val srcValid = nulls.map(n => validity(arena, len, n, staleTail))
      val selection = selectionOf(arena, len, selected, staleTail)
      val count = (0 until len).count(selected)
      val dstBytes = (count + lanes) * 4L
      val dst = arena.allocate(dstBytes, 8)
      dst.fill(0x5A.toByte)
      val dstValidBytes = (count + 7) / 8L + 8
      val dstValid = arena.allocate(dstValidBytes, 8)
      dstValid.fill(0xFF.toByte)

      SelectionVectorOps.compactInts(
        src.address(), srcValid.map(_.address()).getOrElse(0L), nulls.isDefined,
        selection, len, count,
        dst.address(), dstBytes, dstValid.address(), dstValidBytes)

      var pos = 0
      for (i <- 0 until len if selected(i)) {
        val valid = nulls.forall(n => !n(i))
        assert(isSet(dstValid, pos) === valid,
          s"validity at output row $pos (input row $i), len=$len")
        if (valid) {
          assert(dst.get(ValueLayout.JAVA_INT, pos * 4L) === i * 7 + 3,
            s"value at output row $pos (input row $i), len=$len")
        }
        pos += 1
      }
      assert(pos === count)
      for (j <- count until (dstValidBytes * 8).toInt) {
        assert(!isSet(dstValid, j), s"validity bit $j at/above count=$count must be clear")
      }
    } finally {
      arena.close()
    }
  }

  // Boundary-straddling lengths for every species this can run at, plus a byte-unaligned
  // spread and one long enough to cross many validity words.
  private val lengths = Seq(0, 1, 3, 5, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65, 129, 1000)

  test("compactInts matches a scalar reference across lengths, selections and null patterns") {
    for (len <- lengths) {
      val selections: Seq[(String, Int => Boolean)] = Seq(
        ("none", _ => false),
        ("all", _ => true),
        ("alternating", i => i % 2 == 0),
        ("every third", i => i % 3 == 0),
        ("first only", i => i == 0),
        ("last only", i => i == len - 1))
      val nullPatterns: Seq[(String, Option[Int => Boolean])] = Seq(
        ("null-free", None),
        ("every third null", Some(i => i % 3 == 1)),
        ("all null", Some(_ => true)))
      for ((sName, sel) <- selections; (nName, nulls) <- nullPatterns) {
        withClue(s"len=$len selection=$sName nulls=$nName: ") {
          check(len, sel, nulls)
        }
      }
    }
  }

  test("the slack precondition and the count consistency check both throw") {
    val arena = Arena.ofConfined()
    try {
      val len = 64
      val src = arena.allocate(len * 4L, 8)
      val selection = bitmap(arena, len, _ => true)
      val dstValid = arena.allocate(16, 8)
      // Exactly count rows and no slack: the unmasked stores would run past the buffer, so
      // the entry check must refuse before any store happens.
      val tight = arena.allocate(len * 4L, 8)
      val e1 = intercept[IllegalArgumentException] {
        SelectionVectorOps.compactInts(src.address(), 0L, false, selection, len, len,
          tight.address(), len * 4L, dstValid.address(), 16L)
      }
      assert(e1.getMessage.contains("slack"), e1.getMessage)
      // A count that did not come from this bitmap: the kernel finishes and then refuses,
      // because the caller's count is what sized the destination.
      val roomy = arena.allocate((len + lanes) * 4L, 8)
      val e2 = intercept[IllegalStateException] {
        SelectionVectorOps.compactInts(src.address(), 0L, false, selection, len, len - 1,
          roomy.address(), (len + lanes) * 4L, dstValid.address(), 16L)
      }
      assert(e2.getMessage.contains("count"), e2.getMessage)
    } finally {
      arena.close()
    }
  }

  /** The two forms of `compactLongs`. Both answer on every host, and a host lowers only one. */
  private val forms = Seq(("compress", true), ("set bits", false))

  /** Row `i`'s value, whose two halves differ from each other and from every other row's. */
  private def longAt(i: Int): Long = (i + 1) * 0x9E3779B97F4A7C15L

  /**
   * [[check]] over 8-byte values, in the form `compress` names. With `staleTail` the selection
   * has whole words, as the evaluator's buffer does, and every bit past `len` is set, as an
   * earlier batch may leave it, and so are the bits past `len` in the source validity's last byte.
   * Returns the output's first `count` values and its validity bytes.
   */
  private def checkLongs(
      len: Int,
      selected: Int => Boolean,
      nulls: Option[Int => Boolean],
      compress: Boolean,
      staleTail: Boolean): (Seq[Long], Seq[Byte]) = {
    val arena = Arena.ofConfined()
    try {
      val src = arena.allocate(math.max(len, 1) * 8L, 8)
      for (i <- 0 until len) {
        src.set(ValueLayout.JAVA_LONG, i * 8L, longAt(i))
      }
      val srcValid = nulls.map(n => validity(arena, len, n, staleTail))
      val selection = selectionOf(arena, len, selected, staleTail)
      val rows = (0 until len).filter(selected)
      val count = rows.size
      val dstBytes = (count + SelectionVectorOps.longLanes()) * 8L
      val dst = arena.allocate(dstBytes, 8)
      dst.fill(0x5A.toByte)
      val dstValidBytes = (count + 7) / 8L + 8
      val dstValid = arena.allocate(dstValidBytes, 8)
      dstValid.fill(0xFF.toByte)

      SelectionVectorOps.compactLongs(
        src.address(), srcValid.map(_.address()).getOrElse(0L), nulls.isDefined,
        selection, len, count,
        dst.address(), dstBytes, dstValid.address(), dstValidBytes, compress)

      val values = (0 until count).map(pos => dst.get(ValueLayout.JAVA_LONG, pos * 8L))
      val validBytes = (0L until dstValidBytes).map(b => dstValid.get(ValueLayout.JAVA_BYTE, b))
      rows.zipWithIndex.foreach { case (i, pos) =>
        val valid = nulls.forall(n => !n(i))
        assert(isSet(dstValid, pos) === valid, s"validity at output row $pos (input row $i)")
        if (valid) {
          assert(values(pos) === longAt(i), s"value at output row $pos (input row $i)")
        }
      }
      for (j <- count until (dstValidBytes * 8).toInt) {
        assert(!isSet(dstValid, j), s"validity bit $j at/above count=$count must be clear")
      }
      (values, validBytes)
    } finally {
      arena.close()
    }
  }

  test("both forms of compactLongs match a scalar reference and each other") {
    // Every length to past two words, so every remainder of a lane group and of a word runs, and
    // a selection that is not whole words puts the later words at every bit offset of the output.
    val random = new Random(870)
    val picks = Array.fill(1000)(random.nextBoolean())
    val holes = Array.fill(1000)(random.nextInt(10) == 0)
    val nullPatterns: Seq[(String, Option[Int => Boolean])] = Seq(
      ("null-free", None),
      ("every third null", Some(i => i % 3 == 1)),
      ("one in ten null", Some(i => holes(i))),
      ("all null", Some(_ => true)))
    for (len <- (0 to 130) ++ Seq(191, 192, 193, 1000)) {
      val selections: Seq[(String, Int => Boolean)] = Seq(
        ("none", _ => false),
        ("one", i => i == len / 2),
        ("last only", i => i == len - 1),
        ("all", _ => true),
        ("all but the first", i => i > 0),
        ("alternating", i => i % 2 == 0),
        ("random", i => picks(i)))
      for ((sName, sel) <- selections; (nName, nulls) <- nullPatterns;
          staleTail <- Seq(false, true)) {
        val answers = forms.map { case (form, compress) =>
          withClue(s"$form, len=$len selection=$sName nulls=$nName staleTail=$staleTail: ") {
            checkLongs(len, sel, nulls, compress, staleTail)
          }
        }
        assert(answers.distinct.size === 1,
          s"the forms differ: len=$len selection=$sName nulls=$nName staleTail=$staleTail")
      }
    }
  }

  /** Byte `b` of row `i`'s value, different from its neighbours in the value and in the column. */
  private def byteAt(i: Int, b: Int): Byte = ((longAt(i) >>> (b % 8 * 8)) + b).toByte

  /**
   * [[checkLongs]] for values of `width` bytes, 0 for one bit. The destination has no byte past
   * the `count` rows, as the kernel asks for none.
   */
  private def checkFixed(
      width: Int,
      len: Int,
      selected: Int => Boolean,
      nulls: Option[Int => Boolean],
      staleTail: Boolean): Unit = {
    val arena = Arena.ofConfined()
    try {
      val bits = width == SelectionVectorOps.BIT_WIDTH
      def bitAt(i: Int): Boolean = byteAt(i, 3) % 2 == 0
      val src = if (bits) {
        bitmap(arena, (len + 7) / 8 * 8, i => i >= len || bitAt(i))
      } else {
        arena.allocate(math.max(len, 1).toLong * width, 8)
      }
      for (i <- 0 until len; b <- 0 until width) {
        src.set(ValueLayout.JAVA_BYTE, i.toLong * width + b, byteAt(i, b))
      }
      val srcValid = nulls.map(n => validity(arena, len, n, staleTail))
      val selection = selectionOf(arena, len, selected, staleTail)
      val rows = (0 until len).filter(selected)
      val count = rows.size
      val dstBytes = if (bits) (count + 7) / 8L else count.toLong * width
      val dst = arena.allocate(math.max(dstBytes, 1), 8)
      dst.fill(0x5A.toByte)
      val dstValidBytes = (count + 7) / 8L
      val dstValid = arena.allocate(math.max(dstValidBytes, 1), 8)
      dstValid.fill(0xFF.toByte)

      SelectionVectorOps.compactFixed(
        width, src.address(), srcValid.map(_.address()).getOrElse(0L), nulls.isDefined,
        selection, len, count,
        dst.address(), dstBytes, dstValid.address(), dstValidBytes)

      rows.zipWithIndex.foreach { case (i, pos) =>
        val valid = nulls.forall(n => !n(i))
        assert(isSet(dstValid, pos) === valid, s"validity at output row $pos (input row $i)")
        if (valid && bits) {
          assert(isSet(dst, pos) === bitAt(i), s"value at output row $pos (input row $i)")
        } else if (valid) {
          for (b <- 0 until width) {
            assert(dst.get(ValueLayout.JAVA_BYTE, pos.toLong * width + b) === byteAt(i, b),
              s"byte $b at output row $pos (input row $i)")
          }
        }
      }
      for (j <- count until (dstValidBytes * 8).toInt) {
        assert(!isSet(dstValid, j), s"validity bit $j at/above count=$count must be clear")
      }
    } finally {
      arena.close()
    }
  }

  test("compactFixed matches a scalar reference for a bit and for 1, 2 and 16 bytes") {
    val random = new Random(915)
    val picks = Array.fill(1000)(random.nextBoolean())
    val holes = Array.fill(1000)(random.nextInt(10) == 0)
    val selections: Seq[(String, Int => Boolean)] = Seq(
      ("none", _ => false),
      ("first only", i => i == 0),
      ("all", _ => true),
      ("all but the first", i => i > 0),
      ("random", i => picks(i)),
      ("only nulls", i => holes(i)),
      ("nulls dropped", i => picks(i) && !holes(i)))
    val nullPatterns: Seq[(String, Option[Int => Boolean])] = Seq(
      ("null-free", None), ("one in ten null", Some(i => holes(i))), ("all null", Some(_ => true)))
    for (width <- Seq(SelectionVectorOps.BIT_WIDTH, 1, 2, 16);
        len <- (0 to 20) ++ Seq(63, 64, 65, 127, 128, 129, 193, 1000);
        (sName, sel) <- selections; (nName, nulls) <- nullPatterns;
        staleTail <- Seq(false, true)) {
      withClue(s"width=$width len=$len selection=$sName nulls=$nName staleTail=$staleTail: ") {
        checkFixed(width, len, sel, nulls, staleTail)
      }
    }
  }

  test("compactFixed refuses another width, a count of other rows and a buffer too short") {
    val arena = Arena.ofConfined()
    try {
      val len = 64
      val src = arena.allocate(len * 16L, 8)
      val dst = arena.allocate(len * 16L, 8)
      val dstValid = arena.allocate(16, 8)
      val selection = bitmap(arena, len, _ => true)
      def copy(width: Int, count: Int, dstBytes: Long): Unit = SelectionVectorOps.compactFixed(
        width, src.address(), 0L, false, selection, len, count, dst.address(), dstBytes,
        dstValid.address(), 16L)
      for (width <- Seq(3, 4, 8, 12)) {
        assert(!SelectionVectorOps.copiesFixed(width))
        intercept[IllegalArgumentException](copy(width, len, len * 16L))
      }
      for (width <- Seq(SelectionVectorOps.BIT_WIDTH, 1, 2, 16)) {
        withClue(s"width=$width: ") {
          assert(SelectionVectorOps.copiesFixed(width))
          val bytes = if (width == SelectionVectorOps.BIT_WIDTH) len / 8L else len.toLong * width
          copy(width, len, bytes)
          intercept[IllegalStateException](copy(width, len - 1, bytes))
          intercept[IndexOutOfBoundsException](copy(width, len, bytes - 1))
        }
      }
    } finally {
      arena.close()
    }
  }

  test("a null row is kept or dropped word by word, in both widths and both forms") {
    // The validity is packed 64 rows at a time, and a word whose kept rows are all live takes a
    // shorter way than one that keeps a null. So: words that drop every null they hold, as a
    // comparison's filter does; words that keep some; and the two in turn, at every offset of the
    // output that a random selection gives.
    val random = new Random(8702)
    val picks = Array.fill(1000)(random.nextBoolean())
    val holes = Array.fill(1000)(random.nextInt(10) == 0)
    val dropped: Int => Boolean = i => picks(i) && !holes(i)
    val mixed: Int => Boolean = i => picks(i) && (i / 64 % 2 == 1 || !holes(i))
    for (len <- (0 to 130) ++ Seq(191, 192, 193, 1000);
        (sName, sel) <- Seq[(String, Int => Boolean)](
          "nulls dropped" -> dropped, "nulls kept" -> (i => picks(i)), "in turn" -> mixed,
          "only nulls" -> (i => holes(i)), "all" -> (_ => true));
        staleTail <- Seq(false, true)) {
      withClue(s"len=$len selection=$sName staleTail=$staleTail: ") {
        check(len, sel, Some(i => holes(i)), staleTail)
        for ((_, compress) <- forms) {
          checkLongs(len, sel, Some(i => holes(i)), compress, staleTail)
        }
      }
    }
  }

  test("the slack precondition and the count check throw in both forms of compactLongs") {
    val arena = Arena.ofConfined()
    try {
      val len = 64
      val src = arena.allocate(len * 8L, 8)
      val selection = bitmap(arena, len, _ => true)
      val dstValid = arena.allocate(16, 8)
      val roomyBytes = (len + SelectionVectorOps.longLanes()) * 8L
      val roomy = arena.allocate(roomyBytes, 8)
      for ((form, compress) <- forms) {
        withClue(s"$form: ") {
          val e1 = intercept[IllegalArgumentException] {
            SelectionVectorOps.compactLongs(src.address(), 0L, false, selection, len, len,
              roomy.address(), roomyBytes - 1, dstValid.address(), 16L, compress)
          }
          assert(e1.getMessage.contains("slack"), e1.getMessage)
          val e2 = intercept[IllegalStateException] {
            SelectionVectorOps.compactLongs(src.address(), 0L, false, selection, len, len - 1,
              roomy.address(), roomyBytes, dstValid.address(), 16L, compress)
          }
          assert(e2.getMessage.contains("count"), e2.getMessage)
        }
      }
    } finally {
      arena.close()
    }
  }

  test("compactLongs compresses only where the mask and the compress are both lowered") {
    def on(arch: String, features: String, lanes: Int, failure: String = null): Boolean =
      SelectionVectorOps.compressesLongs(
        new VarkaHostIsa.Reading(arch, features, failure, lanes * 64), lanes)
    assert(on("amd64", "avx, avx2, bmi1, bmi2", 4))
    assert(on("amd64", "avx, avx2, bmi2, avx512f", 8))
    assert(on("amd64", "", 4, failure = "not read"))
    // x86 lowers no mask of two lanes, AVX-512 or not, nor one from a word without BMI2.
    assert(!on("amd64", "avx, avx2, bmi2, avx512f", 2))
    assert(!on("amd64", "avx, avx2, bmi1", 4))
    // The Neoverse N2, an SVE core without svebitperm, NEON alone, and a list not read.
    assert(on("aarch64", "fp, asimd, sve, svebitperm, sve2", 2))
    assert(!on("aarch64", "fp, asimd, sve", 4))
    assert(!on("aarch64", "fp, asimd", 2))
    assert(!on("aarch64", "", 2, failure = "not read"))
    assert(!on("riscv64", "", 4))
  }
}
