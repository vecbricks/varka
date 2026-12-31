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

import java.time.DateTimeException;
import java.time.ZoneId;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The offsets of a time zone from the rules of the running JVM, which are the ones that Spark's
 * row path reads there.
 *
 * <p>Not serializable, on purpose: an executor may have other time-zone data than the driver, so a
 * plan carries zone ids and each JVM looks them up. Looking a zone up hashes its rules, so it is
 * done when a query is compiled or a task starts, and not for a batch.
 *
 * @param id the id of the zone as {@link ZoneId#getId} gives it, so that two spellings of one zone,
 *     such as {@code +1:00} and {@code +01:00}, have one id
 * @param data the changes of its offset, shared by every zone with the same rules
 */
public record VarkaChronoZone(String id, VarkaChronoZoneChanges data) implements VarkaZoneData {

  /** Serves every zone id that Spark accepts, if {@link VarkaChronoZoneChanges} holds its rules. */
  public static final VarkaZoneData.Provider PROVIDER = VarkaChronoZone::of;

  /**
   * The zone that Spark reads {@code zoneId} as, or null if Spark refuses the id or if the zone's
   * rules do not fit the layout.
   */
  public static @Nullable VarkaChronoZone of(String zoneId) {
    try {
      ZoneId zone = DateTimeUtils.getZoneId(zoneId);
      var data = VarkaChronoZones.of(zone.getRules());
      return data.served() ? new VarkaChronoZone(zone.getId(), data) : null;
    } catch (DateTimeException e) {
      return null;
    }
  }

  @Override
  public boolean fixed() {
    return data.fixed();
  }

  @Override
  public int changes(long least, long greatest) {
    return data.changes(least, greatest);
  }

  @Override
  public int localChanges(long least, long greatest) {
    return data.localChanges(least, greatest);
  }

  @Override
  public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
    data.toLocalArgs(least, greatest, steps, args, first);
  }

  /** Packs the table when a zone with these rules is first asked, and copies it from then on. */
  @Override
  public boolean toLocalTable(long[] args, int first) {
    return copied(data.memo(VarkaChronoZone::packed), args, first);
  }

  /** As {@link #toLocalTable}. The two tables are kept apart, each from when it is first asked. */
  @Override
  public boolean toInstantTable(long[] args, int first) {
    return copied(data.localMemo(VarkaChronoZone::packedLocal), args, first);
  }

  private static boolean copied(long[] table, long[] args, int first) {
    if (table.length != VarkaZoneTable.LONGS) {
      return false;
    }
    System.arraycopy(table, 0, args, first, table.length);
    return true;
  }

  /** The table of {@code data}, or an empty array if it has none. */
  private static long[] packed(VarkaChronoZoneChanges data) {
    long[] at = data.changesAt(VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT);
    int[] offsets = data.changeOffsets(VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT);
    long[] table = new long[VarkaZoneTable.LONGS];
    return VarkaZoneTable.pack(at, offsets, table, 0) ? table : new long[0];
  }

  /** The table of local times of {@code data}, or an empty array if it has none. */
  private static long[] packedLocal(VarkaChronoZoneChanges data) {
    long from = VarkaZoneTable.LOCAL_CHANGES_FROM;
    long until = VarkaZoneTable.LOCAL_CHANGES_UNTIL;
    long[] table = new long[VarkaZoneTable.LONGS];
    return VarkaZoneTable.packLocal(
        data.changesAt(from, until), data.changeOffsets(from, until), table, 0)
        ? table : new long[0];
  }

  @Override
  public void toInstantArgs(VarkaVectorIR.Zoned node, long least, long greatest, int steps,
      long[] args, int first) {
    switch (node) {
      case ToLocal n ->
          throw VarkaErrors.illegalArgument("a ToLocal reads toLocalArgs: " + n);
      case ToInstant n -> data.toInstantArgs(switch (n.rule()) {
        case EARLIER -> VarkaChronoZoneChanges.Rule.EARLIER;
        case GAP_END -> VarkaChronoZoneChanges.Rule.GAP_END;
      }, least, greatest, steps, args, first);
      case ToInstantKept _ -> data.toInstantArgs(
          VarkaChronoZoneChanges.Rule.KEPT, least, greatest, steps, args, first);
    }
  }
}
