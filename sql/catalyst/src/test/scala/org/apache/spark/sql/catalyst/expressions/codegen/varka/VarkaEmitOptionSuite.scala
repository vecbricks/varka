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

package org.apache.spark.sql.catalyst.expressions.codegen.varka

import scala.jdk.CollectionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOption.Reason

/**
 * The options table (`VarkaEmitOption.TABLE`) against the record it describes: one entry per
 * component in declaration order, the defaults it builds, the renderings `canonical()` makes from
 * it, and the reasons it records.
 */
class VarkaEmitOptionSuite extends SparkFunSuite with VarkaTestWatchdog {

  private val table = VarkaEmitOption.TABLE.asScala.toSeq

  test("the table names every option of the record once, in declaration order") {
    val components = classOf[VarkaEmitOptions].getRecordComponents.map(_.getName).toSeq
    assert(table.map(_.name) === components)
  }

  test("the defaults hold every option at its table default") {
    val d = VarkaEmitOptions.DEFAULTS
    for (option <- table) {
      option match {
        case f: VarkaEmitOption.Flag => assert(f.value(d) === f.defaultValue, f.name)
        case c: VarkaEmitOption.Count => assert(c.value(d) === c.defaultValue, c.name)
        case ch: VarkaEmitOption.Choice[_] => assert(ch.value(d) === ch.defaultValue, ch.name)
      }
    }
    assert(d.canonical() === "" && d.isDefault)
  }

  test("each entry reads and sets the record component it is named for, and no other") {
    // The defaults test above reads each option with its own entry's getter, so an entry wired
    // to another component's getter and setter would pass it. Here every entry moves one value
    // off its default and the record's own accessors say which component moved.
    val d = VarkaEmitOptions.DEFAULTS
    val components = classOf[VarkaEmitOptions].getRecordComponents.toSeq
    def values(o: VarkaEmitOptions): Seq[AnyRef] = components.map(_.getAccessor.invoke(o))
    for (option <- table) {
      val (moved, readBack) = option match {
        case f: VarkaEmitOption.Flag =>
          val v = f.`with`(d, !f.defaultValue)
          (v, f.value(v) == !f.defaultValue)
        case c: VarkaEmitOption.Count =>
          // A power of two away from the default: valid for every count, the lanes included.
          val target = if (c.defaultValue == 2) 4 else 2
          val v = c.`with`(d, target)
          (v, c.value(v) == target)
        case ch: VarkaEmitOption.Choice[_] =>
          val index = (ch.constants.indexOf(ch.defaultValue) + 1) % ch.constants.size
          val v = ch.withIndex(d, index)
          (v, ch.value(v) == ch.constants.get(index))
      }
      val changed = components.zip(values(d).zip(values(moved)))
        .collect { case (component, (before, after)) if before != after => component.getName }
      assert(changed === Seq(option.name), option.name)
      assert(readBack, s"${option.name}: the entry's getter does not read what its setter set")
    }
  }

  test("the defaults and their rendering never load the table") {
    // Linking the table's method references costs a fresh JVM about 17 ms, so DEFAULTS is
    // written out rather than built from the table. A class loader of its own shows whether
    // initialising the record and rendering its defaults pulled the table in after all.
    val loader = new VarkaEmitOptionSuite.Isolated(getClass.getClassLoader)
    // Reading DEFAULTS initialises the record.
    val record = loader.loadClass(classOf[VarkaEmitOptions].getName)
    val defaults = record.getField("DEFAULTS").get(null)
    assert(record.getMethod("canonical").invoke(defaults) === "")
    assert(!loader.loaded(classOf[VarkaEmitOption].getName))
  }

