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
package org.apache.spark.sql.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.annotation.Nullable;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.DurationVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.IntervalYearVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeNanoVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.TimeStampMicroVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.types.pojo.ArrowType;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaErrors;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypeId;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.util.ArrowUtils;

/**
 * The Arrow vector each type's columns arrive in and its outputs are written to: the evaluator's
 * one table of them (VARKA-474 2.2), read by {@code VarkaEvaluatorBase.isArrowBacked} to admit a
 * batch and by {@code VarkaKernelEvaluator.allocateVector} to build a destination.
 *
 * <p>The table is one switch over the type registry's ids ({@code VarkaTypeId}, VARKA-494) with
 * no {@code default}, so a new type does not compile until it says which vector, if any, holds it
 * here, and which Spark type a vector stores is the registry's answer rather than a second list.
 * Before it, the two functions held the list twice, the admission in a switch over vector classes
 * whose {@code default -> false} declined a lane nobody had wired on every batch, which reads as
 * a slow query rather than an error. That switch keeps a {@code default}, since Arrow's vector
 * classes are not a sealed set, but what it admits is now this table's.
 *
 * <p>Three vectors the evaluator admits belong to no lane, and stay named in {@code isArrowBacked}:
 * a boolean column's {@code BitVector}, read as two bitmaps rather than lane values, the
 * {@code VarCharVector} a computed input arrives in, and a nanosecond timestamp's
 * {@code StructVector}, two inputs in one vector. The {@code BitVector} is in the table as
 * well, as BOOLEAN's output vector; the evaluator's admission matches a {@code BitVector} before
 * it asks {@link #reads}, so a boolean column is still admitted by its own rule.
 */
final class VarkaLaneArrow {

  private VarkaLaneArrow() {
  }

  /** Builds an empty destination vector of one Arrow class for a Spark type stored in it. */
  @FunctionalInterface
  interface Allocate {
    ValueVector create(String name, DataType dataType, String timeZone,
        BufferAllocator allocator);
  }

  /**
   * The Arrow vector class a type's lane reads and writes (for BOOLEAN, which no lane reads, the
   * one its outputs are written to), the type's id, and how a destination of it is built, or null
   * for a type whose columns are read and never written.
   */
  record Vector(VarkaTypeId id, Class<? extends ValueVector> vectorClass,
      @Nullable Allocate allocate) {
  }

  /**
   * The vector a type's columns are read from and its outputs written to, or null for a type no
   * kernel stores: each is a fixed-width vector the kernels address directly. BOOLEAN's is a
   * bitmap of whole words, the vector its outputs are written to; its columns are read as
   * conditions, admitted by name in {@code isArrowBacked}.
   */
  static @Nullable Vector of(VarkaTypeId id) {
    return switch (id) {
      // A narrow column's one or two bytes a row (VARKA-329); the kernel stores into it at the
      // type's own width.
      case BYTE -> new Vector(id, TinyIntVector.class,
          (name, type, timeZone, allocator) -> new TinyIntVector(name, allocator));
      case SHORT -> new Vector(id, SmallIntVector.class,
          (name, type, timeZone, allocator) -> new SmallIntVector(name, allocator));
      case DATE -> new Vector(id, DateDayVector.class,
          (name, type, timeZone, allocator) -> new DateDayVector(name, allocator));
      case INT -> new Vector(id, IntVector.class,
          (name, type, timeZone, allocator) -> new IntVector(name, allocator));
      // A year-month interval is a count of months in an int32 buffer whatever its unit, which
      // rides on the Spark type and never on the buffer, so every unit is one vector class.
      case YM_INTERVAL -> new Vector(id, IntervalYearVector.class,
          (name, type, timeZone, allocator) -> new IntervalYearVector(name, allocator));
      // The long lane's five: a bigint, a TIME(p) - nanoseconds of day at every precision - and
      // a day-time interval, a TIMESTAMP_NTZ and a TIMESTAMP, each in microseconds, each built
      // from the Arrow field Spark's own writer builds for the type, so TimeNanoVector carries the
      // precision in its field metadata and the row path reads all five back through
      // ArrowColumnVector. A TIMESTAMP_NTZ column is a TimeStampMicroVector and a TIMESTAMP column
      // a TimeStampMicroTZVector, two classes of which neither extends the other, so each entry
      // admits its own type's columns. A TIMESTAMP field names a time zone, a label over
      // instants: an output takes the session zone's name.
      case LONG -> new Vector(id, BigIntVector.class, VarkaLaneArrow::fromField);
      case TIME -> new Vector(id, TimeNanoVector.class, VarkaLaneArrow::fromField);
      case DT_INTERVAL -> new Vector(id, DurationVector.class, VarkaLaneArrow::fromField);
      case TIMESTAMP_NTZ -> new Vector(id, TimeStampMicroVector.class, VarkaLaneArrow::fromField);
      case TIMESTAMP -> new Vector(id, TimeStampMicroTZVector.class, VarkaLaneArrow::fromField);
      // The floating lanes (VARKA-341): IEEE 754 values in four- and eight-byte buffers, built
      // from Spark's own field as the long lane's are.
      case FLOAT -> new Vector(id, Float4Vector.class, VarkaLaneArrow::fromField);
      case DOUBLE -> new Vector(id, Float8Vector.class, VarkaLaneArrow::fromField);
      // Sixteen bytes a row at every precision, read on the long lane up to precision 18
      // (VARKA-347) once the field passes decimalFieldMatches, and written there by the decimal
      // store (VARKA-157) into a vector built from Spark's own field, so ArrowColumnVector picks
      // its decimal accessor by the vector's precision and the cache sees its writer's field.
      case DECIMAL -> new Vector(id, DecimalVector.class, VarkaLaneArrow::decimalFromField);
      // Read by no lane - a boolean column is two bitmaps, admitted by name in isArrowBacked -
      // but written: a boolean output's data bitmap holds the known-true rows and its validity
      // the known ones (VARKA-27), the only vector Spark's ArrowColumnVector reads a BOOLEAN from.
      case BOOLEAN -> new Vector(id, BitVector.class,
          (name, type, timeZone, allocator) -> new BitVector(name, allocator));
      // A struct of two vectors, admitted by name in isArrowBacked and built by name in allocate.
      // No lane reads or writes the type itself: a kernel is given the two inner vectors.
      case TIMESTAMP_NTZ_NANOS, TIMESTAMP_LTZ_NANOS -> null;
    };
  }

