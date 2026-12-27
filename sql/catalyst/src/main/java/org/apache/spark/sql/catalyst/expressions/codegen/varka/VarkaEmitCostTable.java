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
          new double[] {10.555, 12.73, 11.156, 13.142, 1.407, 1.318, 1.422, 1.319}),
      Map.entry("AddMonths",
          new double[] {626.34, 707.156, 629.898, 713.276, 80.691, 83.428, 80.766, 83.421}),
      Map.entry("And/INT",
          new double[] {-6.916, 12.602, -6.037, 12.835, -1.896, -0.776, -1.833, -0.793}),
      Map.entry("And/LONG",
          new double[] {9.268, 15.093, 9.636, 15.32, -0.103, -1.236, -0.04, -1.214}),
      Map.entry("BitCount/INT",
          new double[] {23.577, 22.478, 23.319, 22.534, 3.985, 3.839, 3.993, 3.844}),
      Map.entry("BitCount/LONG",
          new double[] {7.259, 4.462, 7.319, 4.505, 1.033, 1.005, 1.012, 1.004}),
      Map.entry("BitOp/AND/INT",
          new double[] {14.537, 1.67, 15.197, 1.559, 1.444, 1.186, 1.514, 1.199}),
      Map.entry("BitOp/AND/LONG",
          new double[] {13.173, 18.444, 13.436, 18.502, 1.301, 1.026, 1.351, 1.02}),
      Map.entry("BitOp/OR/INT",
          new double[] {9.666, 14.04, 9.642, 14.802, 1.179, 1.927, 1.234, 1.934}),
      Map.entry("BitOp/OR/LONG",
          new double[] {10.051, 12.216, 9.957, 12.313, 1.057, 0.926, 1.052, 0.927}),
      Map.entry("BitOp/SHL/INT",
          new double[] {7.138, 6.633, 7.211, 6.754, 0.699, 1.027, 0.657, 1.024}),
      Map.entry("BitOp/SHL/LONG",
          new double[] {11.218, 8.74, 11.431, 8.691, 1.088, 1.137, 1.075, 1.135}),
      Map.entry("BitOp/SHR/INT",
          new double[] {9.439, 15.926, 9.367, 16.475, 1.097, 1.587, 1.054, 1.581}),
      Map.entry("BitOp/SHR/LONG",
          new double[] {11.015, 11.71, 11.004, 11.704, 1.188, 0.753, 1.189, 0.758}),
      Map.entry("BitOp/USHR/INT",
          new double[] {8.212, 0.098, 8.376, 0.003, 0.926, 1.246, 0.951, 1.246}),
      Map.entry("BitOp/USHR/LONG",
          new double[] {10.917, 6.816, 11.101, 6.814, 1.135, 1.023, 1.108, 1.02}),
      Map.entry("BitOp/XOR/INT",
          new double[] {11.242, 4.189, 11.245, 3.961, 1.244, 1.452, 1.239, 1.447}),
      Map.entry("BitOp/XOR/LONG",
          new double[] {10.704, 12.711, 10.828, 12.648, 1.261, 1.063, 1.232, 1.062}),
      Map.entry("BoundedDivide",
          new double[] {14.93, 17.45, 15.091, 17.7, 2.042, 2.326, 2.063, 2.336}),
      Map.entry("ColumnRef/INT",
          new double[] {18.428, 90.774, 20.372, 94.404, 0.779, 0.96, 0.735, 0.959}),
      Map.entry("ColumnRef/LONG",
          new double[] {20.908, 104.087, 23.101, 106.272, 0.836, 0.588, 0.811, 0.586}),
      Map.entry("Compare/EQ/INT",
          new double[] {25.84, 39.844, 26.331, 39.513, 2.222, 1.894, 2.245, 1.939}),
      Map.entry("Compare/EQ/LONG",
          new double[] {15.163, 49.416, 15.883, 49.476, 1.263, 2.229, 1.278, 2.232}),
      Map.entry("Compare/GE/INT",
          new double[] {23.919, 46.809, 24.584, 46.797, 1.979, 2.559, 2.182, 2.644}),
      Map.entry("Compare/GE/LONG",
          new double[] {15.359, 51.455, 15.539, 51.46, 1.262, 2.701, 1.26, 2.716}),
      Map.entry("Compare/GT/INT",
          new double[] {20.163, 53.023, 20.87, 53.796, 1.41, 2.312, 1.529, 2.37}),
      Map.entry("Compare/GT/LONG",
          new double[] {15, 47.267, 15.913, 47.235, 1.206, 2.728, 1.23, 2.718}),
      Map.entry("Compare/LE/INT",
          new double[] {17.966, 52.321, 18.137, 52.69, 1.23, 2.646, 1.271, 2.69}),
      Map.entry("Compare/LE/LONG",
          new double[] {12.741, 52.579, 13.284, 52.636, 1.173, 2.354, 1.232, 2.357}),
      Map.entry("Compare/LT/INT",
          new double[] {24.179, 46.607, 25.094, 47.131, 1.996, 2.165, 2.166, 2.244}),
      Map.entry("Compare/LT/LONG",
          new double[] {15.265, 49.311, 16.049, 49.361, 1.217, 2.493, 1.26, 2.495}),
      Map.entry("ConstDivide/INT/neg",
          new double[] {108.132, 107.341, 108.37, 107.352, 11.989, 11.897, 11.999, 11.897}),
      Map.entry("ConstDivide/INT/pos",
          new double[] {106.402, 98.544, 106.697, 98.365, 11.169, 10.546, 11.19, 10.546}),
      Map.entry("ConstDivide/LONG/neg",
          new double[] {31.564, 22.495, 31.291, 22.387, 2.907, 3.176, 2.877, 3.169}),
      Map.entry("ConstDivide/LONG/pos",
          new double[] {32.179, 21.926, 32.584, 22.027, 2.989, 3.014, 3.053, 3.02}),
      Map.entry("DateDiff",
          new double[] {7.016, 6.944, 7.037, 7.029, 1.152, 1.282, 1.127, 1.273}),
      Map.entry("DayOfMonth",
          new double[] {22.923, 38.725, 22.601, 39.112, 3.916, 5.081, 3.959, 5.067}),
      Map.entry("DayOfWeek",
          new double[] {116.86, 115.587, 116.951, 115.795, 16.204, 15.725, 16.21, 15.732}),
      Map.entry("DayOfWeekIso",
          new double[] {114.734, 116.827, 114.594, 116.913, 15.937, 15.821, 15.9, 15.818}),
      Map.entry("DayOfYear",
          new double[] {99.328, 118.449, 99.46, 121.233, 13.309, 12.533, 13.319, 12.532}),
      Map.entry("Greatest/INT",
          new double[] {6.294, 90.663, 6.379, 91.565, 0.909, 3.5, 0.924, 3.503}),
      Map.entry("Greatest/LONG",
          new double[] {4.986, 79.146, 5.248, 79.183, 0.95, 3.325, 1.022, 3.335}),
      Map.entry("GuardedDay",
          new double[] {44.215, 73.365, 49.175, 78.691, 2.009, 1.961, 2.007, 1.964}),
      Map.entry("GuardedRange/INT",
          new double[] {45.473, 76.186, 50.636, 81.651, 2.146, 2.294, 2.137, 2.292}),
      Map.entry("GuardedRange/LONG",
          new double[] {42.167, 60.639, 47.342, 65.735, 2.021, 2.151, 2.016, 2.156}),
      Map.entry("IfElse/INT",
          new double[] {1.216, 70.807, 0.943, 72.35, 0.489, 0.084, 0.426, 0.022}),
      Map.entry("IfElse/LONG",
          new double[] {7.874, 52.876, 7.913, 52.889, 1.05, 0.259, 1.123, 0.257}),
      Map.entry("InRanges",
          new double[] {78.218, 99.62, 79.099, 99.587, 2.571, 4.146, 2.643, 4.193}),
      Map.entry("IntArith/ADD/FAIL/INT",
          new double[] {68.79, 99.851, 75.111, 105.637, 5.297, 5.566, 5.539, 5.582}),
      Map.entry("IntArith/ADD/FAIL/LONG",
          new double[] {61.106, 93.157, 66.366, 98.256, 4.984, 5.04, 5.059, 5.05}),
      Map.entry("IntArith/ADD/NULL/INT",
          new double[] {0, 111.611, 0, 113.761, 0, 5.615, 0, 5.615}),
      Map.entry("IntArith/ADD/NULL/LONG",
          new double[] {0, 92.84, 0, 92.936, 0, 5.061, 0, 5.068}),
      Map.entry("IntArith/ADD/WRAP/INT",
          new double[] {5.463, -3.313, 5.362, -3.442, 1.009, 1.234, 1.092, 1.241}),
      Map.entry("IntArith/ADD/WRAP/LONG",
          new double[] {5.013, 10.546, 4.965, 10.468, 1.072, 1.103, 1.086, 1.103}),
      Map.entry("IntArith/MUL/WRAP/INT",
          new double[] {6.132, 11.288, 6.657, 11.742, 1.369, 1.805, 1.446, 1.812}),
      Map.entry("IntArith/MUL/WRAP/LONG",
          new double[] {6.242, 7.717, 6.361, 7.707, 1.085, 1.262, 1.107, 1.264}),
      Map.entry("IntArith/SUB/FAIL/INT",
          new double[] {62.527, 99.456, 67.217, 104.783, 5.296, 5.234, 5.254, 5.217}),
      Map.entry("IntArith/SUB/FAIL/LONG",
          new double[] {62.261, 87.972, 67.289, 92.986, 4.993, 5.44, 5.019, 5.439}),
      Map.entry("IntArith/SUB/NULL/INT",
          new double[] {0, 102.525, 0, 104.06, 0, 5.261, 0, 5.275}),
      Map.entry("IntArith/SUB/NULL/LONG",
          new double[] {0, 92.357, 0, 92.36, 0, 5.487, 0, 5.488}),
      Map.entry("IntArith/SUB/WRAP/INT",
          new double[] {5.228, 7.483, 5.312, 7.539, 1.241, 1.165, 1.324, 1.183}),
      Map.entry("IntArith/SUB/WRAP/LONG",
          new double[] {5.405, 7.652, 5.705, 7.658, 1.133, 1.014, 1.18, 1.023}),
      Map.entry("IntNeg/FAIL/INT",
          new double[] {33.415, 57.286, 38.415, 62.376, 2.087, 1.655, 2.091, 1.653}),
      Map.entry("IntNeg/FAIL/LONG",
          new double[] {30.335, 49.272, 35.711, 54.33, 2.023, 1.836, 2.057, 1.841}),
      Map.entry("IntNeg/WRAP/INT",
          new double[] {4.686, 4.872, 4.461, 4.789, 0.931, 0.897, 0.9, 0.891}),
      Map.entry("IntNeg/WRAP/LONG",
          new double[] {4.323, 3.267, 4.454, 3.3, 0.866, 1.147, 0.843, 1.148}),
      Map.entry("IsNotNull/INT",
          new double[] {-21.78, 27.843, -31.703, 25.209, -2.334, 0.592, -2.392, 0.548}),
      Map.entry("IsNotNull/LONG",
          new double[] {5.095, 27.873, 1.026, 26.73, -0.054, 1.128, -0.206, 1.079}),
      Map.entry("IsNotNull/cond/INT",
          new double[] {-54.348, 10.298, -56.858, 10.267, -6.006, -0.13, -6.161, -0.081}),
      Map.entry("IsNotNull/cond/LONG",
          new double[] {-18.038, 13.954, -20.943, 13.795, -2.178, -0.255, -2.355, -0.274}),
      Map.entry("LastDay",
          new double[] {220.583, 259.973, 220.663, 262.934, 31.085, 33.289, 31.081, 33.278}),
      Map.entry("Least/INT",
          new double[] {7.23, 88.108, 7.56, 88.688, 1.188, 3.129, 1.277, 3.14}),
      Map.entry("Least/LONG",
          new double[] {5.764, 80.058, 6.107, 80.13, 1.058, 3.265, 1.134, 3.271}),
      Map.entry("LiteralSlot/INT",
          new double[] {8.551, 8.734, 7.267, 8.073, 0.998, 1.379, 1.049, 1.398}),
      Map.entry("LiteralSlot/LONG",
          new double[] {13.714, 5.3, 13.197, 5.236, 1.317, 2.027, 1.46, 2.073}),
      Map.entry("MakeDate/ansi",
          new double[] {465.806, 532.249, 471.07, 538.608, 52.969, 53.271, 52.966, 53.283}),
      Map.entry("MakeDate/null",
          new double[] {0, 539.929, 0, 546.245, 0, 54.259, 0, 54.276}),
      Map.entry("Month",
          new double[] {19.069, 40.73, 18.716, 41.168, 2.524, 4.478, 2.596, 4.481}),
      Map.entry("NarrowLane",
          new double[] {32.032, 31.331, 29.281, 29.025, 1.101, 2.028, 1.087, 2.023}),
      Map.entry("NextDay",
          new double[] {103.462, 102.91, 103.691, 102.847, 14.946, 15.35, 14.983, 15.357}),
      Map.entry("Not/INT",
          new double[] {14.168, 2.133, 14.288, 2.548, 0.972, 0.143, 1.008, 0.128}),
      Map.entry("Not/LONG",
          new double[] {8.346, 9.93, 8.463, 9.886, 0.117, 0.133, 0.02, 0.109}),
      Map.entry("Or/INT",
          new double[] {11.862, 12.447, 11.683, 13.08, 0.901, -0.681, 0.841, -0.661}),
      Map.entry("Or/LONG",
          new double[] {9.835, 8.734, 10.288, 9.058, -0.015, -1.303, 0.07, -1.245}),
      Map.entry("Quarter",
          new double[] {39.449, 56.705, 38.805, 57.149, 5.872, 7.437, 5.912, 7.427}),
      Map.entry("SubDays",
          new double[] {11.698, 14.651, 12.414, 15.162, 1.552, 1.737, 1.587, 1.744}),
      Map.entry("ThursdayOf",
          new double[] {117.661, 124.044, 117.422, 124.43, 16.536, 16.862, 16.503, 16.859}),
      Map.entry("TruncDate/MONTH",
          new double[] {24.073, 28.833, 23.654, 29.609, 3.951, 4.952, 3.999, 4.941}),
      Map.entry("TruncDate/QUARTER",
          new double[] {214.984, 245.451, 214.003, 247.752, 29.798, 31.478, 29.823, 31.487}),
      Map.entry("TruncDate/YEAR",
          new double[] {107.09, 125.595, 107.414, 128.436, 14.695, 15.481, 14.794, 15.494}),
      Map.entry("TruncDateDynamic",
          new double[] {417.169, 463.901, 416.399, 466.022, 57.897, 61.344, 57.986, 61.328}),
      Map.entry("WeekDay",
          new double[] {110.072, 110.458, 110.202, 110.56, 14.813, 14.909, 14.83, 14.917}),
      Map.entry("WeekOfYear",
          new double[] {126.624, 115.35, 127.033, 118.198, 17.714, 12.955, 17.71, 12.957}),
      Map.entry("WidenLane",
          new double[] {33.755, -10.499, 74.972, 28.405, 1.198, 1.749, 1.268, 1.775}),
      Map.entry("Year",
          new double[] {29.421, 49.675, 29.448, 52.804, 4.14, 3.721, 4.107, 3.717}),
      Map.entry("fixed/INT",
          new double[] {83.263, 48.685, 95.898, 60.518, 0.064, -0.768, 0.135, -0.772}),
      Map.entry("fixed/LONG",
          new double[] {86.514, 51.555, 98.282, 63.981, -0.152, -0.669, -0.059, -0.681}),
      Map.entry("out/INT",
          new double[] {24.285, 21.487, 26.524, 23.786, 1.173, 1.564, 1.131, 1.555}),
      Map.entry("out/LONG",
          new double[] {23.27, 30.181, 25.299, 32.181, 1.174, 0.958, 1.055, 0.945}),
      Map.entry("out/cond/INT",
          new double[] {18.709, 27.589, 18.677, 26.533, -0.37, -1.916, -0.304, -1.692}),
      Map.entry("out/cond/LONG",
          new double[] {18.154, 26.22, 16.171, 25.754, -0.455, -1.741, -0.217, -1.138}),
      Map.entry("prefix",
          new double[] {259.261, 273.191, 259.51, 271.738, 27.963, 31.019, 28.006, 31.028}),
      Map.entry("prefix/load",
          new double[] {40.104, -5.273, 44.148, -4.021, 0.02, -2.71, 0.028, -2.713}),
      Map.entry("prefix/month",
          new double[] {17.19, -6.34, 17.495, -4.79, 2.216, -2.092, 2.128, -2.085}));
}
