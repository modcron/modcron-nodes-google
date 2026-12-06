// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ContactsTest {
  FakeGoogle fake;
  Contacts node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new Contacts(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static class B {
    String op,
        query,
        name = "{{payload.resourceName}}",
        given,
        family,
        emails,
        phones,
        org,
        title,
        notes,
        fields;
    Integer limit;

    B(String op) {
      this.op = op;
    }

    Contacts.Config build() {
      return new Contacts.Config(
          "acc", op, query, limit, name, given, family, emails, phones, org, title, notes, fields,
          null);
    }
  }

  Message run(B b, String payload) throws Exception {
    return node.onMessage(TestMessage.of(payload), new TestHost<>(b.build()))
        .emissions()
        .getFirst()
        .message();
  }

  @Test
  void listFollowsPages() throws Exception {
    fake.on(
        "GET",
        "/v1/people/me/connections",
        s ->
            s.q("pageToken") == null
                ? FakeGoogle.Answer.ok(
                    "{\"connections\":[{\"resourceName\":\"people/c1\"}],\"nextPageToken\":\"n\"}")
                : FakeGoogle.Answer.ok("{\"connections\":[{\"resourceName\":\"people/c2\"}]}"));
    var b = new B("list");
    b.limit = 0;
    Message m = run(b, "{}");
    assertThat(m.payload().get("count").asInt()).isEqualTo(2);
    assertThat(fake.seen.getFirst().q("personFields")).contains("emailAddresses");
  }

  @Test
  void searchGivesThePeople() throws Exception {
    fake.on(
        "GET",
        "/v1/people:searchContacts",
        "{\"results\":[{\"person\":{\"resourceName\":\"people/c9\"}}]}");
    var b = new B("search");
    b.query = "{{payload.q}}";
    Message m = run(b, "{\"q\":\"ann\"}");
    assertThat(m.payload().get("contacts").get(0).get("resourceName").asString())
        .isEqualTo("people/c9");
    assertThat(fake.seen.getFirst().q("query")).isEqualTo("ann");
  }

  @Test
  void createBuildsAPerson() throws Exception {
    fake.on("POST", "/v1/people:createContact", "{\"resourceName\":\"people/c5\"}");
    var b = new B("create");
    b.given = "Ann";
    b.family = "{{payload.f}}";
    b.emails = "a@x.com, b@x.com";
    b.phones = "+49 1";
    b.org = "ACME";
    b.title = "CEO";
    b.notes = "VIP";
    Message m = run(b, "{\"f\":\"Lee\"}");
    assertThat(m.payload().get("resourceName").asString()).isEqualTo("people/c5");
    assertThat(fake.seen.getFirst().json().toString())
        .isEqualTo(
            "{\"names\":[{\"givenName\":\"Ann\",\"familyName\":\"Lee\"}],\"emailAddresses\":[{\"value\":\"a@x.com\"},{\"value\":\"b@x.com\"}],\"phoneNumbers\":[{\"value\":\"+49"
                + " 1\"}],\"organizations\":[{\"name\":\"ACME\",\"title\":\"CEO\"}],"
                + "\"biographies\":[{\"value\":\"VIP\",\"contentType\":\"TEXT_PLAIN\"}]}");
    assertThatThrownBy(() -> run(new B("create"), "{}")).hasMessageContaining("nothing to create");
  }

  @Test
  void updateReadsTheEtagAndNamesTheFieldsItChanges() throws Exception {
    fake.on("GET", "/v1/people/c1", "{\"resourceName\":\"people/c1\",\"etag\":\"E1\"}");
    fake.on("PATCH", "/v1/people/c1:updateContact", "{\"resourceName\":\"people/c1\"}");
    var b = new B("update");
    b.emails = "new@x.com";
    b.title = "CTO";
    run(b, "{\"resourceName\":\"people/c1\"}");
    var patch = fake.seen("PATCH", "/v1/people/c1:updateContact").getFirst();
    assertThat(patch.q("updatePersonFields")).isEqualTo("emailAddresses,organizations");
    assertThat(patch.json().get("etag").asString()).isEqualTo("E1");
    assertThat(fake.seen.getFirst().q("personFields")).isEqualTo("metadata");
    assertThatThrownBy(() -> run(new B("update"), "{\"resourceName\":\"people/c1\"}"))
        .hasMessageContaining("Nothing to change");
  }

  @Test
  void getAndDeleteNeedAProperResourceName() throws Exception {
    fake.on("GET", "/v1/people/c1", "{\"resourceName\":\"people/c1\"}");
    assertThat(
            run(new B("get"), "{\"resourceName\":\"people/c1\"}")
                .payload()
                .get("resourceName")
                .asString())
        .isEqualTo("people/c1");
    fake.on("DELETE", "/v1/people/c1:deleteContact", "{}");
    assertThat(
            run(new B("delete"), "{\"resourceName\":\"people/c1\"}")
                .payload()
                .get("deleted")
                .asBoolean())
        .isTrue();
    assertThatThrownBy(() -> run(new B("delete"), "{\"resourceName\":\"../x\"}"))
        .hasMessageContaining("not a contact resourceName");
    assertThatThrownBy(() -> run(new B("get"), "{}")).hasMessage("'Contact' is empty");
    assertThatThrownBy(() -> run(new B("get"), "{\"resourceName\":\"people/zzz\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessageStartingWith("Google error 404");
  }
}