  private static ValueVector fromField(String name, DataType type, String timeZone,
      BufferAllocator allocator) {
    return ArrowUtils.toArrowField(name, type, true, timeZone, false, Metadata.empty(), false)
        .createVector(allocator);
  }

  /**
   * A decimal output's destination, from Spark's field as {@link #fromField} builds the long
   * lane's: {@code Decimal(p, s, 128)}. Every precision is written: within 18 digits a long and
   * its sign extension into each slot, and wider the value's two words (VARKA-359). The plan
   * refuses a negative scale before it fuses ({@code VarkaTypes.decimalOutputDeclineReason});
   * asked again here, it is an assertion that none got through, rather than a vector the kernel
   * would fill wrongly.
   */
  private static ValueVector decimalFromField(String name, DataType type, String timeZone,
      BufferAllocator allocator) {
    Optional<String> refused = VarkaTypes.decimalOutputDeclineReason((DecimalType) type);
    if (refused.isPresent()) {
      throw VarkaErrors.illegalState(refused.get() + ", and the plan admitted it");
    }
    return fromField(name, type, timeZone, allocator);
  }

  /** Every type's vector, in the id's order, built once: the admission reads it on every batch. */
  private static final Vector[] ALL = all();

  private static Vector[] all() {
    List<Vector> out = new ArrayList<>();
    for (VarkaTypeId id : VarkaTypeId.values()) {
      Vector v = of(id);
      if (v != null) {
        out.add(v);
      }
    }
    return out.toArray(new Vector[0]);
  }

  /**
   * Whether {@code vector} is an instance of one of the table's classes, as the type patterns
   * this replaced matched. That includes BOOLEAN's {@code BitVector}: the admission matches a
   * {@code BitVector} first by its own rule and asks this only of the other vectors. A loop over a
   * few entries, so a batch's admission allocates nothing.
   */
  static boolean reads(ValueVector vector) {
    for (Vector v : ALL) {
      if (v.vectorClass().isInstance(vector)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code vector} is of the class this table has for {@code type}, and a decimal's field
   * of its scale too ({@link #decimalFieldMatches}): then its bytes are the values of the type as
   * a kernel writes them. False for a type with no entry here.
   */
  static boolean holds(ValueVector vector, DataType type) {
    VarkaTypeId id = VarkaTypes.idOf(type);
    for (Vector v : ALL) {
      if (v.id() == id) {
        int scale = type instanceof DecimalType decimal ? decimal.scale() : -1;
        return v.vectorClass().isInstance(vector) && decimalFieldMatches(vector, scale);
      }
    }
    return false;
  }

  /**
   * Whether a column {@code vector} holds as a kernel input of the expected decimal scale reads as
   * the leaf does: anything but a {@code DecimalVector} when {@code scale} is negative, the input
   * being no decimal; otherwise a {@code DecimalVector} whose field says 128 bits and that scale.
   * Arrow Java reads any decimal field narrower than 256 bits at sixteen bytes a row, so a
   * {@code Decimal(p, s, 64)} field from another writer would be read at the wrong stride, and a
   * field at another scale is read rounded by Spark and unscaled by the leaf; both take the row
   * path. A {@code Decimal256Vector} is another class, which {@link #reads} refuses already. A
   * field read: the field and its type are the vector's own, so a batch allocates nothing here.
   */
  static boolean decimalFieldMatches(ValueVector vector, int scale) {
    if (!(vector instanceof DecimalVector)) {
      return scale < 0;
    }
    return scale >= 0
        && vector.getField().getType() instanceof ArrowType.Decimal type
        && type.getBitWidth() == 128 && type.getScale() == scale;
  }

  /**
   * An empty destination vector for an output of {@code dataType}, or null where no lane stores
   * the type; a decimal wider than a long is refused by its allocator, and a nanosecond timestamp's
   * is the struct of its two vectors. {@code timeZone} is the zone's name a {@code TIMESTAMP}'s
   * field carries, and no other type reads it.
   */
  static @Nullable ValueVector allocate(String name, DataType dataType, String timeZone,
      BufferAllocator allocator) {
    if (VarkaTypes.isNanos(dataType)) {
      // The field Spark's cache writes, whose tag its reader and the next Varka node know it by.
      return ArrowUtils.toArrowField(
          name, dataType, true, timeZone, false, Metadata.empty(), true).createVector(allocator);
    }
    VarkaTypeId id = VarkaTypes.idOf(dataType);
    for (Vector v : ALL) {
      if (v.id() == id) {
        Allocate allocate = v.allocate();
        return allocate == null ? null : allocate.create(name, dataType, timeZone, allocator);
      }
    }
    return null;
  }
}
