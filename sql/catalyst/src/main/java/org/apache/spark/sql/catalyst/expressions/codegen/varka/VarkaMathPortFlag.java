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

import java.util.Optional;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * The math ports and the emit option of each, one constant a port: what the compiler and the
 * documentation ask about a port. A port is keyed here by its flag, so one constant serves every
 * SQL name that builds it: {@code LOG} serves {@code ln}, {@code log} and {@code log2}, and
 * {@code SIN} serves {@code csc} too. The option's default is declared with the option, in
 * {@link VarkaEmitOptions#DEFAULTS}, and is not repeated here.
 */
public enum VarkaMathPortFlag {
  SIN(MathFn.SIN, "mathPortSin", Source.INTEL_LIBM),
  SINH(MathFn.SINH, "mathPortSinh", Source.FDLIBM),
  COSH(MathFn.COSH, "mathPortCosh", Source.FDLIBM),
  TANH(MathFn.TANH, "mathPortTanh", Source.FDLIBM),
  ASIN(MathFn.ASIN, "mathPortAsin", Source.FDLIBM),
  ACOS(MathFn.ACOS, "mathPortAcos", Source.FDLIBM),
  ATAN(MathFn.ATAN, "mathPortAtan", Source.FDLIBM),
  ATAN2(MathFn.ATAN2, "mathPortAtan2", Source.FDLIBM),
  EXP(MathFn.EXP, "mathPortExp", Source.FDLIBM),
  EXPM1(MathFn.EXPM1, "mathPortExpm1", Source.FDLIBM),
  LOG(MathFn.LOG, "mathPortLog", Source.FDLIBM),
  LOG10(MathFn.LOG10, "mathPortLog10", Source.FDLIBM),
  LOG1P(MathFn.LOG1P, "mathPortLog1p", Source.FDLIBM),
  POW(MathFn.POW, "mathPortPow", Source.FDLIBM),
  COS(MathFn.COS, "mathPortCos", Source.INTEL_LIBM),
  HYPOT(null, "mathPortHypot", Source.FDLIBM);

  /** Whose algorithm the port is. */
  public enum Source {
    /** fdlibm's, as {@code StrictMath} has it. */
    FDLIBM,
    /** Intel's libm, as HotSpot's x86 stubs have it. */
    INTEL_LIBM
  }

  private final @Nullable MathFn fn;
  private final String option;
  private final Source source;

  VarkaMathPortFlag(@Nullable MathFn fn, String option, Source source) {
    this.fn = fn;
    this.option = option;
    this.source = source;
  }

  /** The function the port replaces the call of, or null for {@code hypot}, which has none. */
  public @Nullable MathFn fn() {
    return fn;
  }

  /** The option's name in {@link VarkaEmitOption#TABLE}. */
  public String option() {
    return option;
  }

  /** Whose algorithm the port is. */
  public Source source() {
    return source;
  }

  /**
   * The port's flag in {@code options}. The flags change the node the compiler builds for the
   * function, a {@code MathUnary} or a {@code MathBinary}. The switch has no default arm, so a
   * constant without a flag does not compile.
   */
  public boolean portFlagOn(VarkaEmitOptions options) {
    return switch (this) {
      case SIN -> options.mathPortSin();
      case SINH -> options.mathPortSinh();
      case COSH -> options.mathPortCosh();
      case TANH -> options.mathPortTanh();
      case ASIN -> options.mathPortAsin();
      case ACOS -> options.mathPortAcos();
      case ATAN -> options.mathPortAtan();
      case ATAN2 -> options.mathPortAtan2();
      case EXP -> options.mathPortExp();
      case EXPM1 -> options.mathPortExpm1();
      case LOG -> options.mathPortLog();
      case LOG10 -> options.mathPortLog10();
      case LOG1P -> options.mathPortLog1p();
      case POW -> options.mathPortPow();
      case COS -> options.mathPortCos();
      case HYPOT -> options.mathPortHypot();
    };
  }

  /** The port of {@code fn}, or empty for a function that has none. */
  public static Optional<VarkaMathPortFlag> of(MathFn fn) {
    for (var port : values()) {
      if (port.fn == fn) {
        return Optional.of(port);
      }
    }
    return Optional.empty();
  }
}
