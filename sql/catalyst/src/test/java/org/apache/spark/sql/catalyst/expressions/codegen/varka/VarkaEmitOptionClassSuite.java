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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * Holds {@code sql/varka/matrix/option-classes.tsv} to the option registry and to the emitter's
 * source (VARKA-721): one row per option of {@link VarkaEmitOption#TABLE}, each marked
 * <em>local</em> - the emitter reads it only in one expression family's lowering, for a node kind
 * only that family builds, so a change in another family cannot reach it - or <em>global</em>,
 * read by shared emission machinery or by a shared node kind, so a matrix filter may never drop
 * its configuration.
 *
 * <p>The file is the one a matrix filter reads (row 720's step 2), so its claims are checked
 * here rather than trusted: every row's reader files are exactly the main-source files that
 * contain the read, a local row's readers are all in its family and its node kind exists and is
 * mentioned beside the read, and a row claiming an unread option is global is checked against
 * the source that nothing reads it. An option added to the registry without a row fails the
 * first test; a read moved into a file the row does not name fails the second.
 *
 * <p>The table is configuration-independent, so the option matrix leaves the suite out
 * ({@code EXCLUDED} in {@code dev/varka_matrix.sh}); the gate runs every suite.
 */
@VarkaSuite
public final class VarkaEmitOptionClassSuite {

  /** The committed table, relative to {@code spark.test.home}. */
  static final String PATH = "sql/varka/matrix/option-classes.tsv";

  /** One row of the table. */
  record Row(String name, String scope, String family, String nodes, String read,
      String readers, String reason) {
    boolean local() {
      return scope.equals("local");
    }

    /** The files that read it, parsed; empty for a row that says nothing reads it. */
    Set<String> readerFiles() {
      if (readers.equals("-")) {
        return Set.of();
      }
      return new TreeSet<>(List.of(readers.split(",")));
    }

    /** The accessor or method call sites that consume it; empty for an unread option. */
    List<String> tokens() {
      return read.equals("-") ? List.of() : List.of(read.split(","));
    }
  }

  private static Path home() {
    return Path.of(System.getProperty("spark.test.home", "."));
  }

  /** The table's rows, in file order. */
  private static List<Row> rows() {
    Path file = home().resolve(PATH);
    List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var out = new ArrayList<Row>();
    for (String line : lines) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      String[] f = line.split("\t", -1);
      if (f.length != 7) {
        fail(PATH + ": a row needs seven tab-separated fields, got '" + line + "'");
      }
      out.add(new Row(f[0], f[1], f[2], f[3], f[4], f[5], f[6]));
    }
    return List.copyOf(out);
  }

  /** The main sources the read scan covers, by file name, read once. */
  private static List<Path> mainSources() {
    List<Path> out = new ArrayList<>();
    for (String root : List.of("sql/catalyst", "sql/core", "sql/varka")) {
      Path dir = home().resolve(root);
      if (!Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> walk = Files.walk(dir)) {
        walk.filter(VarkaEmitOptionClassSuite::isMainSource).forEach(out::add);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    // The registry itself sets and renders the options; it is not a consumer of them.
    out.removeIf(p -> p.getFileName().toString().equals("VarkaEmitOptions.java")
        || p.getFileName().toString().equals("VarkaEmitOption.java"));
    return List.copyOf(out);
  }

  /**
   * Whether {@code p} is a main-tree Java or Scala source, so that a test, a stub or a copy
   * under {@code plans/} cannot be taken for an emitter read (VARKA-721's review: the tree
   * holds a second {@code Lane.java} under {@code results/VARKA-604/stubs}).
   */
  private static boolean isMainSource(Path p) {
    String s = p.toString().replace('\\', '/');
    return s.contains("/src/main/") && (s.endsWith(".java") || s.endsWith(".scala"));
  }

  /** The main-source files holding a call of {@code token}, a file name each. */
  private static Set<String> filesWith(Path[] sources, String token) {
    return filesContaining(sources, "." + token);
  }

  /**
   * The main-source files containing {@code text}, a file name each. A text bounded by Java
   * identifier characters must match as a whole token; otherwise it keeps substring matching
   * ({@link #tokenPattern}).
   */
  private static Set<String> filesContaining(Path[] sources, String text) {
    Pattern token = tokenPattern(text);
    var out = new TreeSet<String>();
    for (Path p : sources) {
      String source;
      try {
        source = Files.readString(p, StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      if (token.matcher(source).find()) {
        out.add(p.getFileName().toString());
      }
    }
    return out;
  }

  /**
   * Whether {@code source} contains {@code text} as a whole token: a Java identifier character
   * at either end of the text must not continue into another, so the construct selector
   * {@code MathFn.ATAN} does not match the builder of {@code MathFn.ATAN2} (VARKA-758). A text
   * whose first or last character is not an identifier character keeps plain-substring
   * matching, which the {@code .accessor()} read tokens rely on.
   */
  private static boolean containsToken(String source, String text) {
    return tokenPattern(text).matcher(source).find();
  }

  /**
   * The pattern {@link #containsToken} matches with, or a pattern matching nothing when
   * {@code text} is empty, which a malformed table cell can produce.
   */
  private static Pattern tokenPattern(String text) {
    if (text.isEmpty()) {
      return Pattern.compile("(?!)");
    }
    String lead = isWordChar(text.charAt(0)) ? "(?<![\\w$])" : "";
    String trail = isWordChar(text.charAt(text.length() - 1)) ? "(?![\\w$])" : "";
    return Pattern.compile(lead + Pattern.quote(text) + trail);
  }

  /** Whether {@code c} can continue a Java identifier, so a token boundary is needed. */
  private static boolean isWordChar(char c) {
    return c == '_' || c == '$' || (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z')
        || (c >= 'a' && c <= 'z');
  }

  /** The file names of the rows' readers for the table test, for readable failures. */
  private static String joined(Set<String> files) {
    return files.stream().sorted().collect(Collectors.joining(", "));
  }

  @Test
  @DisplayName("the table names every option of the registry once, in the registry's order")
  void coversTheRegistryOnceInOrder() {
    List<String> registered = VarkaEmitOption.TABLE.stream()
        .map(VarkaEmitOption::name).collect(Collectors.toList());
    List<String> listed = rows().stream().map(Row::name).collect(Collectors.toList());
    assertEquals(registered, listed,
        PATH + " must hold one row per option of VarkaEmitOption.TABLE, in its order: an option "
            + "added to the registry fails here until it is classified");
    assertEquals(Set.copyOf(listed).size(), listed.size(), PATH + " lists an option twice");
  }

  @Test
  @DisplayName("every row's scope, and the locality a local row claims, hold against the source")
  void claimsHoldAgainstTheSource() {
    Path[] sources = mainSources().toArray(Path[]::new);
    List<Row> rows = rows();
    for (Row row : rows) {
      assertFalse(row.reason().isBlank(), row.name() + ": a row needs its reason");
      assertTrue(row.scope().equals("local") || row.scope().equals("global"), row.name()
          + ": the scope is local or global, not '" + row.scope() + "'");
      if (row.read().equals("-")) {
        // Nothing reads the option: an uncertain option is global, and the claim that nothing
        // reads it is checked rather than assumed.
        assertEquals("global", row.scope(), row.name()
            + ": an option no code reads is uncertain, and an uncertain option is global");
        assertTrue(row.readerFiles().isEmpty(), row.name() + ": an unread row names no readers");
        assertTrue(filesWith(sources, row.name() + "()").isEmpty(),
            row.name() + ": the row says nothing reads it, but " + joined(
                filesWith(sources, row.name() + "()")) + " does");
        continue;
      }
      if (row.name().equals("useAVX")) {
        // The one option the emitter reads through a predicate of the record, convertsFallBack()
        // or levelUnknown(), rather than through its accessor: the row names both.
        assertEquals(List.of("convertsFallBack()", "levelUnknown()"), row.tokens(),
            "useAVX is read through convertsFallBack() and levelUnknown()");
      } else {
        assertTrue(row.tokens().contains(row.name() + "()"), row.name()
            + ": the read must name its own accessor, not a sibling option's");
      }
      Set<String> expected = new TreeSet<>();
      for (String token : row.tokens()) {
        expected.addAll(filesWith(sources, token));
      }
      assertEquals(expected, row.readerFiles(), row.name()
          + ": the emitter's reads are in " + joined(expected) + ", the table names "
          + joined(row.readerFiles())
          + " - a read that moved fails here, and a local option read outside its family "
          + "fails until it is reclassified");
      if (row.local()) {
        assertTrue(!row.family().equals("-") && !row.nodes().equals("-"), row.name()
            + ": a local row names the family and the node kind that make it local");
        for (String reader : row.readerFiles()) {
          assertTrue(reader.startsWith(row.family()), row.name() + ": " + reader
              + " is not in the " + row.family() + " family the row claims");
        }
        List<String> nodeKinds = nodeKinds(row);
        assertFalse(nodeKinds.isEmpty(), row.name() + ": a local row names a node kind");
        for (String node : nodeKinds) {
          assertTrue(irTypeExists(node), row.name() + ": " + node
              + " is not a node kind of VarkaVectorIR");
          assertTrue(mentionedBesideARead(row, node, sources), row.name()
              + ": no reader or caller of the reading method mentions " + node
              + ", so its locality is not linked to the node kind");
        }
        assertBuildersAreInFamily(row, sources);
      } else {
        assertEquals("-", row.family(), row.name() + ": a global row names no family");
        assertEquals("-", row.nodes(), row.name() + ": a global row names no node kind");
      }
    }
  }

  /**
   * The row's {@code nodes} column as IR type names: its entries without the {@code !} prefix,
   * which marks a construct selector such as {@code MathFn.SINH} rather than a node kind.
   */
  private static List<String> nodeKinds(Row row) {
    return List.of(row.nodes().split(",")).stream()
        .filter(n -> !n.startsWith("!")).collect(Collectors.toList());
  }

  /**
   * The main sources that declare the IR's node types: the IR and each family's holder
   * ({@code Varka<Family>Nodes.java}).
   */
  private static List<Path> irSources() {
    Path dir = home().resolve(
        "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka");
    try (var files = Files.list(dir)) {
      return files
          .filter(p -> p.getFileName().toString().matches("Varka(VectorIR|\\w+Nodes)\\.java"))
          .sorted()
          .collect(Collectors.toList());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Holds the second half of the local definition: a node kind only that family builds. Every
   * main-source file that constructs the kind (the files that declare the IR's nodes aside)
   * must be in the row's family, or a change outside the family can build the node the option
   * changes - the {@code wideConversionForm} defect that made this row. A {@code !} entry names
   * the construct itself, for a node kind whose other functions are built elsewhere
   * ({@code MathFn.SINH} selects one function's {@code MathUnary}).
   */
  private static void assertBuildersAreInFamily(Row row, Path[] sources) {
    List<String> constructs = new ArrayList<>();
    List<String> selectors = List.of(row.nodes().split(",")).stream()
        .filter(n -> n.startsWith("!")).map(n -> n.substring(1)).collect(Collectors.toList());
    if (selectors.isEmpty()) {
      for (String node : nodeKinds(row)) {
        constructs.add("new " + node + "(");
        for (Path declaring : irSources()) {
          String stem = declaring.getFileName().toString().replace(".java", "");
          constructs.add("new " + stem + "." + node + "(");
        }
        constructs.add(node + "::new");
      }
    } else {
      constructs.addAll(selectors);
    }
    Set<String> builders = new TreeSet<>();
    for (String construct : constructs) {
      builders.addAll(filesContaining(sources, construct));
    }
    // The IR's closed-set copy of a node, not a compiler-family builder.
    irSources().forEach(p -> builders.remove(p.getFileName().toString()));
    assertFalse(builders.isEmpty(), row.name()
        + ": no main-source builder of its node kind is found");
    for (String builder : builders) {
      assertTrue(builder.startsWith(row.family()), row.name() + ": " + builder
          + " builds the node kind but is not in the " + row.family() + " family, so the "
          + "option is not local to it");
    }
  }

  /**
   * Whether the IR or a family's holder declares {@code name} as a record, interface or enum.
   */
  private static boolean irTypeExists(String name) {
    Pattern declaration = Pattern.compile(
        "\\b(?:record|interface|enum)\\s+" + Pattern.quote(name) + "\\b");
    return irSources().stream().anyMatch(p -> declaration.matcher(read(p)).find());
  }

  /**
   * Whether the node kind is linked to the read: a reader file mentions it, or a main source
   * that mentions it also calls the method the read is in. The second arm covers a helper such
   * as {@code VarkaChronoLowering.emitFloorMod7}, which reads the option for a node whose
   * dispatch is at its callers in {@code VarkaVectorWalk}.
   */
  private static boolean mentionedBesideARead(Row row, String node, Path[] sources) {
    Pattern mention = Pattern.compile("\\b" + Pattern.quote(node) + "\\b");
    String read = "." + row.name() + "()";
    for (String reader : row.readerFiles()) {
      Path path = findSource(reader);
      if (path == null) {
        continue;
      }
      String text = read(path);
      if (text.contains(read) && mention.matcher(text).find()) {
        return true;
      }
    }
    Set<String> methods = readingMethods(row);
    for (Path path : sources) {
      String text = read(path);
      if (!mention.matcher(text).find()) {
        continue;
      }
      for (String method : methods) {
        if (text.contains(method + "(")) {
          return true;
        }
      }
    }
    return false;
  }

  /** The names of the methods the row's reads sit in. */
  private static Set<String> readingMethods(Row row) {
    // A method declaration starts at two spaces in this tree; a control statement or a
    // continuation at four or more does not match.
    Pattern method = Pattern.compile(
        "^  (?!if\\b|for\\b|while\\b|switch\\b|return\\b|case\\b|new\\b|catch\\b)"
            + "[A-Za-z@].*?\\b([A-Za-z_$][\\w$]*)\\s*\\(");
    String read = "." + row.name() + "()";
    var out = new TreeSet<String>();
    for (String reader : row.readerFiles()) {
      Path path = findSource(reader);
      if (path == null) {
        continue;
      }
      List<String> lines;
      try {
        lines = Files.readAllLines(path, StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      for (int i = 0; i < lines.size(); i++) {
        if (!lines.get(i).contains(read)) {
          continue;
        }
        for (int j = i; j >= 0; j--) {
          var m = method.matcher(lines.get(j));
          if (m.find()) {
            out.add(m.group(1));
            break;
          }
        }
      }
    }
    return out;
  }

  /** The text of a source file. */
  private static String read(Path path) {
    try {
      return Files.readString(path, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The main source named {@code file}, or null when it is not under a main root. */
  private static Path findSource(String file) {
    for (String root : List.of("sql/catalyst", "sql/core", "sql/varka")) {
      Path dir = home().resolve(root);
      if (!Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> walk = Files.walk(dir)) {
        var found = walk.filter(VarkaEmitOptionClassSuite::isMainSource)
            .filter(p -> p.getFileName().toString().equals(file)).findFirst();
        if (found.isPresent()) {
          return found.get();
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return null;
  }

  @Test
  @DisplayName("a local entry names a real node kind and a reader that handles it")
  void localEntriesNameTheirNodeKind() {
    Path[] sources = mainSources().toArray(Path[]::new);
    List<Row> locals = rows().stream().filter(Row::local)
        .sorted(Comparator.comparing(Row::name)).collect(Collectors.toList());
    assertFalse(locals.isEmpty(), "a table with no local option classifies nothing");
    for (Row row : locals) {
      for (String node : nodeKinds(row)) {
        assertTrue(irTypeExists(node), row.name() + ": " + node + " is not an IR node kind");
        assertTrue(mentionedBesideARead(row, node, sources),
            row.name() + ": " + node + " is not mentioned where the option is read");
      }
    }
  }

  /**
   * The construct selectors of the table's {@code !MathFn.<name>} form select a function's node,
   * and must select that function alone. Every {@code MathFn} whose name is a prefix of another
   * is named: the shorter name must not select the longer one's builder, and each name must
   * still select its own (VARKA-758).
   */
  @Test
  @DisplayName("a MathFn selector selects its own function and no function whose name it prefixes")
  void constructSelectorsMatchWholeTokens() {
    List<List<String>> prefixed = List.of(
        List.of("MathFn.SIN", "MathFn.SINH"),
        List.of("MathFn.COS", "MathFn.COSH"),
        List.of("MathFn.TAN", "MathFn.TANH"),
        List.of("MathFn.ATAN", "MathFn.ATAN2"),
        List.of("MathFn.EXP", "MathFn.EXPM1"),
        List.of("MathFn.LOG", "MathFn.LOG10"),
        List.of("MathFn.LOG", "MathFn.LOG1P"));
    Set<String> named = new TreeSet<>();
    for (List<String> pair : prefixed) {
      named.add(pair.get(0) + " -> " + pair.get(1));
    }
    Set<String> derived = new TreeSet<>();
    for (MathFn shorter : MathFn.values()) {
      for (MathFn longer : MathFn.values()) {
        if (shorter != longer && longer.name().startsWith(shorter.name())) {
          derived.add("MathFn." + shorter.name() + " -> MathFn." + longer.name());
        }
      }
    }
    assertEquals(named, derived,
        "every MathFn whose name is a prefix of another must be named in this test");
    for (List<String> pair : prefixed) {
      String shorter = pair.get(0);
      String longer = pair.get(1);
      assertTrue(containsToken("new MathUnary(" + shorter + ", x)", shorter),
          shorter + " must select its own construct");
      assertFalse(containsToken("new MathBinary(" + longer + ", y, x)", shorter),
          shorter + " must not select " + longer);
      assertTrue(containsToken("new MathBinary(" + longer + ", y, x)", longer),
          longer + " must select its own construct");
    }
  }

  /**
   * A read token starts at a {@code .} and ends at a {@code )}, so {@link #containsToken} must
   * keep substring matching for it: {@code .mathPortSinh()} occurs inside
   * {@code opts.mathPortSinh()} and still stops at the longer {@code mathPortSinh2()}.
   */
  @Test
  @DisplayName("a read token keeps substring matching at non-identifier ends")
  void readTokensKeepSubstringMatching() {
    assertTrue(containsToken("opts.mathPortSinh()", ".mathPortSinh()"),
        "an accessor read token matches inside a longer expression");
    assertFalse(containsToken("x.mathPortSinh2()", ".mathPortSinh()"),
        "an accessor read token must not match a longer accessor's name");
  }

  /**
   * The engine's {@code atan} and {@code atan2} builders are two branches of two files: the
   * call is {@code VarkaMathCompiler}'s, the {@code ATAN2} node is {@code VarkaMathDomain}'s, and
   * the domain file holds no {@code MathFn.ATAN}. A substring match made the {@code mathPortAtan}
   * row's {@code !MathFn.ATAN} selector select the domain file too (VARKA-758).
   */
  @Test
  @DisplayName("the ATAN selector takes the atan call's builder and not the ATAN2 domain's")
  void atanSelectorDoesNotMatchTheAtan2Builder() {
    Path[] sources = mainSources().toArray(Path[]::new);
    Set<String> builders = filesContaining(sources, "MathFn.ATAN");
    assertTrue(builders.contains("VarkaMathCompiler.java"),
        "the atan call's builder is not selected: " + builders);
    assertFalse(builders.contains("VarkaMathDomain.java"),
        "VarkaMathDomain builds MathFn.ATAN2 and must not be selected by MathFn.ATAN: " + builders);
  }
}
