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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.FALSE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.add;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.all;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.any;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.eq;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.ite;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.le;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lshr;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.mul;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.of;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.signExtend;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs.Program;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Var;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTermReference.Answer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTermReference.Cell;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Shape;

/**
 * Any batch a kernel can be given, as unknowns, and what its caller sees to (VARKA-684 part 4):
 * the {@code requires} of section 2 of {@code sql/varka/plans/m9/VARKA-684-PARTS.md}. Every proof
 * of the kernel takes {@link #contract} as given, so a fact added here weakens them all.
 *
 * <p>Two parts of the contract are not terms. That an output overlaps no buffer of data is why a
 * proof may hold each buffer's content apart. And that a null count agrees with its bitmap is how
 * {@link #cell} reads a row: a bitmap is looked at only for a column with some nulls.
 */
final class VarkaKernelBatch {

  /** The kernel's arrays, in the order {@link VarkaFusedKernel#run} takes them. */
  enum Array { DATA, VALID, NULLS, OUT, OUT_VALID, INTS, LONGS }

  /** The memory one entry of an array of addresses names. */
  record Buffer(Array array, int index) {
    boolean isBitmap() {
      return array == Array.VALID || array == Array.OUT_VALID;
    }

    boolean isOutput() {
      return array == Array.OUT || array == Array.OUT_VALID;
    }

    /** The buffer's name in a proof file: {@code data0}, {@code outvalid0}. */
    String named() {
      return array.name().toLowerCase(Locale.ROOT).replace("_", "") + index;
    }

    VarkaTerm address() {
      return new Var(named() + ".at", 64);
    }
  }

  static final String PREPARE =
      "VarkaVectorSupport.prepareOutputValidity(long[], long[], int[], String, int)";

  final Kernel kernel;
  final Shape shape;
  /** The batch's rows, and the same in 64 bits. */
  final VarkaTerm rows = new Var("n", 32);
  final VarkaTerm longRows = signExtend(rows, 64);
  final List<VarkaTerm> nulls;

  VarkaKernelBatch(Kernel kernel) {
    this.kernel = kernel;
    this.shape = kernel.shape();
    this.nulls = unknowns("nulls", kernel.columns(), 32);
  }

  static List<VarkaTerm> unknowns(String name, int count, int width) {
    return IntStream.range(0, count)
        .<VarkaTerm>mapToObj(k -> new Var(name + "." + k, width)).toList();
  }

  /** The buffers an array names, one a column or one an output. */
  List<Buffer> buffers(Array array) {
    int count = switch (array) {
      case DATA, VALID -> kernel.columns();
      case OUT, OUT_VALID -> kernel.outputs().size();
      case NULLS, INTS, LONGS -> 0;
    };
    return IntStream.range(0, count).mapToObj(k -> new Buffer(array, k)).toList();
  }

  /**
   * What an array of literals holds, the longs with the batch's arguments after them. The two
   * arrays are apart, each at its own width: a kernel that reads the wrong one reads values its
   * trees know nothing of.
   */
  List<VarkaTerm> literals(Array array) {
    return switch (array) {
      case INTS -> unknowns("ints", kernel.literals(), 32);
      case LONGS -> unknowns("longs", kernel.longs(), 64);
      default -> throw new IllegalArgumentException(array + " holds no literals");
    };
  }

  /** The bytes a buffer holds. A column with no null, or nothing else, has no bitmap. */
  VarkaTerm capacity(Buffer b) {
    if (!b.isBitmap()) {
      return mul(longRows, of(64, shape.laneBits() / 8));
    }
    VarkaTerm bytes = lshr(add(longRows, of(64, 7)), of(64, 3));
    if (b.isOutput()) {
      return bytes;
    }
    VarkaTerm count = nulls.get(b.index());
    return ite(any(eq(count, of(32, 0)), eq(count, rows)), of(64, 0), bytes);
  }

