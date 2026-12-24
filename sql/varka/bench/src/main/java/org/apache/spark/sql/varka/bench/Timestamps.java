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
 * The timestamp surface (VARKA-655): one entry an expression over a {@code TIMESTAMP}, read under
 * {@code America/Los_Angeles}, so the surface driver can time each against a stock Spark
 * distribution as it times the date functions.
 *
 * <p>No entry fuses yet, so each is built by {@link #notYet} and no arm holds it to a kernel. The
 * row that fuses an entry turns it into {@code Surface.Entry.projection} or
 * {@code Surface.Entry.filter}, which {@code --expect-fused} then holds on the fork.
 *
 * <p>The table is {@code varka_timestamps} ({@code DateSurfaceBenchmark.TableShape#TIMESTAMPS}):
 * {@code ts} and {@code ts2}, each over the 365 days from 1 January 2024 in no order, with every
 * 31st row null, so every batch spans both of the year's changes of offset.
 */
public final class Timestamps {

  public static final List<Surface.Entry> ENTRIES = List.of(
      notYet("hour(ts)"),
      notYet("minute(ts)"),
      notYet("second(ts)"),
      notYet("year(ts)"),
      notYet("month(ts)"),
      notYet("dayofweek(ts)"),
      notYet("CAST(ts AS DATE)"),
      notYet("date_trunc('DAY', ts)"),
      notYet("date_trunc('HOUR', ts)"),
      notYet("ts + INTERVAL '1' DAY"),
      notYet("ts + INTERVAL '1' MONTH"),
      notYet("from_utc_timestamp(ts, 'Europe/Amsterdam')"),
      notYet("unix_micros(ts)"),
      notYet("greatest(ts, ts2)"),
      notYet("CASE WHEN ts < ts2 THEN ts ELSE ts2 END"),
      new Surface.Entry("ts < ts2", null, "ts < ts2", false));

  /** A projection that does not fuse yet: no arm holds it to a kernel. */
  private static Surface.Entry notYet(String expr) {
    return new Surface.Entry(expr, expr, null, false);
  }

  private Timestamps() {}
}
