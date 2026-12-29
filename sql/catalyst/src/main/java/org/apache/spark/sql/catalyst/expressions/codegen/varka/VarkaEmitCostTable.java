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

import java.util.Map;

/**
 * The prices {@link VarkaEmitCost} predicts with: for each feature, what it adds to each
 * of a group's four methods in bytes and then in Vector API call sites, in
 * {@link VarkaMethodNames#GROUP_METHOD_KINDS} order, fitted by least squares over emitted
 * groups; and the margins the planned grouping keeps under the budgets, the largest
 * under-prediction the fit makes on its own groups in the band where each budget binds
 * ({@code VARKA-236.md} 3.3).
 *
 * <p>Generated, not written: {@code VarkaEmitCostSuite} derives it from emitted classes at
 * the default options and sixteen int lanes, fails while this file differs from what it
 * derives, and rewrites it under {@code VARKA_COST_REGEN=true build/sbt
 * 'catalyst/testOnly *VarkaEmitCostSuite'}. How it is derived is
 * {@code VarkaEmitCostFit}'s doc.
 */
final class VarkaEmitCostTable {

  private VarkaEmitCostTable() {}

  /**
   * The share of the byte budget a planned group is closed under, so that a method the
   * prices under-predict still measures within it.
   */
  static final double BYTES_MARGIN = 0.157;

  /** The same for the call-site budget. */
  static final double SITES_MARGIN = 0.206;

