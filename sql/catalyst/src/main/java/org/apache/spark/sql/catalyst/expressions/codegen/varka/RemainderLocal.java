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

/**
 * The locals of one remainder that {@link VarkaPairRemainderLowering} emits, by their ordinals in
 * its planned block: the four operand words; the dividend's and the divisor's sign masks and the
 * zero divisors' mask; the running remainder's words, the answer's after the emission; the
 * divisor's magnitude, its four 32-bit limbs and its shrunk floating reciprocal; then a round's
 * temporaries.
 *
 * <p>In a file of its own because the lowering imports its constants by a wildcard: scaladoc
 * reports an illegal cyclic reference where a class so imports the members of its own nested enum.
 */
enum RemainderLocal {
  XL, XH, YL, YH, SX, SY, ZEROS, RL, RH, BL, BH, B0, B1, B2, B3, RECIP, BITS, K, BELOW, RIGHT,
  M, S, M0, M1, P00, P01, P10, P02, P11, P03, P12, C1, C2, C3, PL, PH, WIDE, PLS, QL, QH, BORROW
}
