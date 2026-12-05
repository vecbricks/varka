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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
 * <p>The table is configuration-independent, so the option matrix runs it at the defaults only.
 */
@VarkaSuite
@Tag(VarkaSuite.PINS_DEFAULTS)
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
    for (String root : List.of("sql/catalyst/src/main", "sql/core/src/main", "sql/varka")) {
      Path dir = home().resolve(root);
      if (!Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> walk = Files.walk(dir)) {
        walk.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".scala"))
            .filter(Files::isRegularFile)
            .forEach(out::add);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    // The registry itself sets and renders the options; it is not a consumer of them.
    out.removeIf(p -> p.getFileName().toString().equals("VarkaEmitOptions.java")
        || p.getFileName().toString().equals("VarkaEmitOption.java"));
    return List.copyOf(out);
  }

  /** The main-source files holding a call of {@code token}, a file name each. */
  private static Set<String> filesWith(Path[] sources, String token) {
    String needle = "." + token;
    var out = new TreeSet<String>();
    for (Path p : sources) {
      String text;
      try {
        text = Files.readString(p, StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      if (text.contains(needle)) {
        out.add(p.getFileName().toString());
      }
    }
    return out;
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
        assertEquals(List.of(row.name() + "()"), row.tokens(), row.name()
            + ": a local option is read through its own accessor");
        for (String reader : row.readerFiles()) {
          assertTrue(reader.startsWith(row.family()), row.name() + ": " + reader
              + " is not in the " + row.family() + " family the row claims");
        }
        for (String node : row.nodes().split(",")) {
          assertTrue(irTypeExists(node), row.name() + ": " + node
              + " is not a node kind of VarkaVectorIR");
          assertTrue(mentionedBesideARead(row, node), row.name() + ": no reader of the row "
              + "mentions " + node + ", so its locality is not linked to the node kind");
        }
      } else {
        assertEquals("-", row.family(), row.name() + ": a global row names no family");
        assertEquals("-", row.nodes(), row.name() + ": a global row names no node kind");
      }
    }
  }

  /** Whether {@code VarkaVectorIR} declares {@code name} as a record, interface or enum. */
  private static boolean irTypeExists(String name) {
    String text;
    try {
      text = Files.readString(home().resolve(
          "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
              + "VarkaVectorIR.java"), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Pattern declaration = Pattern.compile(
        "\\b(?:record|interface|enum)\\s+" + Pattern.quote(name) + "\\b");
    return declaration.matcher(text).find();
  }

  /** Whether one of the row's readers mentions {@code node}, where it also reads the option. */
  private static boolean mentionedBesideARead(Row row, String node) {
    Pattern mention = Pattern.compile("\\b" + Pattern.quote(node) + "\\b");
    for (String reader : row.readerFiles()) {
      Path path = findSource(reader);
      if (path == null) {
        continue;
      }
      String text;
      try {
        text = Files.readString(path, StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      if (text.contains("." + row.name() + "()") && mention.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }

  /** The main source named {@code file}, or null when it is not under a main root. */
  private static Path findSource(String file) {
    for (String root : List.of("sql/catalyst/src/main", "sql/core/src/main", "sql/varka")) {
      Path dir = home().resolve(root);
      if (!Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> walk = Files.walk(dir)) {
        var found = walk.filter(p -> p.getFileName().toString().equals(file))
            .filter(Files::isRegularFile).findFirst();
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
    List<Row> locals = rows().stream().filter(Row::local)
        .sorted(Comparator.comparing(Row::name)).collect(Collectors.toList());
    assertFalse(locals.isEmpty(), "a table with no local option classifies nothing");
    for (Row row : locals) {
      for (String node : row.nodes().split(",")) {
        assertTrue(irTypeExists(node), row.name() + ": " + node + " is not an IR node kind");
        assertTrue(mentionedBesideARead(row, node),
            row.name() + ": " + node + " is not mentioned where the option is read");
      }
    }
  }
}