  /**
   * What the caller of a kernel sees to. The rows leave room for one group and for the kernel's
   * {@code n + 7}, both ints. The bitmaps' places are for {@code prepareOutputValidity}, which
   * writes one output before it reads the columns of the next.
   */
  List<VarkaTerm> contract() {
    var out = new ArrayList<VarkaTerm>();
    out.add(le(of(32, 0), rows));
    out.add(le(rows, of(32, Integer.MAX_VALUE - Math.max(7, shape.lanes()))));
    nulls.forEach(c -> out.add(all(le(of(32, 0), c), le(c, rows))));
    var bitmaps = new ArrayList<>(buffers(Array.OUT_VALID));
    bitmaps.addAll(buffers(Array.VALID));
    for (Buffer b : bitmaps) {
      out.add(all(le(of(64, 0), b.address()), le(b.address(), of(64, 1L << 62))));
    }
    for (Buffer output : buffers(Array.OUT_VALID)) {
      for (Buffer b : bitmaps.subList(output.index() + 1, bitmaps.size())) {
        out.add(any(eq(capacity(b), of(64, 0)),
            le(add(output.address(), capacity(output)), b.address()),
            le(add(b.address(), capacity(b)), output.address())));
      }
    }
    out.addAll(changesRise());
    return out;
  }

  /**
   * The changes in a zone node's arguments rise, the steps to spare last. {@link
   * VarkaZoneData#toLocalArgs} writes them so. A kernel whose steps are blends needs it: each blend
   * puts in the sum of all differences so far, which is right only if a row that has reached a
   * change has reached every one before it.
   */
  List<VarkaTerm> changesRise() {
    var out = new ArrayList<VarkaTerm>();
    for (Program p : kernel.programs()) {
      List<VarkaTerm> changes = VarkaTermReference.changes(p.node(), literals(Array.LONGS),
          kernel.programs());
      for (int k = 1; k < changes.size(); k++) {
        out.add(le(changes.get(k - 1), changes.get(k)));
      }
    }
    return out;
  }

  /** A column's row, from the row's bit in the bitmap and the value stored. */
  Cell cell(int column, VarkaTerm bit, VarkaTerm value) {
    VarkaTerm count = nulls.get(column);
    return new Cell(ite(eq(count, of(32, 0)), TRUE, ite(eq(count, rows), FALSE, bit)), value);
  }

  /** What an output's tree means on a row, from each column's bit and stored value. */
  Answer answer(int output, List<VarkaTerm> bits, List<VarkaTerm> values) {
    return VarkaTermReference.of(kernel.outputs().get(output), cells(bits, values), literals(),
        kernel.programs());
  }

  /** The cases to prove an output's value on a row by, each with the end of its claim's name. */
  Map<String, VarkaTerm> cases(int output, List<VarkaTerm> bits, List<VarkaTerm> values) {
    return VarkaTermReference.cases(kernel.outputs().get(output), cells(bits, values), literals(),
        kernel.programs());
  }

  private List<Cell> cells(List<VarkaTerm> bits, List<VarkaTerm> values) {
    return IntStream.range(0, kernel.columns())
        .mapToObj(c -> cell(c, bits.get(c), values.get(c))).toList();
  }

  /** The literals the trees read, those of the lanes' own width. */
  private List<VarkaTerm> literals() {
    return literals(shape.laneBits() == 64 ? Array.LONGS : Array.INTS);
  }

  /**
   * The operands of {@code prepareOutputValidity}'s rule for one row, from the row's bit in each
   * output's bitmap before the call and in each column's.
   */
  List<List<VarkaTerm>> preparing(String plan, List<VarkaTerm> old, List<VarkaTerm> read,
      VarkaTerm row) {
    List<Buffer> written = buffers(Array.OUT_VALID);
    List<Buffer> columns = buffers(Array.VALID);
    return List.of(old, read, nulls, text(plan), List.of(rows), List.of(row),
        written.stream().map(Buffer::address).toList(),
        written.stream().map(this::capacity).toList(),
        columns.stream().map(Buffer::address).toList(),
        columns.stream().map(this::capacity).toList());
  }

  /** A string as a rule reads it: its characters. */
  static List<VarkaTerm> text(String text) {
    return text.chars().mapToObj(c -> of(16, c)).toList();
  }
}
