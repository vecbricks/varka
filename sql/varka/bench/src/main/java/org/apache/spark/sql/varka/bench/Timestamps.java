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
import java.util.Set;

/**
 * The timestamp surface (VARKA-655): one entry an expression over a {@code TIMESTAMP}, read under
 * {@code America/Los_Angeles}, so the surface driver can time each against a stock Spark
 * distribution as it times the date functions.
 *
 * <p>Every entry fuses, so {@code --expect-fused} holds each to a kernel on the fork, but for
 * {@link #REFUSED_AT_TWO_LANES} on a host of that width.
 *
 * <p>The table is {@code varka_timestamps} ({@code DateSurfaceBenchmark.TableShape#TIMESTAMPS}):
 * {@code ts} and {@code ts2}, each over the 365 days from 1 January 2024 in no order, with every
 * 31st row null, so every batch spans both of the year's changes of offset.
 */
public final class Timestamps {

  public static final List<Surface.Entry> ENTRIES = List.of(
      Surface.Entry.projection("hour(ts)"),
      Surface.Entry.projection("minute(ts)"),
      Surface.Entry.projection("second(ts)"),
      Surface.Entry.projection("year(ts)"),
      Surface.Entry.projection("month(ts)"),
      Surface.Entry.projection("dayofweek(ts)"),
      Surface.Entry.projection("CAST(ts AS DATE)"),
      Surface.Entry.projection("date_trunc('DAY', ts)"),
      Surface.Entry.projection("date_trunc('HOUR', ts)"),
      Surface.Entry.projection("ts + INTERVAL '1' DAY"),
      Surface.Entry.projection("ts + INTERVAL '1' MONTH"),
      Surface.Entry.projection("from_utc_timestamp(ts, 'Europe/Amsterdam')"),
      Surface.Entry.projection("unix_micros(ts)"),
      Surface.Entry.projection("greatest(ts, ts2)"),
      Surface.Entry.projection("CASE WHEN ts < ts2 THEN ts ELSE ts2 END"),
      Surface.Entry.filter("ts < ts2"));

  /**
   * The labels of the entries that Varka may leave to the row path on an x86 host of two 64-bit
   * lanes, where their kernels gain nothing: it refuses {@code minute} and {@code second} on a CPU
   * without AVX512DQ, and the others on any.
   */
  static final Set<String> REFUSED_AT_TWO_LANES = Set.of("minute(ts)", "second(ts)",
      "date_trunc('DAY', ts)", "date_trunc('HOUR', ts)", "ts + INTERVAL '1' DAY",
      "ts + INTERVAL '1' MONTH", "ts < ts2");

  private Timestamps() {}
}
