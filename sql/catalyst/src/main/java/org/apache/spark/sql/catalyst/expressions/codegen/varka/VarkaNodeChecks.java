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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * The lane checks the IR's node records run in their constructors. A class of its own because the
 * records are declared in several files and an interface has no package-private member.
 */
final class VarkaNodeChecks {

  private VarkaNodeChecks() { }

  /**
   * Refuses a child on any lane but the int one. The calendar lowerings decompose a 32-bit
   * epoch day: a wider value reaching them would be reinterpreted rather than converted, so it
   * has to be narrowed by a node above them instead.
   */
  static void requireInt(String what, VarkaVectorIR... children) {
    for (VarkaVectorIR child : children) {
      if (child.laneType() != LaneType.INT) {
        // The child's type name, not `canonical(child)`: that rendering recurses without a memo
        // over what is a DAG in effect, so a shared subtree is re-rendered once per edge and a
        // deep tree would cost exponential time to build a message nobody needs it in.
        throw VarkaErrors.illegalArgument(what + " takes int lanes, not " + child.laneType()
            + ", from a " + child.getClass().getSimpleName());
      }
    }
  }

  /**
   * Refuses a child on the long lane, admitting the int lane and the two narrow ones: a node
   * that reads one value against a constant - the range set is the one - carries the value's own
   * lane, whichever of the three its type names, and compares it at that lane's width.
   */
  static void requireNarrowOrInt(String what, VarkaVectorIR child) {
    if (child.laneType() == LaneType.LONG) {
      throw VarkaErrors.illegalArgument(what + " takes a narrow or int child, not "
          + child.laneType() + ", from a " + child.getClass().getSimpleName());
    }
  }

  /**
   * Refuses operands that disagree on their lane. A node is emitted as vector instructions over
   * one species - a blend and a comparison need their mask and their values to agree as much as
   * an add needs its two operands to - so two lanes inside one node have no lowering. Mixing
   * them is a conversion, which is a node in its own right rather than a silent widening here.
   */
  static void requireSameLane(String what, VarkaVectorIR first, VarkaVectorIR... rest) {
    LaneType lane = first.laneType();
    for (VarkaVectorIR other : rest) {
      if (other.laneType() != lane) {
        throw VarkaErrors.illegalArgument(
            what + " mixes lanes: " + lane + " and " + other.laneType());
      }
    }
  }
}
