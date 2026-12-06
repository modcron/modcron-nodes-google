// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** JSON from Google nested deeper than 200 levels is refused. */
class JsonDepthTest {
  FakeGoogle fake;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static String nested(int levels) {
    return "[".repeat(levels) + "]".repeat(levels);
  }

  @Test
  void aRequestAnswerNestedTwoHundredLevelsIsReadAndOneMoreGoesToTheErrorOutput() throws Exception {
    var node = new GoogleApiRequest(fake.source());
    var c = GoogleApiRequestTest.get("https://www.googleapis.com/deep", null);
    fake.on("GET", "/deep", nested(200));
    var ok = node.onMessage(TestMessage.of("{}"), new TestHost<>(c));
    assertThat(ok.emissions().getFirst().message().payload().isArray()).isTrue();
    fake.on("GET", "/deep", nested(201));
    assertThatThrownBy(() -> node.onMessage(TestMessage.of("{}"), new TestHost<>(c)))
        .isInstanceOf(NodeError.class)
        .hasMessage("Google's answer is nested deeper than 200 levels");
  }

  @Test
  void aClientAnswerNestedTwoHundredLevelsIsReadAndOneMoreGoesToTheErrorOutput() throws Exception {
    var node = new Tasks(fake.source());
    var c = new Tasks.Config("acc", "lists", null, null, null, null, null, null, false, null, null);
    // The answer object is level 1; "items" holds the other levels.
    fake.on("GET", "/tasks/v1/users/@me/lists", "{\"items\":" + nested(199) + "}");
    var ok = node.onMessage(TestMessage.of("{}"), TasksTest.host(c));
    assertThat(ok.emissions().getFirst().message().payload().get("count").asInt()).isEqualTo(1);
    fake.on("GET", "/tasks/v1/users/@me/lists", "{\"items\":" + nested(200) + "}");
    assertThatThrownBy(() -> node.onMessage(TestMessage.of("{}"), TasksTest.host(c)))
        .isInstanceOf(NodeError.class)
        .hasMessage("Google's answer is nested deeper than 200 levels");
  }

  @Test
  void theMapperIsTheOneSharedByTheNodes() {
    for (var mapper :
        new tools.jackson.databind.json.JsonMapper[] {
          GoogleClient.JSON, Reply.JSON, Support.JSON
        }) {
      assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxNestingDepth())
          .isEqualTo(200);
    }
  }
}
