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

import java.util.List;

/**
 * The operators the operator census asks about, one entry per cell of its table. It names the
 * loop that exercises an operator and the {@code VectorSupport} function that must appear among
 * C2's inlining decisions for the answer to be read at all, and it touches no vector class, so
 * the suite that forks the probe can read it without defining a species in its own JVM.
 *
 * @param name the cell's name: the lane type, a dot and the operator
 * @param family the group of operators the table lists it under
 * @param loop the probe's loop, or two loops joined by {@code +} for the two-species cases, in the
 *     order they are first made hot
 * @param operator the {@code VectorOperators} constant the loop applies; for a cell that applies
 *     none, the cell's own label, which nothing reads
 * @param anchor the {@code VectorSupport} function whose inlining decision the verdict needs
 * @param rows the plan rows whose designs use the operator
 * @param minBits the smallest preferred species, in bits, the loop is meaningful at
 * @param maxBits the largest preferred species, in bits, the loop is meaningful at
 */
public record VarkaOperatorCensusCatalog(String name, String family, String loop, String operator,
    String anchor, String rows, int minBits, int maxBits) {

  /** The entry whose name is {@code name}. */
  public static VarkaOperatorCensusCatalog named(String name) {
    return ENTRIES.stream().filter(e -> e.name().equals(name)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no census entry named " + name));
  }


  private static final String LANEWISE = "byte and short lanewise";
  private static final String INT_LANEWISE = "int lanewise";
  private static final String LONG_LANEWISE = "long lanewise";
  private static final String WIDENING = "byte and short widening, narrowing";
  private static final String CONVERSIONS = "conversions";
  private static final String LANE_WIDTH = "lane width";
  private static final String FLOAT_COMPARES = "floating compares";
  private static final String FMA = "fused multiply-add";
  private static final String FLOAT_ARITH = "floating arithmetic";
  private static final String DIVISION = "division";
  private static final String MATH = "math";
  private static final String UNSIGNED = "unsigned long compares";
  private static final String DEINTERLEAVE = "the de-interleave";
  private static final String INTERLEAVE = "the interleave";
  private static final String MASKS = "masks";
  private static final String TWO_SPECIES = "two species";
  private static final String PLANTED = "planted";

  private static VarkaOperatorCensusCatalog of(String lane, String operator, String family,
      String loop, String anchor, String rows) {
    return wide(lane, operator, family, loop, anchor, rows, 0);
  }

  private static VarkaOperatorCensusCatalog wide(String lane, String operator, String family,
      String loop, String anchor, String rows, int minBits) {
    return between(lane, operator, family, loop, anchor, rows, minBits, Integer.MAX_VALUE);
  }

  private static VarkaOperatorCensusCatalog between(String lane, String operator, String family,
      String loop, String anchor, String rows, int minBits, int maxBits) {
    return new VarkaOperatorCensusCatalog(lane + "." + operator, family, loop, operator, anchor,
        rows, minBits, maxBits);
  }

  /** Every entry, in the order the table lists them. */
  public static final List<VarkaOperatorCensusCatalog> ENTRIES = List.of(
      of("byte", "ADD", LANEWISE, "bin.byte", "binaryOp", "329, 330"),
      of("byte", "SUB", LANEWISE, "bin.byte", "binaryOp", "329, 330"),
      of("byte", "MUL", LANEWISE, "bin.byte", "binaryOp", "329, 330"),
      of("byte", "SADD", LANEWISE, "bin.byte", "binaryOp", "329, 330"),
      of("byte", "SSUB", LANEWISE, "bin.byte", "binaryOp", "329, 330"),
      of("byte", "EQ", LANEWISE, "cmp.byte", "compare", "329, 330"),
      of("byte", "LT", LANEWISE, "cmp.byte", "compare", "329, 330"),
      of("byte", "LE", LANEWISE, "cmp.byte", "compare", "329, 330"),
      of("byte", "LSHL", LANEWISE, "shift.byte", "broadcastInt", "329, 330"),
      of("byte", "LSHR", LANEWISE, "shift.byte", "broadcastInt", "329, 330"),
      of("byte", "ASHR", LANEWISE, "shift.byte", "broadcastInt", "329, 330"),
      of("short", "ADD", LANEWISE, "bin.short", "binaryOp", "329, 330"),
      of("short", "SUB", LANEWISE, "bin.short", "binaryOp", "329, 330"),
      of("short", "MUL", LANEWISE, "bin.short", "binaryOp", "329, 330"),
      of("short", "SADD", LANEWISE, "bin.short", "binaryOp", "329, 330"),
      of("short", "SSUB", LANEWISE, "bin.short", "binaryOp", "329, 330"),
      of("short", "EQ", LANEWISE, "cmp.short", "compare", "329, 330"),
      of("short", "LT", LANEWISE, "cmp.short", "compare", "329, 330"),
      of("short", "LE", LANEWISE, "cmp.short", "compare", "329, 330"),
      of("short", "LSHL", LANEWISE, "shift.short", "broadcastInt", "329, 330"),
      of("short", "LSHR", LANEWISE, "shift.short", "broadcastInt", "329, 330"),
      of("short", "ASHR", LANEWISE, "shift.short", "broadcastInt", "329, 330"),
      of("long", "MUL", LONG_LANEWISE, "bin.long", "binaryOp", "28, 39"),
      of("byte", "AND", LANEWISE, "bin.byte", "binaryOp", "329, 330, 335"),
      of("byte", "OR", LANEWISE, "bin.byte", "binaryOp", "329, 330, 335"),
      of("byte", "XOR", LANEWISE, "bin.byte", "binaryOp", "329, 330, 335"),
      of("byte", "MIN", LANEWISE, "bin.byte", "binaryOp", "329, 330, 335"),
      of("byte", "MAX", LANEWISE, "bin.byte", "binaryOp", "329, 330, 335"),
      of("byte", "NEG", LANEWISE, "un.byte", "unaryOp", "329, 330"),
      of("byte", "ABS", LANEWISE, "un.byte", "unaryOp", "329, 330"),
      of("byte", "GT", LANEWISE, "cmp.byte", "compare", "329, 330"),
      of("byte", "BLEND", LANEWISE, "blend.byte", "blend", "329, 330"),
      of("short", "AND", LANEWISE, "bin.short", "binaryOp", "329, 330, 335"),
      of("short", "OR", LANEWISE, "bin.short", "binaryOp", "329, 330, 335"),
      of("short", "XOR", LANEWISE, "bin.short", "binaryOp", "329, 330, 335"),
      of("short", "MIN", LANEWISE, "bin.short", "binaryOp", "329, 330, 335"),
      of("short", "MAX", LANEWISE, "bin.short", "binaryOp", "329, 330, 335"),
      of("short", "NEG", LANEWISE, "un.short", "unaryOp", "329, 330"),
      of("short", "ABS", LANEWISE, "un.short", "unaryOp", "329, 330"),
      of("short", "GT", LANEWISE, "cmp.short", "compare", "329, 330"),
      of("short", "BLEND", LANEWISE, "blend.short", "blend", "329, 330"),
      of("byte", "B2I", WIDENING, "conv.B2I", "convert", "329, 330"),
      of("short", "S2I", WIDENING, "conv.S2I", "convert", "329, 330"),
      of("byte", "B2S", WIDENING, "conv.B2S", "convert", "329, 330"),
      of("int", "I2B", WIDENING, "conv.I2B", "convert", "329, 330"),
      of("int", "I2S", WIDENING, "conv.I2S", "convert", "329, 330"),
      of("long", "L2D", CONVERSIONS, "conv.L2D", "convert", "30, 343, 344"),
      of("double", "D2L", CONVERSIONS, "conv.D2L", "convert", "30, 343, 344"),
      of("float", "F2D", CONVERSIONS, "conv.F2D", "convert", "30, 343, 344"),
      of("double", "D2F", CONVERSIONS, "conv.D2F", "convert", "30, 343, 344"),
      of("int", "I2D", CONVERSIONS, "conv.I2D", "convert", "30, 343, 344"),
      of("long", "L2F", CONVERSIONS, "conv.L2F", "convert", "30, 343, 344"),
      of("int", "I2L", LANE_WIDTH, "conv.I2L", "convert", "28"),
      of("long", "L2I", LANE_WIDTH, "conv.L2I", "convert", "28"),
      of("int", "I2F", CONVERSIONS, "conv.I2F", "convert", "343, 344"),
      of("float", "F2I", CONVERSIONS, "conv.F2I", "convert", "343, 344"),
      of("double", "D2I", CONVERSIONS, "conv.D2I", "convert", "343, 344"),
      // The conversions between a double species and the float species of its lane count, half
      // its width: the float reciprocal of the BIGINT division (VARKA-30 2.2 item 3) in a kernel
      // of two lane counts (VARKA-343 2.2). Named apart from D2F and F2D, which change the count.
      new VarkaOperatorCensusCatalog("double.D2F_count", CONVERSIONS, "conv.D2F.count", "D2F",
          "convert", "30, 343", 0, Integer.MAX_VALUE),
      new VarkaOperatorCensusCatalog("float.F2D_count", CONVERSIONS, "conv.F2D.count", "F2D",
          "convert", "30, 343", 0, Integer.MAX_VALUE),
      wide("int", "B2I_load", WIDENING, "load.b2i", "convert", "329, 330", 256),
      between("int", "B2I_load64", WIDENING, "load.b2i64", "convert", "329, 330", 0, 256),
      of("int", "B2I_load128", WIDENING, "load.b2i128", "convert", "329, 330"),
      of("int", "S2I_load", WIDENING, "load.s2i", "convert", "329, 330"),
      // The narrow store of a kernel driven at four int lanes: a byte has no 32-bit species, so
      // each group's I2B goes to an eight-lane vector, stored under its four lanes' mask, or two
      // groups OR-ed into one and stored whole (VARKA-603).
      between("int", "I2B_store64_masked", WIDENING, "store.i2b64.masked", "storeMasked",
          "329, 479, 603", 0, 128),
      between("int", "I2B_store64_combined", WIDENING, "store.i2b64.combined", "store",
          "329, 479, 603", 128, 128),
      of("float", "EQ", FLOAT_COMPARES, "cmp.float", "compare", "341"),
      of("float", "LT", FLOAT_COMPARES, "cmp.float", "compare", "341"),
      of("float", "LE", FLOAT_COMPARES, "cmp.float", "compare", "341"),
      of("float", "IS_NAN", FLOAT_COMPARES, "test.float", "compare", "341"),
      // The floating arithmetic's six operators a lane (VARKA-342 2.5, item 0.7).
      of("float", "ADD", FLOAT_ARITH, "bin.float", "binaryOp", "342"),
      of("float", "SUB", FLOAT_ARITH, "bin.float", "binaryOp", "342"),
      of("float", "MUL", FLOAT_ARITH, "bin.float", "binaryOp", "342"),
      of("float", "DIV", FLOAT_ARITH, "bin.float", "binaryOp", "342"),
      of("float", "NEG", FLOAT_ARITH, "un.float", "unaryOp", "342"),
      of("float", "ABS", FLOAT_ARITH, "un.float", "unaryOp", "342"),
      of("float", "FMA", FMA, "fma.float", "ternaryOp", "30, 346, 366"),
      of("double", "EQ", FLOAT_COMPARES, "cmp.double", "compare", "341"),
      of("double", "LT", FLOAT_COMPARES, "cmp.double", "compare", "341"),
      of("double", "LE", FLOAT_COMPARES, "cmp.double", "compare", "341"),
      of("double", "IS_NAN", FLOAT_COMPARES, "test.double", "compare", "341"),
      of("double", "ADD", FLOAT_ARITH, "bin.double", "binaryOp", "342"),
      of("double", "SUB", FLOAT_ARITH, "bin.double", "binaryOp", "342"),
      of("double", "MUL", FLOAT_ARITH, "bin.double", "binaryOp", "342"),
      of("double", "DIV", FLOAT_ARITH, "bin.double", "binaryOp", "342"),
      of("double", "NEG", FLOAT_ARITH, "un.double", "unaryOp", "342"),
      of("double", "ABS", FLOAT_ARITH, "un.double", "unaryOp", "342"),
      of("double", "FMA", FMA, "fma.double", "ternaryOp", "30, 346, 366"),
      // The integral divides the integral division family goes around (VARKA-30 0 items 12 and
      // 13): C2 has no vector node for them, so the Vector API's Java loop runs. The floating
      // divides of its routes are in the floating arithmetic above.
      of("int", "DIV", DIVISION, "bin.int", "binaryOp", "30"),
      of("long", "DIV", DIVISION, "div.long", "binaryOp", "30"),
      of("double", "EXP", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "LOG", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "LOG10", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "SIN", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "COS", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "TAN", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "ASIN", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "ACOS", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "ATAN", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "SINH", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "COSH", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "TANH", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "EXPM1", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "LOG1P", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "CBRT", MATH, "un.double", "libraryUnaryOp", "345, 356 to 358"),
      of("double", "SQRT", MATH, "un.double", "unaryOp", "345, 356 to 358"),
      of("double", "POW", MATH, "bin.double", "libraryBinaryOp", "345, 356 to 358"),
      of("double", "ATAN2", MATH, "bin.double", "libraryBinaryOp", "345, 356 to 358"),
      of("double", "HYPOT", MATH, "bin.double", "libraryBinaryOp", "345, 356 to 358"),
      of("long", "ULT", UNSIGNED, "cmp.long", "compare", "359, 360"),
      of("long", "UGT", UNSIGNED, "cmp.long", "compare", "359, 360"),
      of("long", "ULE", UNSIGNED, "cmp.long", "compare", "359, 360"),
      of("long", "UGE", UNSIGNED, "cmp.long", "compare", "359, 360"),
      of("long", "rearrange2", DEINTERLEAVE, "deint.rearrange2", "rearrangeOp", "347, 359"),
      of("long", "selectFrom", DEINTERLEAVE, "deint.selectFrom", "selectFromOp", "347, 359"),
      of("long", "compress", DEINTERLEAVE, "deint.compress", "compressExpandOp", "347, 359"),
      of("long", "dec_rearrange", DEINTERLEAVE, "dec.rearrange", "rearrangeOp", "347"),
      of("long", "dec_selectFrom2", DEINTERLEAVE, "dec.selectFrom2", "selectFromTwoVectorOp",
          "347"),
      of("long", "dec_compress", DEINTERLEAVE, "dec.compress", "compressExpandOp", "347"),
      of("long", "dec_check_rearrange", DEINTERLEAVE, "dec.check.rearrange", "compare", "347"),
      of("long", "dec_check_rearrange_masked", DEINTERLEAVE, "dec.check.rearrange.masked",
          "fromBitsCoerced", "347"),
      of("long", "dec_check_compress", DEINTERLEAVE, "dec.check.compress", "compressExpandOp",
          "347"),
      of("long", "dec_check_offset", DEINTERLEAVE, "dec.check.offset", "compare", "347"),
      of("long", "dec_check_offset_masked", DEINTERLEAVE, "dec.check.offset.masked",
          "fromBitsCoerced", "347"),
      of("long", "dec_tail", DEINTERLEAVE, "dec.tail", "loadMasked", "347"),
      of("int", "dec_int_splice", DEINTERLEAVE, "dec.int.splice", "convert", "347"),
      of("long", "dec_zip_segments", INTERLEAVE, "dec.zip.segments", "store", "157"),
      of("long", "dec_zip_rearrange", INTERLEAVE, "dec.zip.rearrange", "rearrangeOp", "157"),
      of("long", "dec_zip_selectFrom2", INTERLEAVE, "dec.zip.selectFrom2",
          "selectFromTwoVectorOp", "157"),
      of("long", "dec_zip_rearrange_lanewise", INTERLEAVE, "dec.zip.rearrange.lanewise",
          "rearrangeOp", "157"),
      of("long", "dec_zip_selectFrom2_lanewise", INTERLEAVE, "dec.zip.selectFrom2.lanewise",
          "selectFromTwoVectorOp", "157"),
      of("long", "dec_zip_tail", INTERLEAVE, "dec.zip.tail", "storeMasked", "157"),
      of("long", "NE", LONG_LANEWISE, "cmp.long", "compare", "347"),
      of("long", "GT", LONG_LANEWISE, "cmp.long", "compare", "347"),
      of("long", "LT", LONG_LANEWISE, "cmp.long", "compare", "347"),
      of("long", "ASHR", LONG_LANEWISE, "shift.long", "broadcastInt", "347"),
      // The logical shift a decimal division by 10^k runs first, so that the quotient by 5^k
      // that follows divides a magnitude below 2^52 (VARKA-350 2.2).
      of("long", "LSHR", LONG_LANEWISE, "shift.long", "broadcastInt", "350"),
      of("long", "NEG", LONG_LANEWISE, "un.long", "unaryOp", "348"),
      of("long", "ABS", LONG_LANEWISE, "un.long", "unaryOp", "348"),
      // The multiply by a broadcast constant, a decimal rescale's 10^k: the cell is named apart
      // from long.MUL, two columns multiplied, and applies the same operator.
      new VarkaOperatorCensusCatalog("long.MUL_broadcast", LONG_LANEWISE, "mulc.long", "MUL",
          "binaryOp", "348, 349", 0, Integer.MAX_VALUE),
      // The multiply of a 32-bit limb by a broadcast constant of 32 bits, the partial product of
      // a 64-bit magic multiply for 10^k (VARKA-350 2.2): both inputs are masked to 32 bits, the
      // shape for which C2 may pick vpmuludq; the verdict reads I for that and for AVX2's MulVL
      // emulation alike, so only this loop's assembly tells which.
      new VarkaOperatorCensusCatalog("long.MUL_masked_broadcast", LONG_LANEWISE, "mulc32.long",
          "MUL", "binaryOp", "350, 360", 0, Integer.MAX_VALUE),
      of("byte", "fromLong", MASKS, "mask.fromLong.byte", "fromBitsCoerced", "331, 375, 27"),
      of("byte", "toLong", MASKS, "mask.toLong.byte", "maskReductionCoerced", "331, 375, 27"),
      of("int", "fromLong", MASKS, "mask.fromLong.int", "fromBitsCoerced", "331, 375, 27"),
      of("int", "toLong", MASKS, "mask.toLong.int", "maskReductionCoerced", "331, 375, 27"),
      of("long", "fromLong", MASKS, "mask.fromLong.long", "fromBitsCoerced", "331, 375, 27"),
      of("long", "toLong", MASKS, "mask.toLong.long", "maskReductionCoerced", "331, 375, 27"),
      wide("byte", "narrow_then_full", TWO_SPECIES, "two.narrow+two.full", "binaryOp", "329", 128),
      wide("byte", "full_then_narrow", TWO_SPECIES, "two.full+two.narrow", "binaryOp", "329", 128),
      wide("byte", "both_in_one_loop", TWO_SPECIES, "two.mixed", "binaryOp", "329", 128),
      wide("byte", "widen_then_full", TWO_SPECIES, "load.b2i+two.full", "binaryOp", "329", 256),
      wide("byte", "full_then_widen", TWO_SPECIES, "two.full+load.b2i", "binaryOp", "329", 256),
      between("byte", "widen64_then_full", TWO_SPECIES, "load.b2i64+two.full", "binaryOp", "329",
          0, 256),
      between("byte", "full_then_widen64", TWO_SPECIES, "two.full+load.b2i64", "binaryOp", "329",
          0, 256),
      of("short", "widen_then_full", TWO_SPECIES, "load.s2i+two.fullshort", "binaryOp", "329"),
      of("short", "full_then_widen", TWO_SPECIES, "two.fullshort+load.s2i", "binaryOp", "329"),
      // The clamp of a bucket's index, then the gather that reads the bucket. The gather is of two
      // species alone, since the JDK loads a long gather's indices into a narrower int species, and
      // an int gather is the shape a second int species was seen to make allocate.
      of("int", "MIN", INT_LANEWISE, "bin.int", "binaryOp", "686"),
      of("long", "gather", TWO_SPECIES, "gather.long", "loadWithMap", "686"),
      wide("long", "gather_then_int", TWO_SPECIES, "gather.long+two.intgather", "loadWithMap",
          "686", 256),
      wide("long", "int_then_gather", TWO_SPECIES, "two.intgather+gather.long", "loadWithMap",
          "686", 256),
      new VarkaOperatorCensusCatalog("planted.box", PLANTED, "planted.box", "",
          "load", "", 0, Integer.MAX_VALUE),
      new VarkaOperatorCensusCatalog("planted.fallback", PLANTED, "bin.long", "ADD",
          "binaryOp", "", 0, Integer.MAX_VALUE),
      new VarkaOperatorCensusCatalog("planted.bimorphic", PLANTED, "planted.bimorphic", "ADD",
          "binaryOp", "", 256, Integer.MAX_VALUE),
      new VarkaOperatorCensusCatalog("planted.one128", PLANTED, "planted.one128", "ADD",
          "binaryOp", "", 256, Integer.MAX_VALUE));
}
