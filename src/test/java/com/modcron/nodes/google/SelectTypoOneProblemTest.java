// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.FieldInfo;
import com.modcron.engine.configuration.DraftProblem;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A typo in a closed-list field is one problem, on that field: where a node says it itself, it
 * names the field as the draft check does, so the draft check's own warning is left out.
 */
class SelectTypoOneProblemTest {
  private static final String TYPO = "zz-typo";

  private static List<String> problemsOf(Engine engine, String type, Map<String, Object> config) {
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
    List<String> out = new ArrayList<>();
    for (DraftProblem p : engine.configure().check().problems()) {
      if ("n".equals(p.nodeId())) out.add(p.field() + ": " + p.message());
    }
    return out;
  }

  /** What showWhen needs to show the field: "a=x|y" sets a to x; a rule with != or none sets nothing. */
  private static Map<String, Object> shown(FieldInfo f, List<FieldInfo> all) {
    Map<String, Object> cfg = new HashMap<>();
    String rule = f.showWhen();
    if (rule != null && !rule.isEmpty()) {
      boolean not = rule.contains("!=");
      String[] kv = rule.split("!?=", 2);
      List<String> values = List.of(kv[1].split("\\|"));
      if (!not) {
        cfg.put(kv[0], values.get(0));
      } else {
        all.stream()
            .filter(o -> o.name().equals(kv[0]))
            .findFirst()
            .flatMap(o -> o.options().stream().filter(v -> !values.contains(v)).findFirst())
            .ifPresent(v -> cfg.put(kv[0], v));
      }
    }
    return cfg;
  }

  @Test
  void aTypoInAClosedListFieldIsExactlyOneProblemNamedAsTheDraftCheckNamesIt() {
    Engine engine = CatalogueTest.engine();
    try {
      int tried = 0;
      for (var t : engine.monitor().nodeTypes()) {
        for (FieldInfo f : t.fields()) {
          if (!f.kind().equals("select") || f.options().isEmpty()) continue;
          Map<String, Object> base = shown(f, t.fields());
          Map<String, Object> typo = new HashMap<>(base);
          typo.put(f.name(), TYPO);
          List<String> before = problemsOf(engine, t.id(), base);
          List<String> after = new ArrayList<>(problemsOf(engine, t.id(), typo));
          before.forEach(after::remove);
          String where = t.id() + "." + f.name() + " with a typo: " + after;
          var onField = after.stream().filter(p -> p.startsWith(f.name() + ": ")).toList();
          assertThat(onField).as(where).hasSize(1);
          // the node's own error, when it has one, is the one: not the draft check's warning beside
          // an error the node reports under another name
          if (after.size() > 1) {
            assertThat(onField.getFirst()).as(where).doesNotContain("is not one of the options");
          }
          tried++;
        }
      }
      assertThat(tried).isGreaterThan(10);
    } finally {
      engine.shutdown(Duration.ZERO);
    }
  }
}