  test("canonical renders the positional options, then the tags that show") {
    // The renderings variants have always had: the 26 options that predate the tags by
    // position, then a tag for each later option on the values its entry names - so a flag on
    // by default still shows (`predictGrouping`, `planSize`, `elideUnreadLocals`), and one off
    // its default shows its opposite (`noRangeSets`).
    val positional = "opts(4|400|false|true|true|true|true|true|true|true|true|true|true|0|" +
      "SUBTRACT|MAGIC|MAGIC|-1|false|false|true|true|false|true|false|8000"
    val onByDefault = "|predictGrouping|elideUnreadLocals|planSize"
    val noCse = VarkaEmitOptions.DEFAULTS.withCse(false)
      .withGroupBudget(4).withFusedCeiling(400)
    assert(noCse.canonical() === positional + onByDefault + ")")
    assert(noCse.withRangeSets(false).withCallSiteBudget(7).canonical() ===
      positional + "|noRangeSets|callSites=7" + onByDefault + ")")
  }

  test("the reasons the table records") {
    def reasonOf(name: String): Reason = VarkaEmitOption.named(name).reason
    for (name <- Seq(
      "misdescribeAdd",
      "misdescribeWordLiveness",
      "misdescribeDriverBytes",
      "forceResidualAt",
      "misdescribeRollback",
      "dropStackMaps",
      "misdescribeDataBytes",
      "dropDecimalBound",
      "floatingFault",
      "intervalFault")) {
      assert(reasonOf(name) === Reason.FAULT_INJECTOR, name)
    }
    for (name <- Seq(
      "division",
      "useAVX",
      "decimalAbsLanewise",
      "decimalLoad",
      "decimalCheckShuffleFree",
      "decimalIntLane",
      "decimalWideMulLow",
      "decimalSignWord",
      "tableLookup")) {
      assert(reasonOf(name) === Reason.MACHINE, name)
    }
    for (name <- Seq("checkIntOverflow", "guardDayProducers")) {
      assert(reasonOf(name) === Reason.PRICED_CHECK, name)
    }
    // The main loop's step (VARKA-383): an answer-neutral reference arm, drawn in general.
    assert(reasonOf("uncountedMainLoop") === Reason.REFERENCE)
    assert(VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named("uncountedMainLoop")))
    assert(VarkaEmitOptions.DEFAULTS.withUncountedMainLoop(true).canonical()
      .endsWith("|uncountedMainLoop)"))
    // The scalar strip of per-lane calls (VARKA-784): the same kind of reference arm.
    assert(reasonOf("stripCalls") === Reason.REFERENCE)
    assert(VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named("stripCalls")))
    assert(VarkaEmitOptions.DEFAULTS.stripCalls)
    assert(!VarkaEmitOptions.DEFAULTS.canonical().contains("laneCalls"))
    assert(VarkaEmitOptions.DEFAULTS.withStripCalls(false).canonical().endsWith("|laneCalls)"))
    // The form of a long division (VARKA-699): drawn in general, as the general long draws hold
    // divisions, and the default, which the level and the lanes resolve, renders nothing.
    assert(reasonOf("longDivide") === Reason.MACHINE)
    assert(VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named("longDivide")))
    assert(!VarkaEmitOptions.DEFAULTS.canonical().contains("longDivide"))
    // The body of a copy of long columns (VARKA-699): drawn in general, as a draw can be one.
    assert(reasonOf("nanosForm") === Reason.MACHINE)
    assert(VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named("nanosForm")))
    assert(!VarkaEmitOptions.DEFAULTS.canonical().contains("nanosForm"))
    // A checked int multiply's tree (VARKA-95): the compiler's choice, silent at the default.
    assert(!VarkaEmitOptions.DEFAULTS.canonical().contains("checkedIntMultiply"))
    // A field of the clock as divisions (VARKA-879): named where it is chosen, and only there.
    assert(!VarkaEmitOptions.DEFAULTS.canonical().contains("clockDivisions"))
    assert(VarkaEmitOptions.DEFAULTS.withClockTurns(false).canonical().contains("clockDivisions"))
    assert(table.filter(_.reason == Reason.KNOB).map(_.name) ===
      Seq(
        "groupBudget",
        "fusedCeiling",
        "lanesOverride",
        "methodByteBudget",
        "callSiteBudget",
        "heavyGroupOutputs",
        "maxChainDepth"))
    assert(table.filter(_.reason == Reason.DIAGNOSTIC).map(_.name) === Seq("exactRefusalStatus"))
    assert(table.filter(_.reason == Reason.MISCOMPILED).map(_.name) === Seq("fromLongMasks"))
    // The one sanctioned departure from Spark's answers, off by default and not drawn: the
    // fuzzer's and the matrix's oracles compare bit for bit (VARKA-345.md 2.6, 10.1).
    assert(table.filter(_.reason == Reason.CONTRACT).map(_.name) === Seq("mathUlpContract"))
    assert(!VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named("mathUlpContract")))
    assert(!VarkaEmitOptions.DEFAULTS.mathUlpContract())
    assert(VarkaEmitOptions.DEFAULTS.withMathUlpContract(true).canonical()
      .endsWith("|ulpContract)"))
    assert(Reason.values.filterNot(_.drawn).toSet ===
      Set(Reason.FAULT_INJECTOR, Reason.MISCOMPILED, Reason.CONTRACT))
    // These options change only a shape holding one node kind, so the general draws and the
    // steering leave them out whatever their reason (VARKA-157); the option matrix runs those
    // whose node the compiler builds and the decimal load's forms (VarkaMatrixRuns). The port
    // flags are read where the compiler builds the function's MathUnary or MathBinary.
    assert(table.filter(o => VarkaEmitOption.readOnlyBy(o).isPresent)
      .map(o => o.name -> VarkaEmitOption.readOnlyBy(o).get) ===
      Seq(
        "decimalAbsLanewise" -> classOf[VarkaLeafNodes.DecimalColumn],
        "decimalStore" -> classOf[VarkaDecimalNodes.WidenDecimal],
        "wideConversionForm" -> classOf[VarkaConversionNodes.ConvertLane],
        "roundToOddByShifts" -> classOf[VarkaConversionNodes.ConvertLane],
        "narrowConversionForm" -> classOf[VarkaConversionNodes.ConvertLane],
        "decimalRemainderTwoLane" -> classOf[VarkaDivisionNodes.PairRemainder],
        "decimalLoad" -> classOf[VarkaLeafNodes.DecimalColumn],
        "decimalCheckShuffleFree" -> classOf[VarkaLeafNodes.DecimalColumn],
        "decimalIntLane" -> classOf[VarkaLeafNodes.DecimalColumn],
        "mathPortSinh" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortCosh" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortTanh" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortExp" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortExpm1" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortLog" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortLog10" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortLog1p" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortPow" -> classOf[VarkaMathNodes.MathBinary],
        "mathPortAsin" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortAcos" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortAtan" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortAtan2" -> classOf[VarkaMathNodes.MathBinary],
        "mathPortHypot" -> classOf[VarkaMathNodes.MathBinary],
        "mathPortDispatch" -> classOf[VarkaMathNodes.MathUnary],
        "decimalWideMulLow" -> classOf[VarkaDecimalNodes.WideMul],
        "decimalSignWord" -> classOf[VarkaDecimalNodes.WideMul],
        "tableLookup" -> classOf[VarkaMathNodes.TableLookup],
        "checkedIntMultiply" -> classOf[VarkaIntNodes.IntArith],
        "clockTurns" -> classOf[VarkaDivisionNodes.ClockField],
        "mathPortSin" -> classOf[VarkaMathNodes.MathUnary],
        "mathPortCos" -> classOf[VarkaMathNodes.MathUnary],
        "zoneForm" -> classOf[VarkaVectorIR.Zoned],
        "zoneStep" -> classOf[VarkaVectorIR.Zoned],
        "zoneIndex" -> classOf[VarkaVectorIR.Zoned],
        "zoneStepMask" -> classOf[VarkaVectorIR.Zoned],
        "materializeZoneLocal" -> classOf[VarkaVectorIR.Zoned]))
    for (name <- Seq(
      "decimalAbsLanewise",
      "decimalStore",
      "wideConversionForm",
      "roundToOddByShifts",
      "narrowConversionForm",
      "decimalRemainderTwoLane",
      "decimalLoad",
      "decimalCheckShuffleFree",
      "decimalIntLane",
      "mathPortSinh",
      "mathPortCosh",
      "mathPortTanh",
      "mathPortExp",
      "mathPortExpm1",
      "mathPortLog",
      "mathPortLog10",
      "mathPortLog1p",
      "mathPortPow",
      "mathPortAsin",
      "mathPortAcos",
      "mathPortAtan",
      "mathPortAtan2",
      "mathPortHypot",
      "mathPortDispatch",
      "mathPortSin",
      "mathPortCos",
      "decimalWideMulLow",
      "decimalSignWord",
      "tableLookup",
      "checkedIntMultiply",
      "clockTurns",
      "zoneForm",
      "zoneStep",
      "zoneIndex",
      "zoneStepMask",
      "materializeZoneLocal")) {
      assert(reasonOf(name) === Reason.MACHINE, name)
      assert(!VarkaEmitOption.drawnInGeneral(VarkaEmitOption.named(name)), name)
    }
    // The matrix runs every option of the zone nodes, which a field of a TIMESTAMP compiles to
    // in a time zone whose offset changes (VARKA-657).
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("zone")) ===
      Seq(
        "zoneForm=ONE",
        "zoneForm=STEPS_2",
        "zoneForm=STEPS_8",
        "zoneForm=TABLE",
        "zoneStep=MASKED_ADD",
        "zoneIndex=SPILL",
        "zoneStepMask=false"))
    assert(VarkaMatrixRuns.configurations().contains("materializeZoneLocal=true"))
    // The other tree of a checked int multiply (VARKA-95).
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("checkedInt")) ===
      Seq("checkedIntMultiply=LONG_TREE"))
    // The other form of a field of the clock (VARKA-879).
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("clockTurns")) ===
      Seq("clockTurns=false"))
    // And both forms of a long division (VARKA-699), one of which the default is at a width.
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("longDivide")) ===
      Seq("longDivide=CORRECTED", "longDivide=HALF_FIRST"))
    // And the two forms of a copy of long columns that are not the default (VARKA-699).
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("nanosForm")) ===
      Seq("nanosForm=SCALAR", "nanosForm=AUTO"))
    // The matrix runs an option of a node the compiler builds end to end (VARKA-157 157b): the
    // decimal store's, whose node every decimal output's root is, and the decimal load's forms,
    // which every kernel over a 64-bit decimal column reads (VARKA-347).
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("decimal")) ===
      Seq(
        "decimalStore=SELECT_FROM",
        "decimalLoad=COMPRESS",
        "decimalLoad=SELECT_FROM",
        "decimalCheckShuffleFree=true",
        "decimalIntLane=true",
        "decimalWideMulLow=MULVL",
        "decimalSignWord=NEG_LSHR",
        "decimalSignWord=BLEND"))
    // And the built ports, whose call node is every such row's (VARKA-357 357b2, 357b5;
    // VARKA-358, VARKA-345 2.1); off by default but asin, acos, atan, atan2, hypot, sin and cos
    // (VARKA-357.md 12.6, rows 747 to 751 and 774d), their tags keeping the defaults' rendering
    // empty.
    assert(VarkaMatrixRuns.configurations().asScala.filter(_.startsWith("mathPort")) ===
      Seq(
        "mathPortSinh=true",
        "mathPortCosh=true",
        "mathPortTanh=true",
        "mathPortExp=true",
        "mathPortExpm1=true",
        "mathPortLog=true",
        "mathPortLog10=true",
        "mathPortLog1p=true",
        "mathPortPow=true",
        "mathPortAsin=false",
        "mathPortAcos=false",
        "mathPortAtan=false",
        "mathPortAtan2=false",
        "mathPortHypot=false",
        "mathPortDispatch=true",
        "mathPortSin=false",
        "mathPortCos=false"))
    assert(!VarkaEmitOptions.DEFAULTS.mathPortSinh())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortCosh())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortTanh())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortExp())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortExpm1())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortLog())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortLog10())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortLog1p())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortPow())
    assert(VarkaEmitOptions.DEFAULTS.mathPortAsin())
    assert(VarkaEmitOptions.DEFAULTS.mathPortAcos())
    assert(VarkaEmitOptions.DEFAULTS.mathPortAtan())
    assert(VarkaEmitOptions.DEFAULTS.mathPortAtan2())
    assert(VarkaEmitOptions.DEFAULTS.mathPortHypot())
    assert(!VarkaEmitOptions.DEFAULTS.mathPortDispatch())
    assert(VarkaEmitOptions.DEFAULTS.mathPortSin())
    assert(VarkaEmitOptions.DEFAULTS.mathPortCos())
    assert(VarkaEmitOptions.DEFAULTS.withMathPortSinh(true).canonical().endsWith("|portSinh)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortCosh(true).canonical().endsWith("|portCosh)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortTanh(true).canonical().endsWith("|portTanh)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortExp(true).canonical().endsWith("|portExp)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortExpm1(true).canonical().endsWith("|portExpm1)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortLog(true).canonical().endsWith("|portLog)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortLog10(true).canonical().endsWith("|portLog10)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortLog1p(true).canonical().endsWith("|portLog1p)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortPow(true).canonical().endsWith("|portPow)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortAsin(false).canonical().endsWith("|noPortAsin)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortAcos(false).canonical().endsWith("|noPortAcos)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortAtan(false).canonical().endsWith("|noPortAtan)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortAtan2(false).canonical().endsWith("|noPortAtan2)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortHypot(false).canonical().endsWith("|noPortHypot)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortDispatch(true).canonical()
      .endsWith("|portDispatch)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortSin(false).canonical().endsWith("|noPortSin)"))
    assert(VarkaEmitOptions.DEFAULTS.withMathPortCos(false).canonical().endsWith("|noPortCos)"))
  }

  test("an option is found by name, and an enum constant by its name or not at all") {
    def withDivision(constant: String): VarkaEmitOptions =
      VarkaEmitOption.named("division") match {
        case choice: VarkaEmitOption.Choice[_] =>
          choice.withNamed(VarkaEmitOptions.DEFAULTS, constant)
        case other => fail(s"division is not a choice: $other")
      }
    assert(withDivision("DOUBLE_DIV").division === VarkaEmitOptions.Division.DOUBLE_DIV)
    val unknown = intercept[IllegalArgumentException](withDivision("FAST"))
    assert(unknown.getMessage.contains("division has no constant FAST"))
    intercept[IllegalArgumentException](VarkaEmitOption.named("noSuchOption"))
  }

  test("every option the fuzzer may draw has values to draw, and no fault injector does") {
    for (option <- table) {
      option match {
        case c: VarkaEmitOption.Count if c.reason != Reason.FAULT_INJECTOR =>
          assert(!c.fuzzDraws.isEmpty, c.name)
        case c: VarkaEmitOption.Count => assert(c.fuzzDraws.isEmpty, c.name)
        case _ =>
      }
    }
  }
}

private object VarkaEmitOptionSuite {

  /** Loads the Varka codegen classes afresh, everything else from `parent`. */
  final class Isolated(parent: ClassLoader) extends ClassLoader(parent) {
    private val prefix = classOf[VarkaEmitOptions].getPackageName + "."

    def loaded(name: String): Boolean = findLoadedClass(name) != null

    override def loadClass(name: String, resolve: Boolean): Class[_] =
      getClassLoadingLock(name).synchronized {
        if (!name.startsWith(prefix)) {
          super.loadClass(name, resolve)
        } else {
          Option(findLoadedClass(name)).getOrElse {
            val in = getParent.getResourceAsStream(name.replace('.', '/') + ".class")
            val bytes = try in.readAllBytes() finally in.close()
            defineClass(name, bytes, 0, bytes.length)
          }
        }
      }
  }
}
