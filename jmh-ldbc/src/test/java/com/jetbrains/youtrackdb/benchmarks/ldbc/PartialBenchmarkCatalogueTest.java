package com.jetbrains.youtrackdb.benchmarks.ldbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PartialBenchmarkCatalogueTest {
  @Rule
  public TemporaryFolder temporary = TemporaryFolder.builder().assureDeletion().build();
  private static final String IDS =
      "0,2,8,10,14,15,17,18,20,25,26,30,32,34,38,40,41,42,44,45,50,55,"
          + "56,58,60,62,65,66,68,70,74,75,80,82,85,86,89,90,92,98,100,104,105,106,110,113,114,115,116,"
          + "120,122,128,130,134,135,137,138,140,145,146,150,152,154,158,160,161,162,164,165,170,175,"
          + "176,178,180,182,185,186,188,190,194,195,200,202,205,206,209,210,212,218,220,224,225,226,"
          + "230,233,234,235,236,240,242,248,250,254,255,257,258,260,265,266,270,272,274,278,280,281,"
          + "282,284,285,290,295,296,298";

  private static void membership(List<PartialBenchmarkCatalogue.Form> forms) {
    assertEquals(366, forms.size());
    for (String graph : List.of("n20000-skewed", "n20000-uniform", "n200000-skewed")) {
      assertEquals(IDS, forms.stream().filter(f -> f.graph().equals(graph))
          .map(f -> Integer.toString(f.definition().id())).collect(Collectors.joining(",")));
    }
  }

  // Check field sets and JSON kinds as well as values. Java long bindings may serialize wider
  // than the archive's small integer literals, but strings and floating numbers stay distinct.
  private static void fields(com.fasterxml.jackson.databind.JsonNode raw,
      com.fasterxml.jackson.databind.JsonNode parsed) {
    assertEquals(raw.getNodeType(), parsed.getNodeType());
    assertEquals(raw.size(), parsed.size());
    if (raw.isObject()) {
      var names = raw.fieldNames();
      while (names.hasNext()) {
        var name = names.next();
        assertTrue("Missing field " + name, parsed.has(name));
        fields(raw.get(name), parsed.get(name));
      }
    } else if (raw.isArray()) {
      for (int i = 0; i < raw.size(); i++) {
        fields(raw.get(i), parsed.get(i));
      }
    } else if (raw.isIntegralNumber()) {
      assertTrue(parsed.isIntegralNumber());
      assertEquals(raw.bigIntegerValue(), parsed.bigIntegerValue());
    } else {
      assertEquals(raw, parsed);
    }
  }

  @Test
  public void everyParsedFieldMatchesPinnedRawArchiveAndRejectsMembershipAndBindingDrift()
      throws Exception {
    var mapper = new ObjectMapper();
    var forms = PartialBenchmarkCatalogue.load();
    membership(forms);
    byte[] bytes;
    try (var input = getClass().getResourceAsStream("/partial-catalogue/generated-gate.json")) {
      bytes = input.readAllBytes();
    }
    var raw = mapper.readTree(bytes);
    fields(raw, mapper.valueToTree(forms));
    var changed = new ArrayList<>(forms);
    changed.removeFirst();
    assertThrows(AssertionError.class, () -> membership(changed));
    changed.add(changed.getFirst());
    assertThrows(AssertionError.class, () -> membership(changed));
    var drift = mapper.valueToTree(forms);
    ((com.fasterxml.jackson.databind.node.ObjectNode) drift.get(0).get("parameters").get(0))
        .put("endpointId", -1);
    assertThrows(AssertionError.class, () -> fields(raw, drift));
    for (var invalid : List.of(mapper.readTree("\"2057\""), mapper.readTree("2057.0"))) {
      var wrongType = mapper.valueToTree(forms);
      ((com.fasterxml.jackson.databind.node.ObjectNode) wrongType.get(0).get("parameters").get(0))
          .set("rootId", invalid);
      assertThrows(AssertionError.class, () -> fields(raw, wrongType));
    }
    bytes[bytes.length / 2] ^= 1;
    assertThrows(IllegalStateException.class, () -> PartialBenchmarkCatalogue.decode(bytes));
    assertThrows(UnsupportedOperationException.class, () -> forms.getFirst().parameters().clear());
    var previous =
        GeneratedDedupCatalogue.load().stream().filter(f -> !f.family().equals("bareLimit"))
            .map(f -> f.graph() + "/" + f.definition().id()).collect(Collectors.toSet());
    for (var f : forms) {
      assertFalse(previous.contains(f.graph() + "/" + f.definition().id()));
      assertTrue(f.archivedDecline() || f.archivedBypass());
      assertEquals(f.definition().terminal(), f.family());
      assertEquals(f.definition().hops().size(), f.definition().hopCount());
      assertEquals(List.of(0, 1, 2, 3, 4), f.parameters().stream()
          .map(GeneratedDedupCatalogue.Parameter::slot).toList());
    }
  }

  @Test
  public void bArchiveMembershipBindingsAndIdentityMultiplicityAreBytePinned() throws Exception {
    try (var provenance =
        getClass().getResourceAsStream("/partial-catalogue/where-gate-provenance.json")) {
      assertEquals("ef0d2a178721137c7ede531ca61b7a4cde3441bd73d571a4715e9924fec5fd85",
          java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
              .digest(provenance.readAllBytes())));
    }
    var forms = PartialBenchmarkCatalogue.loadWhere();
    assertEquals(32, forms.size());
    assertEquals(32,
        forms.stream().map(PartialBenchmarkCatalogue.WhereForm::identity).distinct().count());
    for (String variant : List.of("indexed", "no-index")) {
      var selected = forms.stream().filter(c -> c.variant().equals(variant)).toList();
      assertEquals(16, selected.size());
      assertEquals(variant.equals("indexed") ? 14 : 13,
          selected.stream().filter(PartialBenchmarkCatalogue.WhereForm::archivedBypass).count());
      assertEquals(Map.of("5", 4L, "H", 5L, "U2", 4L, "U1", 1L, "CONTROL", 1L, "LONG", 1L),
          selected.stream().collect(Collectors.groupingBy(PartialBenchmarkCatalogue.WhereForm::q,
              Collectors.counting())));
      assertEquals(List.of("e2@test", "e1@test", "e99998@test", "e0@test"), selected.stream()
          .filter(c -> c.q().equals("U2")).map(PartialBenchmarkCatalogue.WhereForm::email)
          .toList());
    }
    byte[] bytes;
    try (var input = getClass().getResourceAsStream("/partial-catalogue/where-gate.json")) {
      bytes = input.readAllBytes();
    }
    fields(new ObjectMapper().readTree(bytes), new ObjectMapper().valueToTree(forms));
    for (String changed : List.of(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
        .replace("e2@test", "e3@test"), "[]")) {
      assertThrows(IllegalStateException.class, () -> PartialBenchmarkCatalogue.decodeWhere(
          changed.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    assertThrows(UnsupportedOperationException.class, () -> forms.getFirst().expected().clear());
  }

  /** Every benchmark identity and actual accessor mapping is preserved, including all G6 forms. */
  @Test
  public void cMembershipAndBindingsMatchIndependentBenchmarkDeclarations() throws Exception {
    for (var entry : Map.of("ldbc-gate.json",
        "000bdf69a42e0db552dc4bbf661d154e7bb5485a0f5e35bfa24c490bd9881664",
        "ldbc-archive.json", "27bf9d8610a5fda5e69ab1ea5b0ee6e06be78c71d94e6894d82d3b790f360bae",
        "ldbc-provenance.json", "2983bb92493f28fcbfbfa1ddf283a61cefb7800b82eea3c5ea0c2a31ab10e5b5")
        .entrySet()) {
      try (var in = getClass().getResourceAsStream("/partial-catalogue/" + entry.getKey())) {
        assertEquals(entry.getValue(), java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())));
      }
    }
    var forms = PartialBenchmarkCatalogue.loadLdbc();
    assertEquals(50, forms.size());
    var benchmarks = java.util.Arrays.stream(LdbcGremlinTranslatorBenchmark.class.getMethods())
        .filter(m -> m.isAnnotationPresent(org.openjdk.jmh.annotations.Benchmark.class))
        .map(java.lang.reflect.Method::getName).collect(Collectors.toSet());
    // Develop keeps five rotating RID JMH methods outside the partial LDBC gate catalogue.
    var catalogueIds = forms.stream().filter(f -> !f.identity().startsWith("G7/"))
        .map(PartialBenchmarkCatalogue.LdbcForm::identity).collect(Collectors.toSet());
    var developRid = Set.of("gremlin_ridCount", "gremlin_ridValues", "gremlin_ridOrder",
        "gremlin_ridFirstNameCount", "gremlin_ridWorkFromCount");
    assertTrue(benchmarks.containsAll(developRid));
    // Partial page and hop measurements sit outside the gate catalogue, same as the RID methods.
    assertEquals(3, benchmarks.stream().filter(n -> n.startsWith("gremlin_partial_")).count());
    assertEquals(catalogueIds, benchmarks.stream()
        .filter(n -> !developRid.contains(n) && !n.startsWith("gremlin_partial_"))
        .collect(Collectors.toSet()));
    assertEquals(7, forms.stream().filter(f -> f.builder().startsWith("BulkingForm.")).count());
    var mappings =
        forms.stream().collect(Collectors.toMap(PartialBenchmarkCatalogue.LdbcForm::identity,
            PartialBenchmarkCatalogue.LdbcForm::arguments));
    assertEquals(List.of("state.ic2PersonId", "state.ic2MaxDate"),
        mappings.get("gremlin_ic2_friendsMessagesOrdered"));
    assertEquals(List.of("arm.ic2PersonId", "arm.ic2MaxDate"),
        mappings.get("gremlin_ic2_friendsMessagesOrderedLimit"));
    assertEquals(List.of("arm.ic9PersonId", "arm.ic9MaxDate"),
        mappings.get("gremlin_ic9_friendsMessagesOrdered"));
    assertEquals(List.of("arm.personId", "arm.placeName"),
        mappings.get("gremlin_friendsNotLocatedInPlace"));
    assertEquals(List.of("state.ic5PersonId", "state.ic5Date"), mappings.get("G7/fullIc5"));
    assertEquals(List.of("state.ic13Person1Id", "state.ic13Person2Id"),
        mappings.get("G7/knownEndVertex"));
    assertEquals(List.of("state.ic5PersonId"), mappings.get("G7/distinctForumCount"));
    assertEquals(List.of("state.ic5PersonId"), mappings.get("G7/distinctForumsWithModerator"));
    assertEquals(List.of("state.ic6PersonId"), mappings.get("G7/tagCounts"));
    assertEquals(List.of("arm.personId"), mappings.get("G7/mutualFriendCycle"));
    assertEquals(List.of("arm.ic2PersonId", "arm.ic2MaxDate"),
        mappings.get("G7/recentFriendMessages"));
    var archived = new ObjectMapper().readTree(getClass().getResourceAsStream(
        "/partial-catalogue/ldbc-archive.json"));
    assertEquals(430, archived.size());
    for (int fork = 0; fork < 2; fork++) {
      var ids = new java.util.HashSet<String>();
      for (var row : archived) {
        if (row.get("fork").asInt() == fork) {
          assertTrue(ids.add(row.get("case").asText()));
          assertTrue(row.has("query"));
          assertTrue(row.has("historicalRenderedResultSha256"));
        }
      }
      assertEquals(215, ids.size());
    }
  }

  // Independent literals transcribed from benchmark entry points, not catalogue arguments.
  private static final String MAPPINGS =
      """
          gremlin_bulkingWhereDuplicate|BulkingForm.DUPLICATE|arm.personId|true
          gremlin_bulkingWhereOneRow|BulkingForm.ONE_ROW|arm.messageId|true
          gremlin_bulkingWhereUnique|BulkingForm.UNIQUE|arm.personId|true
          gremlin_bulkingDuplicate|BulkingForm.DUPLICATE|arm.personId|false
          gremlin_bulkingOneRow|BulkingForm.ONE_ROW|arm.messageId|false
          gremlin_bulkingUnique|BulkingForm.UNIQUE|arm.personId|false
          gremlin_bulkingMostlyUnique|BulkingForm.MOSTLY_UNIQUE|arm.personId|false
          gremlin_knowsFirstNames|knowsFirstNames|arm.personId|false
          gremlin_knowsFirstNameCount|knowsFirstNameCount|arm.personId|false
          gremlin_knowsFirstNamesFolded|knowsFirstNamesFolded|arm.personId|false
          gremlin_is1_personCityProfile|is1PersonCityProfile|arm.personId|false
          gremlin_is2_personMessages|is2PersonMessages|arm.personId|false
          gremlin_is3_friendsWithNames|is3FriendsWithNames|arm.personId|false
          gremlin_is4_messageContent|is4MessageContent|arm.messageId|false
          gremlin_is5_messageCreator|is5MessageCreator|arm.messageId|false
          gremlin_is6_forumOfPost|is6ForumOfPost|arm.messageId|false
          gremlin_is7_repliesWithAuthors|is7RepliesWithAuthors|arm.messageId|false
          gremlin_ic1_friendsWithName|ic1FriendsWithName|state.ic1PersonId,state.ic1FirstName|false
          gremlin_ic2_friendsMessagesOrdered|ic2FriendsMessagesOrdered|state.ic2PersonId,state.ic2MaxDate|false
          gremlin_ic2_friendsMessagesOrderedLimit|ic2FriendsMessagesOrderedLimit|arm.ic2PersonId,arm.ic2MaxDate|false
          gremlin_ic3_friendsMessagesInCountry|ic3FriendsMessagesInCountry|state.ic3PersonId,state.ic3CountryX,state.ic3StartDate,state.ic3StartDate+2592000000|false
          gremlin_ic4_friendPostTags|ic4FriendPostTags|state.ic4PersonId,state.ic4StartDate,state.ic4StartDate+2592000000|false
          gremlin_ic5_friendPostForums|ic5FriendPostForums|state.ic5PersonId|false
          gremlin_ic6_friendPostTagCounts|ic6FriendPostTagCounts|state.ic6PersonId|false
          gremlin_ic7_likers|ic7Likers|state.ic7PersonId|false
          gremlin_ic8_recentRepliesOrdered|ic8RecentRepliesOrdered|state.ic8PersonId|false
          gremlin_ic9_friendsMessagesOrdered|ic9FriendsMessagesOrdered|arm.ic9PersonId,arm.ic9MaxDate|false
          gremlin_ic10_friendsOfFriendsInCity|ic10FriendsOfFriendsInCity|state.ic10PersonId|false
          gremlin_ic11_friendsCompaniesInCountry|ic11FriendsCompaniesInCountry|state.ic11PersonId,state.ic11CountryName|false
          gremlin_ic12_friendCommentPostTags|ic12FriendCommentPostTags|state.ic12PersonId|false
          gremlin_ic13_directKnowsCount|ic13DirectKnowsCount|state.ic13Person1Id,state.ic13Person2Id|false
          gremlin_twoHopKnows|twoHopKnows|arm.personId|false
          gremlin_knowsFilteredByFriendFirstName|knowsFilteredByFriendFirstName|arm.personId,state.ic1FirstName|false
          gremlin_threeHopKnowsExcludingIntermediate|threeHopKnowsExcludingIntermediate|arm.personId|false
          gremlin_knowsGroupCountByLastName|knowsGroupCountByLastName|arm.personId|false
          gremlin_friendsNotLocatedInPlace|friendsNotLocatedInPlace|arm.personId,arm.placeName|false
          gremlin_mutualFriendTriangle|mutualFriendTriangle|arm.personId|false
          gremlin_knowsOrderedPage|knowsOrderedPage|arm.personId|false
          gremlin_vertexByRid|personByRid|arm.personRid|false
          gremlin_is3_friendsWithDates|is3FriendsWithDates|arm.personId|false
          gremlin_is4_coalesceMessageContentDeclines|coalesceMessageContent|arm.messageId|false
          gremlin_is7_optionalFriendOfCreatorDeclines|optionalFriendOfCreator|arm.messageId|false
          gremlin_ic1_repeatKnowsToThreeHopsDeclines|repeatKnowsToThreeHops|arm.personId|false
          G7/recentFriendMessages|PartialTraversalShapes.recentFriendMessages|arm.ic2PersonId,arm.ic2MaxDate|false
          G7/distinctForumsWithModerator|PartialTraversalShapes.distinctForumsWithModerator|state.ic5PersonId|false
          G7/tagCounts|PartialTraversalShapes.tagCounts|state.ic6PersonId|false
          G7/mutualFriendCycle|PartialTraversalShapes.mutualFriendCycle|arm.personId|false
          G7/fullIc5|PartialTraversalShapes.fullIc5|state.ic5PersonId,state.ic5Date|false
          G7/distinctForumCount|PartialTraversalShapes.distinctForumCount|state.ic5PersonId|false
          G7/knownEndVertex|PartialTraversalShapes.knownEndVertex|state.ic13Person1Id,state.ic13Person2Id|false
          """;

  private static Map<String, String[]> independentMappings() {
    return MAPPINGS.lines().map(line -> line.split("\\|"))
        .collect(Collectors.toMap(row -> row[0], row -> row));
  }

  /** Distinct feed values expose accessor swaps. Build the expected body without the dispatcher. */
  @Test
  public void everyDispatcherMappingMatchesIndependentBuilderAndSentinelFeeds() throws Exception {
    var expected = independentMappings();
    var forms = PartialBenchmarkCatalogue.loadLdbc();
    assertEquals(expected.keySet(), forms.stream().map(PartialBenchmarkCatalogue.LdbcForm::identity)
        .collect(Collectors.toSet()));
    try (var db = YourTracks.instance(temporary.newFolder().toString())) {
      db.create("mapping", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var g = db.openTraversal("mapping", "admin", "admin")) {
        g.executeInTx(t -> {
          var source = t.withoutStrategies(
              com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.class);
          var rid = t.addV("V").next().id();
          var sentinels = new java.util.LinkedHashMap<String, Object>();
          for (var row : expected.values()) {
            for (var argument : row[2].split(",")) {
              String feed = argument.split("\\+")[0];
              int n = sentinels.size() + 1;
              sentinels.computeIfAbsent(feed, key -> key.endsWith("Date")
                  ? new java.util.Date(100L * n) : key.endsWith("Rid") ? rid
                      : key.endsWith("Name") || key.endsWith("CountryX") ? "feed-" + n
                          : Long.valueOf(1000L + n));
            }
          }
          for (var form : forms) {
            var row = expected.get(form.identity());
            var arguments = List.of(row[2].split(","));
            assertEquals(form.identity(), row[1], form.builder());
            assertEquals(form.identity(), arguments, form.arguments());
            assertEquals(form.identity(), Boolean.parseBoolean(row[3]), form.crossLabel());
            var requested = new ArrayList<String>();
            try (var actual = form.traversal(source, feed -> {
              requested.add(feed);
              return sentinels.get(feed);
            })) {
              assertEquals(form.identity(), arguments.stream()
                  .map(s -> s.split("\\+")[0]).toList(), requested);
              var args = new ArrayList<Object>();
              args.add(source);
              for (var argument : arguments) {
                Object value = sentinels.get(argument.split("\\+")[0]);
                args.add(argument.contains("+")
                    ? new java.util.Date(((java.util.Date) value).getTime() + 2_592_000_000L)
                    : value);
              }
              org.apache.tinkerpop.gremlin.process.traversal.Traversal<?, ?> body;
              if (row[1].startsWith("BulkingForm.")) {
                body = GremlinTraversalShapes.BulkingForm.valueOf(row[1].substring(12))
                    .traversal(source, (Long) args.get(1), Boolean.parseBoolean(row[3]));
              } else {
                boolean partial = row[1].startsWith("PartialTraversalShapes.");
                var owner = partial ? PartialTraversalShapes.class : GremlinTraversalShapes.class;
                String name = partial ? row[1].substring(23) : row[1];
                var method = java.util.Arrays.stream(owner.getMethods())
                    .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.size())
                    .findFirst().orElseThrow();
                body = (org.apache.tinkerpop.gremlin.process.traversal.Traversal<?, ?>) method
                    .invoke(null, args.toArray());
              }
              try (body) {
                assertEquals(form.identity(), body.asAdmin().getBytecode(),
                    actual.asAdmin().getBytecode());
              }
            } catch (Exception e) {
              throw new IllegalStateException(form.identity(), e);
            }
          }
        });
      }
    }
  }

  /** Build every declared body on a tiny empty graph. Literal new-body results reject drift. */
  @Test
  public void cBuildersPreserveLiteralEmptyAnswersAndWindowBindings() throws Exception {
    try (var db = YourTracks.instance(temporary.newFolder().toString())) {
      db.create("c", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var g = db.openTraversal("c", "admin", "admin")) {
        g.executeInTx(t -> {
          for (var sql : LdbcBenchmarkState.loadSqlStatements("/ldbc-schema.sql")) {
            t.yql(sql).iterate();
          }
        });
        g.executeInTx(t -> {
          var nativeSource = t.withoutStrategies(
              com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.class);
          var root = t.addV("Person").property("id", -99L).next();
          for (var form : PartialBenchmarkCatalogue.loadLdbc()) {
            var requested = new ArrayList<String>();
            try (var q = form.traversal(nativeSource, binding -> {
              requested.add(binding);
              if (binding.endsWith("Date")) {
                return new java.util.Date(123);
              }
              if (binding.endsWith("Rid")) {
                return root.id();
              }
              if (binding.endsWith("Name") || binding.endsWith("CountryX")) {
                return "missing";
              }
              return -1L;
            })) {
              boolean observesOrder = q.toString().contains("OrderGlobalStep")
                  || form.builder().equals("knowsFirstNamesFolded")
                  || form.builder().equals("PartialTraversalShapes.recentFriendMessages")
                  || form.builder().equals("PartialTraversalShapes.fullIc5");
              assertEquals(form.identity(), observesOrder ? PartialResultComparison.Order.SEQUENCE
                  : PartialResultComparison.Order.MULTISET, form.order());
              assertEquals(form.identity(),
                  List.of(independentMappings().get(form.identity())[2].split(",")).stream()
                      .map(s -> s.replace("+2592000000", "")).toList(),
                  requested);
              if (form.identity().startsWith("G7/")) {
                var expected = form.identity().endsWith("distinctForumCount")
                    ? List.of(0L) : List.of();
                var actual = q.toList();
                PartialResultComparison
                    .requireEqual(PartialBenchmarkCatalogue.expected(form.identity(),
                        form.order(), expected), actual, e -> null);
                assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(
                    PartialBenchmarkCatalogue.expected(form.identity(), form.order(), List.of(99L)),
                    actual, e -> null));
              }
              if (form.identity().startsWith("gremlin_ic3_")
                  || form.identity().startsWith("gremlin_ic4_")) {
                assertTrue(q.toString().contains(new java.util.Date(123 + 2_592_000_000L)
                    .toString()));
              }
            } catch (Exception e) {
              throw new IllegalStateException(form.identity(), e);
            }
          }
        });
      }
    }
  }

  /** Seed interpolation and thirty-day windows use milliseconds, not rendered Date strings. */
  @Test
  public void derivedDatesAndSharedComparisonAdaptersRejectWrongAnswers() {
    assertEquals(new java.util.Date(101), PartialBenchmarkCatalogue.derivedDate(100, 226, 0));
    assertEquals(new java.util.Date(163), PartialBenchmarkCatalogue.derivedDate(100, 226, 31));
    assertEquals(new java.util.Date(227), PartialBenchmarkCatalogue.derivedDate(100, 226, 63));
    assertThrows(IllegalArgumentException.class,
        () -> PartialBenchmarkCatalogue.derivedDate(1, 0, 0));
    assertThrows(IllegalArgumentException.class,
        () -> PartialBenchmarkCatalogue.derivedDate(0, 1, 64));
    var b = PartialBenchmarkCatalogue.loadWhere().getFirst();
    PartialResultComparison.requireEqual(PartialBenchmarkCatalogue.expected(b),
        List.of(new PartialResultComparison.ElementKey("vertex", "Article", "s0")), e -> null);
    assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(
        PartialBenchmarkCatalogue.expected(b), List.of(), e -> null));
    for (String id : List.of(PartialBenchmarkCatalogue.load().getFirst().identity(), "C/fixture")) {
      var expected = PartialBenchmarkCatalogue.expected(id, PartialResultComparison.Order.SEQUENCE,
          List.of(Map.of("count", 2L)));
      PartialResultComparison.requireEqual(expected, List.of(Map.of("count", 2L)), e -> null);
      assertThrows(AssertionError.class, () -> PartialResultComparison.requireEqual(expected,
          List.of(Map.of("count", 2)), e -> null));
    }
  }

  private static PartialBenchmarkCatalogue.Form probe(String start, List<String> hops,
      String filter, String terminal) {
    return new PartialBenchmarkCatalogue.Form("probe", terminal,
        new PartialBenchmarkCatalogue.Definition(0, start, "Person", hops, hops.size(), filter,
            "LIKES", terminal, 32, true),
        List.of(), true, false);
  }

  @Test
  public void distinctBindingsClassDecoysAndExactPredicateBoundariesHaveIndependentAnswers()
      throws Exception {
    boolean flag =
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.getValueAsBoolean();
    GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.setValue(false);
    try (var db = YourTracks.instance(temporary.newFolder().toString())) {
      db.create("boundaries", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var g = db.openTraversal("boundaries", "admin", "admin")) {
        g.executeInTx(t -> {
          t.yql("CREATE CLASS Person EXTENDS V").iterate();
          t.yql("CREATE CLASS Post EXTENDS V").iterate();
          t.yql("CREATE CLASS KNOWS EXTENDS E").iterate();
          t.yql("CREATE CLASS HAS_TAG EXTENDS E").iterate();
          // All decoys match the bucket predicates. Only labels and window bounds exclude them.
          for (long id : List.of(9L, 10L, 11L, 12L, 13L, 14L, 25L, 26L)) {
            t.addV(id == 12 ? "Post" : "Person").property("id", id)
                .property("lastName", "name3").property("cohort", "cohort3")
                .property("score", id == 10 ? 15 : id == 11 ? 14 : 16).iterate();
          }
          var root = t.V().has("id", 10L).next();
          var middle = t.V().has("id", 11L).next();
          var end = t.V().has("id", 13L).next();
          root.addEdge("KNOWS", middle);
          root.addEdge("KNOWS", middle);
          middle.addEdge("HAS_TAG", end);
          var p = new GeneratedDedupCatalogue.Parameter(1, 10, 11, 3, Map.of());
          try {
            for (String start : List.of("rid", "uniqueId", "nonuniqueLastName",
                "unindexedCohort", "labelLimit")) {
              // Windows are [10,14) for labelLimit and [10,26) for bucket starts.
              var expected = switch (start) {
                case "rid", "uniqueId" -> List.of(10L);
                case "labelLimit" -> List.of(10L, 11L, 13L);
                default -> List.of(10L, 11L, 13L, 14L, 25L);
              };
              for (String filter : List.of("none", "has")) {
                try (var q = probe(start, List.of(), filter, "values")
                    .traversal(t, p, id -> t.V().has("id", id).next().id())) {
                  // Score 15 is included, score 14 is excluded, and score 16 is included.
                  var filtered = filter.equals("has")
                      ? expected.stream().filter(id -> id != 11L).toList() : expected;
                  assertEquals(start + "/" + filter, filtered,
                      q.toList().stream().map(Long.class::cast).sorted().toList());
                }
              }
            }
            for (String start : List.of("rid", "uniqueId")) {
              try (var q = probe(start, List.of(".out('KNOWS')", ".outE('HAS_TAG').inV()"),
                  "none", "values").traversal(t, p,
                      id -> t.V().has("id", id).next().id())) {
                // Root 10 has two paths to 13. Endpoint 11 has no outgoing KNOWS edge.
                assertEquals(start, List.of(13L, 13L), q.toList());
              }
            }
            var wrongClass = new GeneratedDedupCatalogue.Parameter(1, 12, 11, 3, Map.of());
            try (var q = probe("uniqueId", List.of(), "none", "values")
                .traversal(t, wrongClass, id -> t.V().has("id", id).next().id())) {
              assertEquals("A Post with the requested id is not a Person", List.of(), q.toList());
            }
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        });
      }
    } finally {
      GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.setValue(flag);
    }
  }

  @Test
  public void asymmetricPathsFiltersAndEveryTerminalHaveIndependentAnswers() throws Exception {
    boolean flag =
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.getValueAsBoolean();
    GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.setValue(false);
    try (var db = YourTracks.instance(temporary.newFolder().toString())) {
      db.create("queries", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var g = db.openTraversal("queries", "admin", "admin")) {
        g.executeInTx(t -> {
          t.yql("CREATE CLASS Person EXTENDS V").iterate();
          for (String label : List.of("KNOWS", "LIKES", "HAS_TAG")) {
            t.yql("CREATE CLASS " + label + " EXTENDS E").iterate();
          }
          var a = t.addV("Person").property("id", 0L).property("lastName", "name0")
              .property("cohort", "cohort0").property("score", 0).next();
          var b = t.addV("Person").property("id", 1L).property("lastName", "B")
              .property("score", 5).next();
          var c = t.addV("Person").property("id", 2L).property("lastName", "C")
              .property("score", 90).next();
          a.addEdge("KNOWS", b);
          a.addEdge("KNOWS", b);
          b.addEdge("HAS_TAG", c);
          c.addEdge("LIKES", a);
          var p =
              new GeneratedDedupCatalogue.Parameter(1, 0, 0, 0, Map.of("endpointLabel", "LIKES"));
          var hops = List.of(".out('KNOWS')", ".outE('HAS_TAG').inV()");
          for (String filter : List.of("none", "has", "knownEndpoint", "crossNode", "not",
              "dedup")) {
            try (var q = probe("rid", hops, filter, "values").traversal(t, p, id -> a.id())) {
              assertEquals(filter, filter.equals("not") ? List.of()
                  : filter.equals("dedup") ? List.of(2L) : List.of(2L, 2L), q.toList());
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          for (String start : List.of("rid", "uniqueId", "nonuniqueLastName", "unindexedCohort",
              "labelLimit")) {
            for (String terminal : List.of("values", "valueMap", "selectBy", "count", "groupCount",
                "orderLimit", "fold", "limit")) {
              try (var q = probe(start, hops, "none", terminal).traversal(t, p, id -> a.id())) {
                Object row = switch (terminal) {
                  case "valueMap" -> Map.of("id", List.of(2L), "lastName", List.of("C"),
                      "score", List.of(90));
                  case "selectBy" -> Map.of("a", 0L, "b", 2L);
                  default -> 2L;
                };
                var expected = switch (terminal) {
                  case "count" -> List.of(2L);
                  case "groupCount" -> List.of(Map.of("C", 2L));
                  case "fold" -> List.of(List.of(2L, 2L));
                  default -> List.of(row, row);
                };
                assertEquals(start + "/" + terminal, expected, q.toList());
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }
          }
          for (var test : Map.of(".in('LIKES')", List.of(2L), ".both('LIKES')", List.of(2L),
              ".out('LIKES')", List.of()).entrySet()) {
            try (var q = probe("rid", List.of(test.getKey()), "none", "values")
                .traversal(t, p, id -> a.id())) {
              assertEquals(test.getKey(), test.getValue(), q.toList());
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          // Every archived hop sequence is checked before any strategy can rewrite it.
          for (var f : PartialBenchmarkCatalogue.load()) {
            for (var binding : f.parameters()) {
              try (var q = f.traversal(t, binding, id -> a.id())) {
                var actual = new StringBuilder();
                for (var step : q.asAdmin().getSteps()) {
                  if (step instanceof org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep<
                      ?> v) {
                    actual.append('.')
                        .append(v.getDirection().name().toLowerCase(java.util.Locale.ROOT))
                        .append(v.returnsEdge() ? "E" : "").append("('")
                        .append(String.join("','", v.getEdgeLabels())).append("')");
                  } else if (step instanceof org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep v) {
                    actual.append('.')
                        .append(v.getDirection().name().toLowerCase(java.util.Locale.ROOT))
                        .append("V()");
                  }
                }
                assertEquals(f.identity(), String.join("", f.definition().hops()),
                    actual.toString());
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }
          }
          // Failed predicates and reversed hops must not accidentally pass on symmetric data.
          for (var test : List.of(probe("rid", List.of(".out('KNOWS')"), "has", "values"),
              probe("rid", List.of(), "crossNode", "values"),
              probe("rid", List.of(".out('KNOWS')"), "knownEndpoint", "values"),
              probe("rid", List.of(".out('HAS_TAG')", ".out('KNOWS')"), "none", "values"))) {
            try (var q = test.traversal(t, p, id -> a.id())) {
              assertEquals(List.of(), q.toList());
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          var endpoint = new GeneratedDedupCatalogue.Parameter(1, 0, 2, 0,
              Map.of("endpointLabel", "HAS_TAG"));
          for (String filter : List.of("not", "knownEndpoint")) {
            try (var q = probe("rid", List.of(".out('KNOWS')"), filter, "values")
                .traversal(t, endpoint, id -> id == 2 ? c.id() : a.id())) {
              assertEquals(List.of(1L, 1L), q.toList());
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          // Cross the terminal cap with reverse insertion order and retain duplicate endpoints.
          for (long id = 14; id >= 3; id--) {
            a.addEdge("KNOWS", t.addV("Person").property("id", id).next());
          }
          for (String terminal : List.of("orderLimit", "limit")) {
            try (var q = probe("rid", List.of(".out('KNOWS')"), "none", terminal)
                .traversal(t, p, id -> a.id())) {
              assertEquals(List.of(1L, 1L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), q.toList());
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
        });
      }
    } finally {
      GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED.setValue(flag);
    }
  }
}
