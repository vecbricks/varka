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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;

/**
 * The ladder of zone forms: under {@link ZoneForm#LADDER}, the default, the evaluator of a task
 * holds a kernel for each form that a batch has needed and runs each batch on the least form that
 * covers the changes of offset the batch spans. A form of {@code k} steps is exact for a batch of
 * at most {@code k} changes, so the choice is exact: nothing is timed, and no batch runs twice.
 *
 * <p>The last form, {@link ZoneForm#TABLE}, is taken where no form of steps covers the batch. It is
 * exact for any number of changes, but only for values inside {@link VarkaZoneTable}, so the
 * evaluator chooses it by the batch's range and not by {@link #rung}. One form serves every zone
 * node of a kernel: under the table a node that reads instants has its zone's table of instants,
 * and one that reads local times that of local times.
 */
public final class VarkaZoneLadder {

  /** The forms the ladder takes: those of steps, in order of their steps, then the table. */
  public static final List<ZoneForm> RUNGS =
      List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.STEPS_8, ZoneForm.TABLE);

  /**
   * The form of an emission under {@link ZoneForm#LADDER} with no evaluator, such as the
   * compiler's admission at plan time: the rung with the most lane calls, so that what it admits
   * every rung can emit as far as the weights say.
   */
  public static final ZoneForm ADMISSION = ZoneForm.STEPS_8;

  /** Why {@link ZoneForm#LADDER} has no steps. */
  public static final String LADDER_REASON =
      "zoneForm=LADDER is no form of a kernel: an evaluator takes a rung for each batch, and an "
          + "emission that names none takes VarkaZoneLadder.ADMISSION (VARKA-685)";

  /**
   * The steps of each rung but the table, so that {@link #rung} reads an array per batch and boxes
   * nothing.
   */
  private static final int[] STEPS =
      RUNGS.stream().filter(form -> form != ZoneForm.TABLE).mapToInt(ZoneForm::steps).toArray();

  private VarkaZoneLadder() {
  }

  /** The form a kernel of {@code options} is emitted with: its own, or {@link #ADMISSION}. */
  public static ZoneForm emitted(VarkaEmitOptions options) {
    ZoneForm form = options.zoneForm();
    return form == ZoneForm.LADDER ? ADMISSION : form;
  }

  /**
   * The index in {@link #RUNGS} of the last rung of steps a ladder takes. Where the steps are
   * masked and 64-bit masks at two lanes fall back to Java, {@code maskedTwoLanes}, eight steps are
   * slower than the row path, so the ladder stops at two steps and a batch that needs more takes
   * the row path. Steps with no mask ({@link VarkaEmitOptions#zoneStepMask}) go on to eight.
   */
  public static int widest(boolean maskedTwoLanes) {
    return RUNGS.indexOf(maskedTwoLanes ? ZoneForm.STEPS_2 : ZoneForm.STEPS_8);
  }

  /**
   * Whether a ladder ends in the table: not where 64-bit masks at two lanes fall back to Java,
   * {@code maskedTwoLanes}, nor where the gathers do, {@code gatherFallsBack}
   * ({@link VarkaZoneTable#gatherFallsBack}).
   */
  public static boolean table(boolean maskedTwoLanes, boolean gatherFallsBack) {
    return !maskedTwoLanes && !gatherFallsBack;
  }

  /**
   * The index of the least rung up to {@code widest} that has a step for each of {@code changes}
   * changes, or -1 where none has, which is where a ladder with a table asks for it.
   */
  public static int rung(int changes, int widest) {
    for (int i = 0; i <= widest; i++) {
      if (STEPS[i] >= changes) {
        return i;
      }
    }
    return -1;
  }
}