  /** Each feature's price, by feature. */
  static final Map<String, double[]> PRICES = Map.ofEntries(
      Map.entry("AddDays",
          new double[] {10.555, 12.728, 11.156, 13.141, 1.407, 1.318, 1.422, 1.319}),
      Map.entry("AddMonths",
          new double[] {626.34, 707.147, 629.898, 713.267, 80.691, 83.428, 80.766, 83.421}),
      Map.entry("And/INT",
          new double[] {-6.916, 12.514, -6.037, 12.746, -1.896, -0.776, -1.833, -0.793}),
      Map.entry("And/LONG",
          new double[] {9.268, 15.024, 9.636, 15.251, -0.103, -1.236, -0.04, -1.214}),
      Map.entry("BitCount/INT",
          new double[] {23.577, 22.495, 23.319, 22.551, 3.985, 3.839, 3.993, 3.844}),
      Map.entry("BitCount/LONG",
          new double[] {7.259, 4.471, 7.319, 4.514, 1.033, 1.005, 1.012, 1.004}),
      Map.entry("BitOp/AND/INT",
          new double[] {14.537, 1.651, 15.197, 1.54, 1.444, 1.186, 1.514, 1.199}),
      Map.entry("BitOp/AND/LONG",
          new double[] {13.173, 18.461, 13.436, 18.519, 1.301, 1.026, 1.351, 1.02}),
      Map.entry("BitOp/OR/INT",
          new double[] {9.666, 14.017, 9.642, 14.78, 1.179, 1.927, 1.234, 1.934}),
      Map.entry("BitOp/OR/LONG",
          new double[] {10.051, 12.256, 9.957, 12.354, 1.057, 0.926, 1.052, 0.927}),
      Map.entry("BitOp/SHL/INT",
          new double[] {7.138, 6.697, 7.211, 6.817, 0.699, 1.027, 0.657, 1.024}),
      Map.entry("BitOp/SHL/LONG",
          new double[] {11.218, 8.686, 11.431, 8.638, 1.088, 1.137, 1.075, 1.135}),
      Map.entry("BitOp/SHR/INT",
          new double[] {9.439, 16.032, 9.367, 16.581, 1.097, 1.587, 1.054, 1.581}),
      Map.entry("BitOp/SHR/LONG",
          new double[] {11.015, 11.677, 11.004, 11.671, 1.188, 0.753, 1.189, 0.758}),
      Map.entry("BitOp/USHR/INT",
          new double[] {8.212, 0.068, 8.376, -0.027, 0.926, 1.246, 0.951, 1.246}),
      Map.entry("BitOp/USHR/LONG",
          new double[] {10.917, 6.735, 11.101, 6.733, 1.135, 1.023, 1.108, 1.02}),
      Map.entry("BitOp/XOR/INT",
          new double[] {11.242, 4.176, 11.245, 3.949, 1.244, 1.452, 1.239, 1.447}),
      Map.entry("BitOp/XOR/LONG",
          new double[] {10.704, 12.703, 10.828, 12.64, 1.261, 1.063, 1.232, 1.062}),
      Map.entry("BoundedDivide",
          new double[] {14.93, 17.47, 15.091, 17.719, 2.042, 2.326, 2.063, 2.336}),
      Map.entry("ColumnRef/INT",
          new double[] {18.428, 90.76, 20.372, 94.39, 0.779, 0.96, 0.735, 0.959}),
      Map.entry("ColumnRef/LONG",
          new double[] {20.908, 104.095, 23.101, 106.28, 0.836, 0.588, 0.811, 0.586}),
      Map.entry("Compare/EQ/INT",
          new double[] {25.84, 39.858, 26.331, 39.526, 2.222, 1.894, 2.245, 1.939}),
      Map.entry("Compare/EQ/LONG",
          new double[] {15.163, 49.467, 15.883, 49.528, 1.263, 2.229, 1.278, 2.232}),
      Map.entry("Compare/GE/INT",
          new double[] {23.919, 46.766, 24.584, 46.754, 1.979, 2.559, 2.182, 2.644}),
      Map.entry("Compare/GE/LONG",
          new double[] {15.359, 51.641, 15.539, 51.645, 1.262, 2.701, 1.26, 2.716}),
      Map.entry("Compare/GT/INT",
          new double[] {20.163, 52.998, 20.87, 53.77, 1.41, 2.312, 1.529, 2.37}),
      Map.entry("Compare/GT/LONG",
          new double[] {15, 47.302, 15.913, 47.27, 1.206, 2.728, 1.23, 2.718}),
      Map.entry("Compare/LE/INT",
          new double[] {17.966, 52.331, 18.137, 52.7, 1.23, 2.646, 1.271, 2.69}),
      Map.entry("Compare/LE/LONG",
          new double[] {12.741, 52.65, 13.284, 52.707, 1.173, 2.354, 1.232, 2.357}),
      Map.entry("Compare/LT/INT",
          new double[] {24.179, 46.601, 25.094, 47.126, 1.996, 2.165, 2.166, 2.244}),
      Map.entry("Compare/LT/LONG",
          new double[] {15.265, 49.335, 16.049, 49.386, 1.217, 2.493, 1.26, 2.495}),
      Map.entry("ConstDivide/INT/neg",
          new double[] {108.132, 107.38, 108.37, 107.392, 11.989, 11.897, 11.999, 11.897}),
      Map.entry("ConstDivide/INT/pos",
          new double[] {106.402, 98.577, 106.697, 98.397, 11.169, 10.546, 11.19, 10.546}),
      Map.entry("ConstDivide/LONG/neg",
          new double[] {31.564, 22.507, 31.291, 22.4, 2.907, 3.176, 2.877, 3.169}),
      Map.entry("ConstDivide/LONG/pos",
          new double[] {32.179, 21.887, 32.584, 21.988, 2.989, 3.014, 3.053, 3.02}),
      Map.entry("DateDiff",
          new double[] {7.016, 6.956, 7.037, 7.04, 1.152, 1.282, 1.127, 1.273}),
      Map.entry("DayOfMonth",
          new double[] {22.923, 38.717, 22.601, 39.105, 3.916, 5.081, 3.959, 5.067}),
      Map.entry("DayOfWeek",
          new double[] {116.86, 115.588, 116.951, 115.795, 16.204, 15.725, 16.21, 15.732}),
      Map.entry("DayOfWeekIso",
          new double[] {114.734, 116.832, 114.594, 116.919, 15.937, 15.821, 15.9, 15.818}),
      Map.entry("DayOfYear",
          new double[] {99.328, 118.441, 99.46, 121.224, 13.309, 12.533, 13.319, 12.532}),
      Map.entry("Greatest/INT",
          new double[] {6.294, 90.663, 6.379, 91.564, 0.909, 3.5, 0.924, 3.503}),
      Map.entry("Greatest/LONG",
          new double[] {4.986, 79.124, 5.248, 79.161, 0.95, 3.325, 1.022, 3.335}),
      Map.entry("GuardedDay",
          new double[] {44.215, 73.365, 49.175, 78.691, 2.009, 1.961, 2.007, 1.964}),
      Map.entry("GuardedRange/INT",
          new double[] {45.473, 76.185, 50.636, 81.651, 2.146, 2.294, 2.137, 2.292}),
      Map.entry("GuardedRange/LONG",
          new double[] {42.167, 60.604, 47.342, 65.7, 2.021, 2.151, 2.016, 2.156}),
      Map.entry("IfElse/INT",
          new double[] {1.216, 70.834, 0.943, 72.376, 0.489, 0.084, 0.426, 0.022}),
      Map.entry("IfElse/LONG",
          new double[] {7.874, 52.822, 7.913, 52.835, 1.05, 0.259, 1.123, 0.257}),
      Map.entry("InRanges",
          new double[] {78.218, 99.764, 79.099, 99.732, 2.571, 4.146, 2.643, 4.193}),
      Map.entry("IntArith/ADD/FAIL/INT",
          new double[] {68.79, 99.821, 75.111, 105.607, 5.297, 5.566, 5.539, 5.582}),
      Map.entry("IntArith/ADD/FAIL/LONG",
          new double[] {61.106, 93.195, 66.366, 98.294, 4.984, 5.04, 5.059, 5.05}),
      Map.entry("IntArith/ADD/NULL/INT",
          new double[] {0, 111.583, 0, 113.733, 0, 5.615, 0, 5.615}),
      Map.entry("IntArith/ADD/NULL/LONG",
          new double[] {0, 92.838, 0, 92.935, 0, 5.061, 0, 5.068}),
      Map.entry("IntArith/ADD/WRAP/INT",
          new double[] {5.463, -3.34, 5.362, -3.469, 1.009, 1.234, 1.092, 1.241}),
      Map.entry("IntArith/ADD/WRAP/LONG",
          new double[] {5.013, 10.539, 4.965, 10.461, 1.072, 1.103, 1.086, 1.103}),
      Map.entry("IntArith/MUL/WRAP/INT",
          new double[] {6.132, 11.287, 6.657, 11.74, 1.369, 1.805, 1.446, 1.812}),
      Map.entry("IntArith/MUL/WRAP/LONG",
          new double[] {6.242, 7.707, 6.361, 7.697, 1.085, 1.262, 1.107, 1.264}),
      Map.entry("IntArith/SUB/FAIL/INT",
          new double[] {62.527, 99.446, 67.217, 104.773, 5.296, 5.234, 5.254, 5.217}),
      Map.entry("IntArith/SUB/FAIL/LONG",
          new double[] {62.261, 88.089, 67.289, 93.103, 4.993, 5.44, 5.019, 5.439}),
      Map.entry("IntArith/SUB/NULL/INT",
          new double[] {0, 102.505, 0, 104.04, 0, 5.261, 0, 5.275}),
      Map.entry("IntArith/SUB/NULL/LONG",
          new double[] {0, 92.415, 0, 92.418, 0, 5.487, 0, 5.488}),
      Map.entry("IntArith/SUB/WRAP/INT",
          new double[] {5.228, 7.576, 5.312, 7.632, 1.241, 1.165, 1.324, 1.183}),
      Map.entry("IntArith/SUB/WRAP/LONG",
          new double[] {5.405, 7.641, 5.705, 7.647, 1.133, 1.014, 1.18, 1.023}),
      Map.entry("IntNeg/FAIL/INT",
          new double[] {33.415, 57.281, 38.415, 62.371, 2.087, 1.655, 2.091, 1.653}),
      Map.entry("IntNeg/FAIL/LONG",
          new double[] {30.335, 49.309, 35.711, 54.368, 2.023, 1.836, 2.057, 1.841}),
      Map.entry("IntNeg/WRAP/INT",
          new double[] {4.686, 4.849, 4.461, 4.766, 0.931, 0.897, 0.9, 0.891}),
      Map.entry("IntNeg/WRAP/LONG",
          new double[] {4.323, 3.279, 4.454, 3.311, 0.866, 1.147, 0.843, 1.148}),
      Map.entry("IsNotNull/INT",
          new double[] {-21.78, 27.822, -31.703, 25.189, -2.334, 0.592, -2.392, 0.548}),
      Map.entry("IsNotNull/LONG",
          new double[] {5.095, 28.206, 1.026, 27.063, -0.054, 1.128, -0.206, 1.079}),
      Map.entry("IsNotNull/cond/INT",
          new double[] {-54.348, 10.243, -56.858, 10.211, -6.006, -0.13, -6.161, -0.081}),
      Map.entry("IsNotNull/cond/LONG",
          new double[] {-18.038, 14.025, -20.943, 13.867, -2.178, -0.255, -2.355, -0.274}),
      Map.entry("LastDay",
          new double[] {220.583, 259.963, 220.663, 262.924, 31.085, 33.289, 31.081, 33.278}),
      Map.entry("Least/INT",
          new double[] {7.23, 88.088, 7.56, 88.668, 1.188, 3.129, 1.277, 3.14}),
      Map.entry("Least/LONG",
          new double[] {5.764, 80.058, 6.107, 80.131, 1.058, 3.265, 1.134, 3.271}),
      Map.entry("LiteralSlot/INT",
          new double[] {8.551, 8.745, 7.267, 8.083, 0.998, 1.379, 1.049, 1.398}),
      Map.entry("LiteralSlot/LONG",
          new double[] {13.714, 5.289, 13.197, 5.225, 1.317, 2.027, 1.46, 2.073}),
      Map.entry("MakeDate/ansi",
          new double[] {465.806, 532.273, 471.07, 538.632, 52.969, 53.271, 52.966, 53.283}),
      Map.entry("MakeDate/null",
          new double[] {0, 539.925, 0, 546.24, 0, 54.259, 0, 54.276}),
      Map.entry("Month",
          new double[] {19.069, 40.733, 18.716, 41.172, 2.524, 4.478, 2.596, 4.481}),
      Map.entry("NarrowLane",
          new double[] {32.032, 31.264, 29.281, 28.959, 1.101, 2.028, 1.087, 2.023}),
      Map.entry("NextDay",
          new double[] {103.462, 102.892, 103.691, 102.829, 14.946, 15.35, 14.983, 15.357}),
      Map.entry("Not/INT",
          new double[] {14.168, 2.396, 14.288, 2.811, 0.972, 0.143, 1.008, 0.128}),
      Map.entry("Not/LONG",
          new double[] {8.346, 10.026, 8.463, 9.983, 0.117, 0.133, 0.02, 0.109}),
      Map.entry("Or/INT",
          new double[] {11.862, 12.364, 11.683, 12.997, 0.901, -0.681, 0.841, -0.661}),
      Map.entry("Or/LONG",
          new double[] {9.835, 8.65, 10.288, 8.973, -0.015, -1.303, 0.07, -1.245}),
      Map.entry("Quarter",
          new double[] {39.449, 56.757, 38.805, 57.202, 5.872, 7.437, 5.912, 7.427}),
      Map.entry("SubDays",
          new double[] {11.698, 14.655, 12.414, 15.165, 1.552, 1.737, 1.587, 1.744}),
      Map.entry("ThursdayOf",
          new double[] {117.661, 124.034, 117.422, 124.42, 16.536, 16.862, 16.503, 16.859}),
      Map.entry("TruncDate/MONTH",
          new double[] {24.073, 28.822, 23.654, 29.598, 3.951, 4.952, 3.999, 4.941}),
      Map.entry("TruncDate/QUARTER",
          new double[] {214.984, 245.463, 214.003, 247.764, 29.798, 31.478, 29.823, 31.487}),
      Map.entry("TruncDate/YEAR",
          new double[] {107.09, 125.785, 107.414, 128.626, 14.695, 15.481, 14.794, 15.494}),
      Map.entry("TruncDateDynamic",
          new double[] {417.169, 463.916, 416.399, 466.037, 57.897, 61.344, 57.986, 61.328}),
      Map.entry("WeekDay",
          new double[] {110.072, 110.444, 110.202, 110.546, 14.813, 14.909, 14.83, 14.917}),
      Map.entry("WeekOfYear",
          new double[] {126.624, 115.363, 127.033, 118.211, 17.714, 12.955, 17.71, 12.957}),
      Map.entry("WidenLane",
          new double[] {33.755, -10.478, 74.972, 28.427, 1.198, 1.749, 1.268, 1.775}),
      Map.entry("Year",
          new double[] {29.421, 49.686, 29.448, 52.814, 4.14, 3.721, 4.107, 3.717}),
      Map.entry("fixed/INT",
          new double[] {83.263, 48.697, 95.898, 60.531, 0.064, -0.768, 0.135, -0.772}),
      Map.entry("fixed/LONG",
          new double[] {86.514, 51.537, 98.282, 63.963, -0.152, -0.669, -0.059, -0.681}),
      Map.entry("out/INT",
          new double[] {24.285, 21.478, 26.524, 23.777, 1.173, 1.564, 1.131, 1.555}),
      Map.entry("out/LONG",
          new double[] {23.27, 30.191, 25.299, 32.191, 1.174, 0.958, 1.055, 0.945}),
      Map.entry("out/cond/INT",
          new double[] {18.709, 27.516, 18.677, 26.461, -0.37, -1.916, -0.304, -1.692}),
      Map.entry("out/cond/LONG",
          new double[] {18.154, 26.068, 16.171, 25.603, -0.455, -1.741, -0.217, -1.138}),
      Map.entry("prefix",
          new double[] {259.261, 273.19, 259.51, 271.738, 27.963, 31.019, 28.006, 31.028}),
      Map.entry("prefix/load",
          new double[] {40.104, -5.27, 44.148, -4.018, 0.02, -2.71, 0.028, -2.713}),
      Map.entry("prefix/month",
          new double[] {17.19, -6.352, 17.495, -4.802, 2.216, -2.092, 2.128, -2.085}));
}
