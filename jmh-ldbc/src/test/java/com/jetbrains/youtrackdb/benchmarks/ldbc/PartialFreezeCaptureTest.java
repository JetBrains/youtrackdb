package com.jetbrains.youtrackdb.benchmarks.ldbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.tinkerpop.gremlin.structure.T;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PartialFreezeCaptureTest {
  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private static final PartialFreezeCapture.Key KEY = new PartialFreezeCapture.Key(
      "C/ic2", "slot-0", "native", PartialFreezeCapture.Regime.COLD);

  private static PartialFreezeCapture.Item item(PartialFreezeCapture.Key key,
      Map<String, PartialFreezeCapture.Value> feeds,
      List<?> answers, String failure) {
    return new PartialFreezeCapture.Item(key, feeds, PartialResultComparison.Order.SEQUENCE,
        answers.stream().map(PartialFreezeCapture.Value::of).toList(), "native",
        "translator disabled",
        new PartialFreezeCapture.Cache("abc", "new JVM", PartialFreezeCapture.Observation.BYPASS,
            "disabled"),
        new PartialFreezeCapture.Declaration(PartialFreezeCapture.Value.of(List.of("has", T.label)),
            Map.of("root:2", "declared-not-validated"), Map.of("root:1", "inside unit")),
        true, "baseline lacks label fix", failure);
  }

  private static PartialFreezeCapture.Capture capture(boolean complete,
      List<PartialFreezeCapture.Item> items) {
    return new PartialFreezeCapture.Capture(1, complete, Map.of("native", "abc", "baseline", "def"),
        Map.of("params", "a".repeat(64)), items);
  }

  private static PartialFreezeCapture.Item simple() {
    return item(KEY, Map.of("person", PartialFreezeCapture.Value.of(42L)), List.of(7L), "");
  }

  private Path path() {
    return folder.getRoot().toPath().resolve("capture.json");
  }

  @Test
  public void everyValueKindRoundTripsWithLiteralTypesAndLogicalKeys() throws Exception {
    var nullable = new LinkedHashMap<Object, Object>();
    nullable.put(T.id, null);
    nullable.put("nested", Arrays.asList(1, 2L, "3", null));
    List<?> rows = Arrays.asList(null, "text", true, 'x', (byte) 1, (short) 2, 3, 4L,
        1.25f, -0.0d, Float.NaN, Double.POSITIVE_INFINITY, new BigInteger("9007199254740993"),
        new BigDecimal("1.2300"), new Date(1234567890123L), T.label, nullable,
        new AbstractMap.SimpleImmutableEntry<>("k", null),
        new PartialResultComparison.ElementKey("edge", "knows", List.of(11L, 12L, 2)));
    var source =
        capture(true,
            List.of(item(KEY, Map.of("feed", PartialFreezeCapture.Value.of(rows)), rows, "")));
    PartialFreezeCapture.write(path(), source);
    var restored = PartialFreezeCapture.read(path());
    assertEquals(source, restored);
    var expected =
        new PartialResultComparison.Expected("literal", PartialResultComparison.Order.SEQUENCE,
            rows);
    PartialResultComparison.requireEqual(expected, restored.items().getFirst().expected().rows(),
        e -> {
          throw new AssertionError("Physical element must not occur");
        });
    PartialResultComparison.requireEqual(expected,
        (List<?>) restored.items().getFirst().feeds().get("feed").decode(), e -> null);
    assertTrue(Files.readString(path()).contains("\"type\":\"Long\",\"scalar\":\"4\""));
    assertEquals(new PartialFreezeCapture.Value("Integer", "3", List.of()),
        restored.items().getFirst().answers().get(6));
  }

  @Test
  public void restoredAnswersRejectTypeDateNullOrderAndMultiplicityDrift() throws Exception {
    List<?> rows = List.of(1L, new Date(1001), Map.of("present", "x"), List.of(1, 2), 1L);
    PartialFreezeCapture.write(path(), capture(true, List.of(item(KEY, Map.of(), rows, ""))));
    var expected = PartialFreezeCapture.read(path()).items().getFirst().expected();
    for (Object wrong : List.of(1, "1")) {
      assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(expected,
          List.of(wrong, new Date(1001), Map.of("present", "x"), List.of(1, 2), 1L), e -> null));
    }
    assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(expected,
        List.of(1L, new Date(1000), Map.of("present", "x"), List.of(1, 2), 1L), e -> null));
    var reversed = List.of(1L, List.of(1, 2), Map.of("present", "x"), new Date(1001), 1L);
    assertThrows(AssertionError.class,
        () -> PartialResultComparison.requireEqual(expected, reversed, e -> null));
    var multisetItem =
        new PartialFreezeCapture.Item(KEY, Map.of(), PartialResultComparison.Order.MULTISET,
            rows.stream().map(PartialFreezeCapture.Value::of).toList(), "native", "disabled",
            simple().cache(), simple().declaration(), false, "", "");
    PartialFreezeCapture.write(path(), capture(true, List.of(multisetItem)));
    var multiset = PartialFreezeCapture.read(path()).items().getFirst().expected();
    PartialResultComparison.requireEqual(multiset, reversed, e -> null);
    assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(multiset,
        rows.subList(0, 4), e -> null));
  }

  @Test
  public void unknownFieldsVersionsTruncationDuplicatesAndPartialFilesAreRefused()
      throws Exception {
    PartialFreezeCapture.write(path(), capture(true, List.of(simple())));
    String valid = Files.readString(path());
    for (String invalid : List.of(valid.replace("\"version\":1", "\"version\":2"),
        valid.replace("\"version\":1", "\"version\":1,\"extra\":0"),
        valid.replace("\"outcome\":", "\"unknownItemField\":0,\"outcome\":"),
        valid.replace("\"type\":\"Long\"", "\"type\":\"RID\""),
        valid.replace("\"complete\":true", "\"complete\":false"),
        valid.replace("\"version\":1", "\"version\":1,\"version\":1"),
        valid.replace("\"failure\":\"\"", "\"failure\":\"\" , \"unused\":null"),
        valid.replace("\"version\":1", "\"version\":1.5"),
        valid.replace("declared-not-validated", "validated"),
        valid.replace("\"revision\":\"abc\"", "\"revision\":\"wrong\""),
        valid.replace("\"bypassReason\":\"disabled\"", "\"bypassReason\":\"\""),
        valid.replace("\"differenceReason\":\"baseline lacks label fix\"",
            "\"differenceReason\":\"\""),
        valid.replace("a".repeat(64), "bad-hash"),
        valid.replace("\"regime\":\"COLD\"", "\"regime\":\"UNKNOWN\""),
        valid.substring(0, valid.length() - 1), valid + "{}",
        valid.replace("\"complete\":true,", ""))) {
      Files.writeString(path(), invalid);
      assertThrows(IOException.class, () -> PartialFreezeCapture.read(path()));
    }
    Files.writeString(path(),
        new ObjectMapper().writeValueAsString(capture(true, List.of(simple(), simple()))));
    assertThrows(IOException.class, () -> PartialFreezeCapture.read(path()));
  }

  @Test
  public void scalarTokensMustHaveTheirExactJsonTypes() throws Exception {
    PartialFreezeCapture.write(path(), capture(true, List.of(simple())));
    String valid = Files.readString(path());
    for (String invalid : List.of(
        valid.replace("\"complete\":true", "\"complete\":2"),
        valid.replace("\"complete\":true", "\"complete\":\"true\""),
        valid.replace("\"knownBaselineDifference\":true", "\"knownBaselineDifference\":1"),
        valid.replace("\"regime\":\"COLD\"", "\"regime\":0"),
        valid.replace("\"observed\":\"BYPASS\"", "\"observed\":2"),
        valid.replace("\"order\":\"SEQUENCE\"", "\"order\":0"),
        valid.replace("\"version\":1", "\"version\":\"1\""),
        valid.replace("\"scalar\":\"42\"", "\"scalar\":42"),
        valid.replace("\"scalar\":\"42\"", "\"scalar\":42.0"),
        valid.replace("\"scalar\":\"42\"", "\"scalar\":true"))) {
      assertFalse("Fixture must change", valid.equals(invalid));
      Files.writeString(path(), invalid);
      assertThrows(invalid, IOException.class, () -> PartialFreezeCapture.read(path()));
    }
  }

  @Test
  public void nullableValueFieldsMustBePresentEvenWhenTheirValueIsNull() throws Exception {
    PartialFreezeCapture.write(path(),
        capture(true, List.of(item(KEY, Map.of(), Arrays.asList((Object) null), ""))));
    String valid = Files.readString(path());
    for (String tag : List.of("list", "null")) {
      String invalid = valid.replace("\"type\":\"" + tag + "\",\"scalar\":null",
          "\"type\":\"" + tag + "\"");
      assertFalse("Fixture must change", valid.equals(invalid));
      Files.writeString(path(), invalid);
      assertThrows(tag, IOException.class, () -> PartialFreezeCapture.read(path()));
    }
    // Item text fields are non-null by contract, but their presence is also required.
    Files.writeString(path(),
        valid.replace("\"differenceReason\":\"baseline lacks label fix\",", ""));
    assertThrows(IOException.class, () -> PartialFreezeCapture.read(path()));
  }

  @Test
  public void absentAndNullMapValuesRemainDistinctAfterSerialization() throws Exception {
    var nullMap = new LinkedHashMap<String, Object>();
    nullMap.put("missing", null);
    PartialFreezeCapture.write(path(),
        capture(true, List.of(item(KEY, Map.of(), List.of(Map.of(), nullMap), ""))));
    var rows = PartialFreezeCapture.read(path()).items().getFirst().expected().rows();
    assertEquals(Map.of(), rows.get(0));
    assertEquals(nullMap, rows.get(1));
    assertFalse(((Map<?, ?>) rows.get(0)).containsKey("missing"));
    assertTrue(((Map<?, ?>) rows.get(1)).containsKey("missing"));
    assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(
        new PartialResultComparison.Expected("absent", PartialResultComparison.Order.SEQUENCE,
            List.of(rows.get(0))),
        List.of(rows.get(1)), e -> null));
  }

  @Test
  public void hitAndUncacheableBypassEvidenceRoundTrips() throws Exception {
    var base = simple();
    var items = new java.util.ArrayList<PartialFreezeCapture.Item>();
    for (var regime : List.of(PartialFreezeCapture.Regime.WARM,
        PartialFreezeCapture.Regime.UNCACHEABLE)) {
      var key = new PartialFreezeCapture.Key(KEY.identity(), KEY.binding(), KEY.arm(), regime);
      var cache = regime == PartialFreezeCapture.Regime.WARM
          ? new PartialFreezeCapture.Cache("abc", "retained", PartialFreezeCapture.Observation.HIT,
              "")
          : new PartialFreezeCapture.Cache("abc", "unsupported shape",
              PartialFreezeCapture.Observation.BYPASS, "uncacheable");
      items.add(new PartialFreezeCapture.Item(key, base.feeds(), base.order(), base.answers(),
          base.outcome(), base.reason(), cache, base.declaration(), false, "", ""));
    }
    var source = capture(true, items);
    PartialFreezeCapture.write(path(), source);
    assertEquals(source, PartialFreezeCapture.read(path()));
  }

  @Test
  public void publicWritePreservesOldBytesAndCleansTemporaryFileOnSerializationFailure()
      throws Exception {
    PartialFreezeCapture.write(path(), capture(true, List.of(simple())));
    byte[] before = Files.readAllBytes(path());
    // Validation uses LinkedHashMap.forEach. Jackson uses entrySet after opening its output.
    var feeds = new LinkedHashMap<String, PartialFreezeCapture.Value>() {
      @Override
      public Set<Map.Entry<String, PartialFreezeCapture.Value>> entrySet() {
        throw new IllegalStateException("injected serialization failure");
      }
    };
    feeds.put("person", PartialFreezeCapture.Value.of(42L));
    IOException failure = assertThrows(IOException.class, () -> PartialFreezeCapture.write(path(),
        capture(true, List.of(item(KEY, feeds, List.of(7L), "")))));
    assertTrue(failure.getMessage().contains("injected serialization failure"));
    assertTrue(Arrays.equals(before, Files.readAllBytes(path())));
    try (var files = Files.list(folder.getRoot().toPath())) {
      assertEquals(1L, files.count());
    }
  }

  @Test
  public void unsupportedValuesMalformedTagsAndMapKeyCollisionsFailClosed() {
    assertThrows(IllegalArgumentException.class, () -> PartialFreezeCapture.Value.of(new Object()));
    for (var value : List.of(new PartialFreezeCapture.Value("Boolean", "yes", List.of()),
        new PartialFreezeCapture.Value("null", null, List.of(PartialFreezeCapture.Value.of(1))),
        new PartialFreezeCapture.Value("Long", "x", List.of()),
        new PartialFreezeCapture.Value("entry", null, List.of()),
        new PartialFreezeCapture.Value("String", "x", List.of(PartialFreezeCapture.Value.of(1))),
        new PartialFreezeCapture.Value("unknown", "x", List.of()),
        new PartialFreezeCapture.Value("map", null, List.of(PartialFreezeCapture.Value.of("x"))))) {
      assertThrows(IllegalArgumentException.class, value::decode);
    }
    var entry = PartialFreezeCapture.Value.of(Map.entry("key", 1));
    assertThrows(IllegalArgumentException.class,
        () -> new PartialFreezeCapture.Value("map", null, List.of(entry, entry)).decode());
  }

  @Test
  public void atomicPublicationKeepsOldFileOrNoFileAfterSimulatedMidWriteFailure()
      throws Exception {
    for (boolean exists : List.of(false, true)) {
      if (exists) {
        PartialFreezeCapture.write(path(), capture(true, List.of(simple())));
      }
      byte[] before = exists ? Files.readAllBytes(path()) : null;
      assertThrows(IOException.class, () -> PartialFreezeCapture.publish(path(), temporary -> {
        Files.writeString(temporary, "{\"version\":1");
        throw new IOException("simulated disk failure");
      }));
      if (exists) {
        assertTrue(Arrays.equals(before, Files.readAllBytes(path())));
      } else {
        assertFalse(Files.exists(path()));
      }
      try (var files = Files.list(folder.getRoot().toPath())) {
        assertEquals(exists ? 1L : 0L, files.count());
      }
    }
    assertThrows(IllegalArgumentException.class,
        () -> PartialFreezeCapture.write(path(), capture(false, List.of(simple()))));
    assertTrue(PartialFreezeCapture.read(path()).complete());
  }

  @Test
  public void completeSmallInventoryNeedsEveryIdentitySlotArmFeedAndSuccessfulItem() {
    var baselineKey =
        new PartialFreezeCapture.Key("C/ic2", "slot-0", "baseline",
            PartialFreezeCapture.Regime.WARM);
    var base = simple();
    var baseline =
        new PartialFreezeCapture.Item(baselineKey, base.feeds(), base.order(), base.answers(),
            "native", "policy decline",
            new PartialFreezeCapture.Cache("def", "retained", PartialFreezeCapture.Observation.MISS,
                ""),
            base.declaration(), false, "", "");
    var inventory = List.of(new PartialFreezeCapture.Required(KEY, Set.of("person")),
        new PartialFreezeCapture.Required(baselineKey, Set.of("person")));
    assertEquals(0,
        PartialFreezeCapture.check(capture(true, List.of(base, baseline)), inventory).exitCode());
    var missing = PartialFreezeCapture.check(capture(true, List.of(base)), inventory);
    assertEquals(1, missing.exitCode());
    assertEquals(List.of("Missing identity/binding/arm/regime " + baselineKey,
        "Missing binding " + baselineKey + ": person"), missing.problems());
    for (var key : List.of(
        new PartialFreezeCapture.Key("A/other", "slot-0", "native", KEY.regime()),
        new PartialFreezeCapture.Key(KEY.identity(), "slot-1", "native", KEY.regime()),
        new PartialFreezeCapture.Key(KEY.identity(), KEY.binding(), "native",
            PartialFreezeCapture.Regime.WARM))) {
      var result = PartialFreezeCapture.check(capture(true, List.of(base)),
          List.of(new PartialFreezeCapture.Required(key, Set.of())));
      assertEquals(1, result.exitCode());
      assertEquals(List.of("Missing identity/binding/arm/regime " + key, "Unexpected item " + KEY),
          result.problems());
    }
    for (var c : List.of(capture(false, List.of(base)), capture(true, List.of()),
        capture(true, List.of(item(KEY, Map.of(), List.of(), ""))),
        capture(true, List.of(item(KEY, base.feeds(), List.of(), "arm failed"))))) {
      assertEquals(1, PartialFreezeCapture.check(c, List.of(inventory.getFirst())).exitCode());
    }
    assertEquals(List.of("Missing binding " + KEY + ": person"),
        PartialFreezeCapture.check(capture(true, List.of(item(KEY, Map.of(), List.of(), ""))),
            List.of(inventory.getFirst())).problems());
    assertEquals(1, PartialFreezeCapture.check(capture(true, List.of(base)), List.of()).exitCode());
    var allMissing = PartialFreezeCapture.check(capture(true, List.of(base)),
        List.of(new PartialFreezeCapture.Required(baselineKey, Set.of("person", "date"))));
    assertEquals(Set.of("Missing identity/binding/arm/regime " + baselineKey,
        "Missing binding " + baselineKey + ": person", "Missing binding " + baselineKey + ": date",
        "Unexpected item " + KEY), Set.copyOf(allMissing.problems()));
    var empty = PartialFreezeCapture.check(capture(false, List.of()), inventory);
    assertTrue(empty.problems().stream().anyMatch(s -> s.contains("baseline")));
    assertTrue(empty.problems().stream().anyMatch(s -> s.contains("native")));
    assertEquals(1, empty.exitCode());
  }
}
