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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * Holds {@link VarkaMathPortFlag}, the table of the math ports, to the options registry, to the
 * ports and to the sources that keep a list of their own. It depends on no option's value, so the
 * option matrix leaves it out ({@code EXCLUDED} in {@code dev/varka_matrix.sh}).
 */
@VarkaSuite
public final class VarkaMathPortFlagSuite {

  private static final String TABLE_FILE = "VarkaMathPortFlag.java";
  private static final String PROBE = "dev/varka_canary/MathHostProbe.java";

  private static Path home() {
    return Path.of(System.getProperty("spark.test.home", "."));
  }

  private static String read(Path path) {
    try {
      return Files.readString(path, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  @DisplayName("every mathPort option but the dispatch is one port's, and sets that port alone")
  void oneConstantAPortFlag() {
    Set<String> registered = VarkaEmitOption.TABLE.stream()
        .map(VarkaEmitOption::name)
        .filter(n -> n.startsWith("mathPort") && !n.equals("mathPortDispatch"))
        .collect(Collectors.toCollection(TreeSet::new));
    List<String> tabled = Stream.of(VarkaMathPortFlag.values())
        .map(VarkaMathPortFlag::option).collect(Collectors.toList());
    assertEquals(registered, new TreeSet<>(tabled),
        "a math port's flag needs a constant of VarkaMathPortFlag, and a constant its flag");
    assertEquals(registered.size(), tabled.size(), "two constants name one option");
    var defaults = VarkaEmitOptions.DEFAULTS;
    for (var port : VarkaMathPortFlag.values()) {
      var flag = (VarkaEmitOption.Flag) VarkaEmitOption.named(port.option());
      assertEquals(flag.value(defaults), port.portFlagOn(defaults), port.name());
      var flipped = flag.with(defaults, !flag.value(defaults));
      for (var other : VarkaMathPortFlag.values()) {
        if (other == port) {
          assertNotEquals(other.portFlagOn(defaults), other.portFlagOn(flipped),
              port.option() + " does not reach " + other);
        } else {
          assertEquals(other.portFlagOn(defaults), other.portFlagOn(flipped),
              port.option() + " reaches " + other + " too");
        }
      }
    }
  }

  @Test
  @DisplayName("a port's flag is read through the table alone, and in the math family alone")
  void thePortAccessorsHaveOneReader() {
    List<Pattern> accessors = Stream.of(VarkaMathPortFlag.values())
        .map(p -> Pattern.compile(Pattern.quote("." + p.option() + "()")))
        .collect(Collectors.toList());
    // The two files that declare the options set and render them; they read no port.
    Set<String> skipped =
        Set.of(TABLE_FILE, "VarkaEmitOptions.java", "VarkaEmitOption.java");
    var readers = new TreeSet<String>();
    // The options stay local to the math family (option-classes.tsv), so their reads through the
    // table do too: the class suite sees only the table's own file read them.
    var outsideFamily = new TreeSet<String>();
    var scanned = new ArrayList<Path>();
    for (String root : List.of("sql/catalyst/src/main", "sql/core/src/main",
        "sql/varka/engine/src/main")) {
      try (Stream<Path> walk = Files.walk(home().resolve(root))) {
        walk.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".scala"))
            .forEach(scanned::add);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    for (Path path : scanned) {
      String file = path.getFileName().toString();
      if (skipped.contains(file)) {
        continue;
      }
      String text = read(path);
      if (accessors.stream().anyMatch(a -> a.matcher(text).find())) {
        readers.add(file);
      }
      if (text.contains("portFlagOn") && !file.startsWith("VarkaMath")) {
        outsideFamily.add(file);
      }
    }
    assertTrue(scanned.stream().anyMatch(p -> p.endsWith(TABLE_FILE)),
        "the scan does not reach the table's own source");
    assertEquals(Set.of(), readers,
        "read a port's flag through VarkaMathPortFlag.portFlagOn, not its accessor");
    assertEquals(Set.of(), outsideFamily,
        "a port's flag read outside the math family makes its option global");
  }

  @Test
  @DisplayName("every port of one operand has a form in VarkaMathPort")
  void everyUnaryPortIsBuilt() {
    for (var port : VarkaMathPortFlag.values()) {
      MathFn fn = port.fn();
      if (fn != null && !fn.binary()) {
        assertEquals(port, VarkaMathPortFlag.of(fn).orElseThrow(), "two ports of " + fn);
        assertNotNull(new VarkaMathPort(new VarkaMathPort.Table())
            .of(fn, new ColumnRef(0, LaneType.DOUBLE)), fn.name());
      }
    }
  }

  /** The names in the probe's {@code FNS} array, in the order it lists them. */
  private static List<String> probeNames(String source) {
    var array = Pattern.compile("String\\[\\] FNS = \\{([^}]*)\\}").matcher(source);
    assertTrue(array.find(), PROBE + " declares no FNS array");
    return Pattern.compile("\"(\\w+)\"").matcher(array.group(1)).results()
        .map(r -> r.group(1)).collect(Collectors.toList());
  }

  /** The functions the probe must ask about: every per-lane call, and {@code hypot}. */
  private static Set<String> probed() {
    var out = new TreeSet<String>();
    for (MathFn fn : MathFn.values()) {
      if (fn.laneCall()) {
        out.add(fn.name().toLowerCase(Locale.ROOT));
      }
    }
    out.add("hypot");
    return out;
  }

  @Test
  @DisplayName("the host probe asks about every function that calls, and hypot")
  void theProbeListsEveryFunction() {
    String source = read(home().resolve(PROBE));
    assertEquals(probed(), new TreeSet<>(probeNames(source)), PROBE + ": FNS");
    // The check must see a name that goes: "asin" stays when "sin" is dropped.
    String dropped = source.replaceFirst("\"sin\", ", "");
    assertNotEquals(probed(), new TreeSet<>(probeNames(dropped)));
  }
}
