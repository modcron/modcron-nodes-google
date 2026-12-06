// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SheetsTest {
  static final String S = "/v4/spreadsheets/SID";
  FakeGoogle fake;
  Sheets node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new Sheets(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static Sheets.Config cfg(
      String op, String range, Boolean header, String rowsPath, Boolean match, String input) {
    return new Sheets.Config(
        "acc", op, "{{payload.sheet}}", range, null, header, rowsPath, match, input, null);
  }

  Message run(Sheets.Config c, String payload) throws Exception {
    return node.onMessage(TestMessage.of(payload), new TestHost<>(c))
        .emissions()
        .getFirst()
        .message();
  }

  @Test
  void readGivesRowsAndObjectsFromTheHeader() throws Exception {
    fake.on(
        "GET",
        S + "/values/Sheet1!A1:C3",
        "{\"range\":\"Sheet1!A1:C3\",\"values\":[[\"name\",\"qty\",\"note\"],[\"nut\",\"3\"],[\"bolt\",\"5\",\"x\"]]}");
    Message m = run(cfg("read", "Sheet1!A1:C3", true, null, null, null), "{\"sheet\":\"SID\"}");
    assertThat(m.payload().get("values")).hasSize(3);
    assertThat(m.payload().get("rows").toString())
        .isEqualTo(
            "[{\"name\":\"nut\",\"qty\":\"3\",\"note\":\"\"},{\"name\":\"bolt\",\"qty\":\"5\",\"note\":\"x\"}]");
    assertThat(fake.seen.getFirst().q("valueRenderOption")).isEqualTo("FORMATTED_VALUE");
  }

  @Test
  void anEmptyRangeGivesNoValues() throws Exception {
    fake.on("GET", S + "/values/Sheet1", "{\"range\":\"Sheet1!A1:Z1000\"}");
    Message m = run(cfg("read", "Sheet1", false, null, null, null), "{\"sheet\":\"SID\"}");
    assertThat(m.payload().get("values")).isEmpty();
  }

  @Test
  void writeSendsTheRowsFromAPathWithCellsAsValues() throws Exception {
    fake.on(
        "PUT",
        S + "/values/Sheet1!A1",
        "{\"updatedRange\":\"Sheet1!A1:B2\",\"updatedRows\":2,\"updatedCells\":4}");
    Message m =
        run(
            cfg("write", "Sheet1!A1", null, "payload.rows", null, "raw"),
            "{\"sheet\":\"SID\",\"rows\":[[\"a\",1],[true,null,{\"x\":1}]]}");
    assertThat(m.payload().get("updatedCells").asInt()).isEqualTo(4);
    var seen = fake.seen.getFirst();
    assertThat(seen.q("valueInputOption")).isEqualTo("RAW");
    assertThat(seen.json().get("values").toString())
        .isEqualTo("[[\"a\",1],[true,\"\",\"{\\\"x\\\":1}\"]]");
  }

  /** Text from a message must not become a live formula. */
  @Test
  void textThatLooksLikeAFormulaStaysTextUnlessFormulasAreAllowed() throws Exception {
    fake.on(
        "POST",
        S + "/values/Sheet1:append",
        "{\"updates\":{\"updatedRange\":\"Sheet1!A4:F4\",\"updatedRows\":1,\"updatedCells\":6}}");
    String row =
        "{\"sheet\":\"SID\",\"row\":[\"=IMPORTXML(\\\"http://x\\\",\\\"//a\\\")\",\"+1"
            + " 555\",\"-5\",\"@x\",\"-\",\"plain\",-3,\"+2.5\"]}";
    run(cfg("append", "Sheet1", null, "payload.row", false, null), row);
    var a = fake.seen("POST", S + "/values/Sheet1:append").getLast();
    assertThat(a.q("valueInputOption")).isEqualTo("USER_ENTERED");
    var v = a.json().get("values").get(0);
    assertThat(v.get(0).asString()).isEqualTo("'=IMPORTXML(\"http://x\",\"//a\")");
    assertThat(v.get(1).asString()).isEqualTo("'+1 555");
    assertThat(v.get(2).asString()).isEqualTo("-5"); // a number stays a number
    assertThat(v.get(3).asString()).isEqualTo("'@x");
    assertThat(v.get(4).asString()).isEqualTo("'-");
    assertThat(v.get(5).asString()).isEqualTo("plain");
    assertThat(v.get(6).asInt()).isEqualTo(-3);
    assertThat(v.get(7).asString()).isEqualTo("+2.5");

    run(cfg("append", "Sheet1", null, "payload.row", false, "user-entered-formulas"), row);
    var f = fake.seen("POST", S + "/values/Sheet1:append").getLast();
    assertThat(f.q("valueInputOption")).isEqualTo("USER_ENTERED");
    assertThat(f.json().get("values").get(0).get(0).asString()).startsWith("=IMPORTXML");

    run(cfg("append", "Sheet1", null, "payload.row", false, "raw"), row);
    var r = fake.seen("POST", S + "/values/Sheet1:append").getLast();
    assertThat(r.q("valueInputOption")).isEqualTo("RAW");
    assertThat(r.json().get("values").get(0).get(0).asString()).startsWith("=IMPORTXML");
  }

  /** What comes before the formula character must not hide it. */
  @Test
  void leadingSpacesControlCharactersTabsAndReturnsDoNotHideAFormula() {
    assertThat(Sheets.text(" =1+1", true)).isEqualTo("' =1+1");
    assertThat(Sheets.text("\u0000\u0001=HYPERLINK(\"x\")", true)).startsWith("'");
    assertThat(Sheets.text("\n@x", true)).isEqualTo("'\n@x");
    assertThat(Sheets.text("\u00a0+cmd", true)).startsWith("'");
    assertThat(Sheets.text("\tplain", true)).isEqualTo("'\tplain");
    assertThat(Sheets.text("\rplain", true)).isEqualTo("'\rplain");
    assertThat(Sheets.text(" -5", true)).isEqualTo(" -5"); // a number stays a number
    assertThat(Sheets.text("  plain", true)).isEqualTo("  plain");
    assertThat(Sheets.text("   ", true)).isEqualTo("   ");
    assertThat(Sheets.text(" =1+1", false)).isEqualTo(" =1+1");
  }

  @Test
  void appendOneRowOrObjectsMatchedByHeader() throws Exception {
    fake.on(
        "POST",
        S + "/values/Sheet1:append",
        "{\"updates\":{\"updatedRange\":\"Sheet1!A4:C4\",\"updatedRows\":1,\"updatedCells\":3}}");
    run(
        cfg("append", "Sheet1", null, "payload.row", false, null),
        "{\"sheet\":\"SID\",\"row\":[\"a\",2]}");
    var a = fake.seen("POST", S + "/values/Sheet1:append").getFirst();
    assertThat(a.json().get("values").toString()).isEqualTo("[[\"a\",2]]");
    assertThat(a.q("valueInputOption")).isEqualTo("USER_ENTERED");
    assertThat(a.q("insertDataOption")).isEqualTo("INSERT_ROWS");

    fake.on("GET", S + "/values/Sheet1!1:1", "{\"values\":[[\"name\",\"qty\",\"note\"]]}");
    Message m =
        run(
            cfg("append", "Sheet1", null, "payload.row", true, null),
            "{\"sheet\":\"SID\",\"row\":{\"qty\":5,\"name\":\"nut\"}}");
    assertThat(
            fake.seen("POST", S + "/values/Sheet1:append")
                .getLast()
                .json()
                .get("values")
                .toString())
        .isEqualTo("[[\"nut\",5,\"\"]]");
    assertThat(m.payload().get("updatedRows").asInt()).isEqualTo(1);

    assertThatThrownBy(() ->
            run(
                cfg("append", "Sheet1", null, "payload.row", true, null),
                "{\"sheet\":\"SID\",\"row\":{\"nope\":1}}"))
        .hasMessage("The header row has no column 'nope'");
  }

  @Test
  void clearAndTabs() throws Exception {
    fake.on("POST", S + "/values/Sheet1!A:C:clear", "{\"clearedRange\":\"Sheet1!A1:C1000\"}");
    assertThat(
            run(cfg("clear", "Sheet1!A:C", null, null, null, null), "{\"sheet\":\"SID\"}")
                .payload()
                .get("range")
                .asString())
        .isEqualTo("Sheet1!A1:C1000");
    fake.on(
        "GET",
        S,
        "{\"sheets\":[{\"properties\":{\"sheetId\":0,\"title\":\"Sheet1\",\"index\":0,\"gridProperties\":{\"rowCount\":1000,\"columnCount\":26}}}]}");
    Message m = run(cfg("tabs", null, null, null, null, null), "{\"sheet\":\"SID\"}");
    assertThat(m.payload().get("tabs").get(0).get("title").asString()).isEqualTo("Sheet1");
    assertThat(fake.seen("GET", S).getFirst().q("fields")).isEqualTo("sheets.properties");
  }

  @Test
  void problems() {
    assertThatThrownBy(() -> run(cfg("read", null, null, null, null, null), "{\"sheet\":\"SID\"}"))
        .hasMessage("'Range' is empty");
    assertThatThrownBy(
            () -> run(cfg("write", "A1", null, "payload.rows", null, null), "{\"sheet\":\"SID\"}"))
        .hasMessage("There are no rows at payload.rows");
    assertThatThrownBy(() ->
            run(
                cfg("write", "A1", null, "payload.rows", null, null),
                "{\"sheet\":\"SID\",\"rows\":5}"))
        .hasMessage("The rows at payload.rows are not a list");
    assertThatThrownBy(
            () -> run(cfg("read", "Nope!A1", null, null, null, null), "{\"sheet\":\"SID\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessageStartingWith("Google error 404");
    assertThat(
            node.validate(
                new Sheets.Config("", "x", "", null, null, null, null, null, null, null), null))
        .extracting(com.modcron.node.Problem::field)
        .containsExactly("service", "operation", "spreadsheetId");
  }

  @Test
  void throttlingIsRetried() throws Exception {
    int[] n = {0};
    fake.on(
        "POST",
        S + "/values/Sheet1:append",
        s ->
            n[0]++ == 0
                ? FakeGoogle.Answer.rate(429, "rateLimitExceeded")
                : FakeGoogle.Answer.ok("{\"updates\":{}}"));
    run(
        cfg("append", "Sheet1", null, "payload.row", false, null),
        "{\"sheet\":\"SID\",\"row\":[1]}");
    assertThat(fake.sleeps).containsExactly(1000L);
  }
}
