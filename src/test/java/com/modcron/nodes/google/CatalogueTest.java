// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.FieldInfo;
import com.modcron.engine.NodeTypeInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of every node type of this plugin. */
class CatalogueTest {
  static Engine engine() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                Gmail.class,
                GmailIn.class,
                Calendar.class,
                CalendarIn.class,
                GoogleApiRequest.class,
                Drive.class,
                DriveIn.class,
                Sheets.class,
                Contacts.class,
                Tasks.class,
                GoogleAccount.class)
            .build();
    engine.start();
    return engine;
  }

  static List<NodeTypeInfo> catalogue() {
    Engine engine = engine();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyNodeTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = catalogue();
    assertThat(types).hasSize(10);
    for (NodeTypeInfo t : types) {
      assertThat(t.description()).as(t.id()).isNotBlank();
      assertThat(t.icon()).as(t.id() + " icon").isNotBlank();
      assertThat(t.category()).isEqualTo("google");
      assertThat(t.id()).matches("[a-z][a-z0-9-]*");
      if (t.kind().equals("processing")) {
        assertThat(t.description()).as(t.id()).contains("error output");
        assertThat(t.description()).as(t.id()).contains("not safe to simulate");
        assertThat(t.simulateSafe()).isFalse();
      } else {
        assertThat(t.category()).isEqualTo("google");
        assertThat(t.description()).as(t.id()).contains("A trigger has no error output");
      }
      for (FieldInfo f : t.fields()) {
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.showWhen() != null && !f.showWhen().isEmpty()) {
          String other = f.showWhen().split("!?=")[0];
          assertThat(t.fields())
              .as(t.id() + "." + f.name() + " showWhen")
              .anyMatch(x -> x.name().equals(other));
        }
        if (f.kind().equals("select") && f.defaultValue() != null) {
          assertThat(f.options()).as(t.id() + "." + f.name()).contains(f.defaultValue().asString());
        }
      }
    }
  }

  @Test
  void theGlossaryWordsAreUsed() {
    // Words the Modcron glossary says never to use.
    for (NodeTypeInfo t : catalogue()) {
      String text =
          t.description()
              + t.fields().stream().map(f -> f.help() + f.label()).reduce("", String::concat);
      assertThat(text.toLowerCase())
          .as(t.id())
          .doesNotContain("queue", "credential", "runtime", "terminal node");
    }
  }

  @Test
  void theIntervalSettingDefaultsToSixtySecondsOnEveryTrigger() {
    for (NodeTypeInfo t : catalogue()) {
      if (t.kind().equals("trigger")) {
        FieldInfo f =
            t.fields().stream()
                .filter(x -> x.name().equals("pollSeconds"))
                .findFirst()
                .orElseThrow(() ->
                    new AssertionError(
                        t.id() + " has " + t.fields().stream().map(FieldInfo::name).toList()));
        assertThat(f.defaultValue().asInt()).isEqualTo(60);
        assertThat(f.kind()).isEqualTo("number");
      }
    }
  }

  @Test
  void theGoogleAccountServiceSignsInWithPkceAndOfflineAccess() {
    Engine engine = engine();
    try {
      var types = engine.monitor().serviceTypes();
      assertThat(types).hasSize(1);
      var t = types.getFirst();
      assertThat(t.id()).isEqualTo("google-account");
      assertThat(t.secretFields()).containsExactly("clientSecret");
      assertThat(t.oauth().pkce()).isTrue();
      assertThat(t.oauth().authorizationUrl()).contains("access_type=offline");
      assertThat(t.oauth().tokenUrl()).isEqualTo("https://oauth2.googleapis.com/token");
      assertThat(t.oauth().scopesField()).isEqualTo("scopes");
      assertThat(t.oauth().scopes())
          .hasSize(6)
          .allMatch(x -> x.startsWith("https://www.googleapis.com/auth/"));
      assertThat(t.description()).contains("hasn't verified this app");
      for (var f : t.fields()) {
        assertThat(f.help()).as(f.name()).isNotBlank();
      }
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyNodeChoosesItsServiceFromTheGoogleAccountType() {
    for (NodeTypeInfo t : catalogue()) {
      FieldInfo f =
          t.fields().stream().filter(x -> x.name().equals("service")).findFirst().orElseThrow();
      assertThat(f.kind()).as(t.id()).isEqualTo("service");
      assertThat(f.required()).isTrue();
    }
  }

  @Test
  void fieldsThatTakePathTemplatesSaySo() {
    for (NodeTypeInfo t : catalogue()) {
      for (FieldInfo f : t.fields()) {
        if (f.help().toLowerCase().contains("may use {{path}}")) {
          assertThat(f.templates()).as(t.id() + "." + f.name()).isTrue();
        }
      }
    }
  }

  /**
   * An empty service is the server's check ("Choose a Google account service." once): no node adds
   * a line of its own for the same field.
   */
  @Test
  void noNodeSaysAnEmptyServiceAgainInItsDraftCheck() throws Exception {
    for (Class<?> type :
        List.of(
            Gmail.class,
            GmailIn.class,
            Calendar.class,
            CalendarIn.class,
            GoogleApiRequest.class,
            Drive.class,
            DriveIn.class,
            Sheets.class,
            Contacts.class,
            Tasks.class)) {
      Class<?> config = null;
      for (Class<?> inner : type.getDeclaredClasses()) {
        if (inner.getSimpleName().equals("Config")) {
          config = inner;
        }
      }
      assertThat(config).as(type.getSimpleName() + " has a Config").isNotNull();
      var ctor = config.getRecordComponents();
      Object[] args = new Object[ctor.length];
      Class<?>[] types = new Class<?>[ctor.length];
      for (int i = 0; i < ctor.length; i++) {
        types[i] = ctor[i].getType();
        args[i] =
            types[i] == boolean.class
                ? (Object) false
                : types[i] == int.class
                    ? (Object) 0
                    : types[i] == long.class ? (Object) 0L : types[i] == double.class ? (Object) 0.0 : null;
      }
      Object cfg = config.getDeclaredConstructor(types).newInstance(args);
      Object node = type.getDeclaredConstructor().newInstance();
      @SuppressWarnings("unchecked")
      List<com.modcron.node.Problem> problems =
          (List<com.modcron.node.Problem>)
              java.util.Arrays.stream(type.getMethods())
                  .filter(m -> m.getName().equals("validate") && m.getParameterCount() == 2)
                  .findFirst()
                  .orElseThrow()
                  .invoke(node, cfg, null);
      assertThat(problems)
          .as(type.getSimpleName())
          .noneMatch(p -> p.message().contains("Choose a Google account service"))
          .noneMatch(p -> p.field().equals("service"));
    }
  }
}
