// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.FieldInfo;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A choice field is either a closed list (a SELECT: the draft check says when a value is none of
 * the options, with the option it was probably meant to be) or a field whose options are
 * suggestions (TEXT with options: any other value the node can use is fine).
 */
class SelectFieldsTest {
  private static Engine engine() {
    return CatalogueTest.engine();
  }

  private record Located(String where, FieldInfo field) {}

  private static List<Located> allFields() {
    Engine engine = engine();
    try {
      List<Located> all = new ArrayList<>();
      engine.monitor().nodeTypes().forEach(t -> collect(t.id(), t.fields(), all));
      engine.monitor().serviceTypes().forEach(t -> collect(t.id(), t.fields(), all));
      return all;
    } finally {
      engine.shutdown(Duration.ZERO);
    }
  }

  private static void collect(String where, List<FieldInfo> fields, List<Located> into) {
    for (FieldInfo f : fields) {
      into.add(new Located(where + "." + f.name(), f));
      if (f.fields() != null) collect(where + "." + f.name(), f.fields(), into);
    }
  }

  @Test
  void everySelectDefaultIsOneOfItsOptions() {
    List<Located> selects =
        allFields().stream()
            .filter(l -> l.field().kind().equals("select") && !l.field().options().isEmpty())
            .toList();
    assertThat(selects).hasSizeGreaterThan(10);
    for (Located l : selects) {
      var d = l.field().defaultValue();
      if (d == null || d.isNull() || (d.isString() && d.asString().isEmpty())) continue;
      assertThat(l.field().options()).as(l.where() + " default").contains(d.asString());
    }
  }

  /** The draft check's problems for one node of the given type and config. */
  private static List<com.modcron.engine.configuration.DraftProblem> check(
      String type, Map<String, Object> config) throws Exception {
    Engine engine = engine();
    try {
      var json = JsonMapper.builder().build().valueToTree(config);
      engine
          .configure()
          .putFlow(
              new Flow(
                  "f",
                  "default",
                  "f",
                  "",
                  List.of(new Node("n", null, "n", type, json, null, null)),
                  List.of(),
                  List.of()));
      return engine.configure().check().problems();
    } finally {
      engine.close();
    }
  }

  private static FieldInfo field(String where) {
    return allFields().stream().filter(l -> l.where().equals(where)).findFirst().orElseThrow().field();
  }

  @Test
  void aFieldWhoseOptionsAreSuggestionsIsTextAndAClosedListIsASelect() {
    assertThat(field("google-drive.role").kind()).isEqualTo("text");
    assertThat(field("google-drive.role").options()).containsExactly("reader", "commenter", "writer");
    for (String closed :
        List.of(
            "google-drive.shareType", "google-api-request.method", "google-calendar-in.mode",
            "google-sheets.operation", "gmail.operation")) {
      assertThat(field(closed).kind()).as(closed).isEqualTo("select");
    }
  }

  @Test
  void aSavedRoleThatIsNotOfferedIsNotAProblem() throws Exception {
    var problems = check("google-drive", Map.of("operation", "share", "role", "fileOrganizer"));
    assertThat(problems).noneMatch(p -> "role".equals(p.field()));
  }

  @Test
  void aTypoInAClosedListGetsTheDraftChecksWarningNamingTheOption() throws Exception {
    var mode = check("google-calendar-in", Map.of("mode", "change"));
    assertThat(mode)
        .filteredOn(p -> "mode".equals(p.field()))
        .anySatisfy(
            p -> {
              assertThat(p.severity().toString()).isEqualTo("WARNING");
              assertThat(p.message()).contains("changes, before-start").contains("Did you mean 'changes'");
            });
    var op = check("google-sheets", Map.of("operation", "reed"));
    assertThat(op)
        .filteredOn(p -> "operation".equals(p.field()))
        .anySatisfy(p -> assertThat(p.message()).contains("Did you mean 'read'"));
  }
}

