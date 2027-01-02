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

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * `TIMESTAMP_NTZ(9)` held to the conformance contract (VARKA-699): the checks of {@link
 * VarkaTypeConformance} over a value's two words, the microseconds since the epoch and the
 * nanoseconds within the microsecond. The first words are the long range's ends and their
 * neighbours, zero and one each way, and the edges of the days a {@code DATE} converts to without
 * overflow with the first microsecond past each.
 *
 * <p>Its arithmetic adds and subtracts a literal day-time interval. Both keep the second word, and
 * over the ends of the long range both raise in LEGACY and ANSI alike. The cast to the type itself
 * is checked as the one to 7 digits, which cuts the second word.
 *
 * <p>In its own JVM: the kernels read a long word and a short one, whose species is a quarter of
 * the width, beside the species of the int lane's own.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTimestampNtzNanosConformanceSuite extends VarkaTypeConformance {

  /** The microseconds of the last day whose midnight is a long count of them. */
  private static final long LAST_DAY = 106_751_991L * 86_400_000_000L;

  private static final DateTimeFormatter LITERAL =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSSSSS");

  private static final TimestampNanosVal[] VALUES = nanosValues(new long[] {
      Long.MIN_VALUE, Long.MIN_VALUE + 1, -1, 0, 1, Long.MAX_VALUE - 1, Long.MAX_VALUE,
      -LAST_DAY, -LAST_DAY - 1, LAST_DAY, LAST_DAY + 1});

  @Override
  protected ConformanceType type() {
    return nanos("ntz_ns", new TimestampNTZNanosType(9),
        VarkaTimestampNtzNanosConformanceSuite::literal, VALUES,
        TimestampNanosVal.fromParts(1, (short) 1),
        TimestampNanosVal.fromParts(-1, (short) 999));
  }

  @Override
  protected TimestampNanosVal[] nanosSlots() {
    return VALUES;
  }

  @Override
  protected String castTarget(String to) {
    return to.equals("ntz_ns") ? "TIMESTAMP_NTZ(7)" : super.castTarget(to);
  }

  @Override
  protected List<OverflowForm> overflowForms() {
    return List.of(new OverflowForm("x + INTERVAL '1' DAY", "ntz_plus_dt"),
        new OverflowForm("x - INTERVAL '0.000001' SECOND", "datetime_sub"));
  }

  /** A literal of nine digits for {@code v}: the UTC wall clock it counts to. */
  private static String literal(TimestampNanosVal v) {
    LocalDateTime t = LocalDateTime.ofEpochSecond(Math.floorDiv(v.epochMicros, 1_000_000L),
        (int) Math.floorMod(v.epochMicros, 1_000_000L) * 1000 + v.nanosWithinMicro,
        ZoneOffset.UTC);
    return "TIMESTAMP_NTZ '" + LITERAL.format(t) + "'";
  }
}
