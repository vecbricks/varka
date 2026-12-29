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

import java.time.zone.ZoneRules;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The entries of {@link VarkaChronoZoneChanges} that this JVM keeps, one for each distinct set of
 * zone rules it was asked for. Zones with equal rules, such as {@code Asia/Kolkata} and {@code
 * Asia/Calcutta}, share an entry.
 *
 * <p>Entries are kept until the JVM ends. For the rules of the JVM's own zones their number is
 * bounded by its time-zone data, since a fixed offset, of which there are many, is built at each
 * call and not kept. An entry that is not {@link VarkaChronoZoneChanges#served()} is kept too, so
 * its rules are compared with {@code java.time} once. A provider that gives a zone new rules is
 * followed at the next call, because the rules are the key and not the zone's id. Any number of
 * threads may call.
 */
public final class VarkaChronoZones {

  private static final ConcurrentHashMap<ZoneRules, VarkaChronoZoneChanges> ENTRIES =
      new ConcurrentHashMap<>();

  private VarkaChronoZones() {}

  /**
   * The entry of {@code rules}, built and checked at the first call for them. A thread that asks
   * while another builds the entry waits for it. A later call hashes the rules, so it is made when
   * a query is compiled or a task starts, and not for a batch.
   */
  public static VarkaChronoZoneChanges of(ZoneRules rules) {
    return rules.isFixedOffset() ? VarkaChronoZoneChanges.build(rules)
        : ENTRIES.computeIfAbsent(rules, VarkaChronoZoneChanges::build);
  }

  /** The number of entries kept. */
  public static int cached() {
    return ENTRIES.size();
  }

  static void clearForTesting() {
    ENTRIES.clear();
  }
}
