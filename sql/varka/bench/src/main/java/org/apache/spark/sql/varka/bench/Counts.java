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
 * The count surface (VARKA-650): the Monte Carlo estimate of pi, one predicate over the unit
 * table. It is a filter entry rather than a projection because the driver's "filter, counted"
 * shape, {@code SELECT count(*) FROM <table> WHERE <predicate>}, is exactly the pi query
 * {@code SELECT 4 * count(*) / n FROM <table> WHERE x * x + y * y < 1} less its final
 * arithmetic: the counted rows are the estimate's numerator, and the multiply and divide are
 * constants applied by whoever reads the file. The driver times the entry's columnar consumer
 * too, as it does for every filter entry; the counted row is the pi number.
 *
 * <p>The table is {@code varka_unit} ({@code DateSurfaceBenchmark.TableShape#UNIT}): {@code x}
 * and {@code y}, two {@code DOUBLE} columns of uniform draws in {@code [0, 1)}, hashes of the
 * row id and never null. A point falls inside the quarter circle with probability
 * {@code pi / 4}, so four times the share of rows the predicate selects estimates pi.
 */
public final class Counts {

  public static final List<Surface.Entry> ENTRIES = List.of(
      Surface.Entry.filter("x * x + y * y < 1"));

  private Counts() {}
}
