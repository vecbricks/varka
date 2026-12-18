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

package org.apache.spark.sql.varka.bench;

import java.util.List;

/**
 * The math surface (VARKA-633): one entry per {@code DOUBLE} math function the Varka compiler
 * fuses, so the surface driver can time each against a stock Spark distribution as it times the
 * date functions. Like {@link Surface} the list is data: the row that makes a function fuse
 * adds its line here, and every entry is held to {@code --expect-fused} on the fork, so a
 * function that does not fuse cannot be timed under Varka's name.
 *
 * <p>The first nine are the trigonometric functions of VARKA-356, each lane passed to the method
 * Spark's own code calls ({@code Math} for {@code sin}, {@code cos} and {@code tan},
 * {@code StrictMath} for the inverse three), the reciprocals Java's {@code /} over the call.
 * Their entries, and so their committed files, are unchanged by what follows. The next seven are
 * the exponential and logarithm families of rows 357 and 358, each a {@code StrictMath} call
 * per lane on Spark's side: {@code exp} and {@code expm1} over {@code x}, whose largest value
 * {@code exp(10)} is finite, and {@code log}, {@code ln}, {@code log10} and {@code log2} over
 * {@code p}, positive on every row, so no entry measures the null a non-positive operand
 * makes. {@code log1p} reads {@code u}, which is above {@code -1} on every row and so off
 * Spark's null for {@code x <= -1}, and negative on half the rows, where the function's
 * small-argument branch is. {@code log(p)} and {@code ln(p)} are one function under two
 * spellings, and both are listed so the surface names each as a query writes it.
 *
 * <p>The table is {@code varka_doubles} ({@code DateSurfaceBenchmark.TableShape#DOUBLES}):
 * {@code x} in {@code [-10, 10)}, {@code u} in {@code (-1, 1)}, the domain of {@code asin} and
 * {@code acos}, and {@code p} in {@code (0, 20)}, each with every 31st row null. All are hashes
 * of the row id, as in {@code VarkaMathBaselineBenchmark}, so every batch reaches both ends of
 * its range and no value is NaN, infinite or huge.
 */
public final class Maths {

  public static final List<Surface.Entry> ENTRIES = List.of(
      Surface.Entry.projection("sin(x)"),
      Surface.Entry.projection("cos(x)"),
      Surface.Entry.projection("tan(x)"),
      Surface.Entry.projection("asin(u)"),
      Surface.Entry.projection("acos(u)"),
      Surface.Entry.projection("atan(x)"),
      Surface.Entry.projection("sec(x)"),
      Surface.Entry.projection("csc(x)"),
      Surface.Entry.projection("cot(x)"),
      Surface.Entry.projection("exp(x)"),
      Surface.Entry.projection("expm1(x)"),
      Surface.Entry.projection("log(p)"),
      Surface.Entry.projection("ln(p)"),
      Surface.Entry.projection("log10(p)"),
      Surface.Entry.projection("log2(p)"),
      Surface.Entry.projection("log1p(u)"));

  private Maths() {}
}
