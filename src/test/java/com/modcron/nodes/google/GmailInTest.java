// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Context;
import com.modcron.node.Problem;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

class GmailInTest {
  FakeGoogle fake;
  FakeGmail mail;
  GmailIn node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    mail = new FakeGmail(fake);
    node = new GmailIn(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  GmailIn.Config config(String label, String query, String firstRun, Boolean labelAdded) {
    return new GmailIn.Config("acc", label, query, 60, firstRun, 50, labelAdded, false);
  }

  TestHost<GmailIn.Config> host(GmailIn.Config c) {
    return new TestHost<>(c);
  }

  static List<String> ids(TestHost<?> h) {
    return h.emitted.stream()
        .map(e -> ((com.modcron.node.Message) e[1]).payload().get("id").asString())
        .toList();
  }

  @Test
  void triggeredByHandItPollsOnceNowAsALoopPollWould() throws Exception {
    mail.add("a@x.com", "old", "t", "INBOX");
    var h = host(config("INBOX", null, "from-now", false));
    node.trigger(h, null);
    assertThat(h.emitted).isEmpty();
    mail.add("a@x.com", "new", "t", "INBOX");
    node.trigger(h, null);
    assertThat(ids(h)).containsExactly("m2");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m2");
    assertThatThrownBy(() ->
            node.trigger(h, tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessage("This trigger takes no payload");
  }

  @Test
  void startsFromNowAndThenEmitsEachNewMailOnceAcrossPages() throws Exception {
    mail.add("a@x.com", "old", "old", "INBOX");
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.context(Context.Level.NODE).get(GmailIn.CURSOR).get("historyId").asString())
        .isEqualTo("1001");

    for (int i = 0; i < 5; i++) {
      mail.add("a@x.com", "new " + i, "n", "INBOX");
    }
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m2", "m3", "m4", "m5", "m6");
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSize(3);
    node.pollOnce(h);
    assertThat(ids(h)).hasSize(5);
    JsonNode first = ((com.modcron.node.Message) h.emitted.getFirst()[1]).payload();
    assertThat(first.get("subject").asString()).isEqualTo("new 0");
  }

  @Test
  void firstRunCanEmitExistingMailOldestFirst() throws Exception {
    for (int i = 0; i < 4; i++) {
      mail.add("a@x.com", "s" + i, "t", "INBOX");
    }
    var c = new GmailIn.Config("acc", "INBOX", null, 60, "existing", 3, false, false);
    var h = host(c);
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m2", "m3", "m4");
    node.pollOnce(h);
    assertThat(ids(h)).hasSize(3);
    mail.add("a@x.com", "s4", "t", "INBOX");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m2", "m3", "m4", "m5");
  }

  @Test
  void theCursorLivesInNodeContextSoARestartCarriesOn() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m1");
    mail.add("a@x.com", "two", "t", "INBOX");
    // A new node instance after a restart, with the same node context.
    new GmailIn(fake.source()).pollOnce(h);
    assertThat(ids(h)).containsExactly("m1", "m2");
  }

  @Test
  void aLabelAndASearchBothHaveToMatch() throws Exception {
    var h = host(config("INBOX", "from:billing", "from-now", false));
    node.pollOnce(h);
    mail.add("billing@x.com", "bill", "t", "INBOX");
    mail.add("friend@x.com", "hi", "t", "INBOX");
    mail.add("billing@x.com", "promo", "t", "CATEGORY_PROMOTIONS");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  @Test
  void aLabelAddedLaterSendsTheMailToo() throws Exception {
    String early = mail.add("a@x.com", "early", "t");
    var plain = host(config("Label_7", null, "from-now", false));
    var also = host(config("Label_7", null, "from-now", true));
    node.pollOnce(plain);
    node.pollOnce(also);
    mail.labelAdded(early, "Label_7");
    mail.add("a@x.com", "fresh", "t", "Label_7");
    node.pollOnce(plain);
    node.pollOnce(also);
    assertThat(ids(plain)).containsExactly("m2");
    assertThat(ids(also)).containsExactly("m1", "m2");
  }

  @Test
  void anExpiredHistoryIdResyncsAndCatchesUpWithoutRepeats() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    String a = mail.add("a@x.com", "before", "t", "INBOX");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly(a);
    // The poll time is then moved back: the mails below came while the server was away.
    var cursor =
        (tools.jackson.databind.node.ObjectNode)
            h.context(Context.Level.NODE).get(GmailIn.CURSOR).deepCopy();
    cursor.put("polledAt", 1_700_000_000_000L + 1500);
    h.context(Context.Level.NODE).set(GmailIn.CURSOR, cursor);
    mail.add("a@x.com", "gone1", "t", "INBOX");
    mail.add("a@x.com", "gone2", "t", "INBOX");
    mail.oldestHistory = mail.historyId + 100; // Gmail dropped everything we knew
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly(a, "m2", "m3");
    assertThat(h.logLines).anyMatch(l -> l.contains("resyncing"));
    // And it carries on from the new history id.
    mail.oldestHistory = 0;
    mail.add("a@x.com", "after", "t", "INBOX");
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly(a, "m2", "m3", "m4");
  }

  @Test
  void aMailDeletedBeforeItIsFetchedIsSkipped() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    String gone = mail.add("a@x.com", "gone", "t", "INBOX");
    mail.add("a@x.com", "kept", "t", "INBOX");
    mail.messages.remove(gone);
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m2");
    // Deleted, so nothing is lost: a warn line, no alarm.
    assertThat(h.logLines).anyMatch(l -> l.startsWith("warn: Mail " + gone + " was deleted"));
    assertThat(h.alarms).isEmpty();
  }

  @Test
  void aDisabledTriggerDoesNotLoseMailBecauseTheCursorStays() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    h.disabled = true;
    assertThatThrownBy(() -> node.pollOnce(h)).isInstanceOf(com.modcron.node.TriggerDisabled.class);
    h.disabled = false;
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  /**
   * A refusal that comes after the stop (the engine ends a wait for room at a stop with one) is not
   * a busy flow: no alarm, no line, nothing sent, and the next start carries on from the same place.
   */
  @Test
  void aRefusalAfterTheStopRaisesNoAlarm() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    h.beforeRefusal = () -> node.stop(h);
    h.backedUp = "'t' was stopped while its message waited for room in 'b'; nothing was emitted";
    node.tick(h);
    Thread.interrupted(); // the tick ran on this thread
    assertThat(h.alarm).isNull();
    assertThat(h.logLines).noneMatch(l -> l.contains("Polling Google was refused room"));
    assertThat(h.emitted).isEmpty();
    h.backedUp = null;
    h.beforeRefusal = null;
    var again = new GmailIn(fake.source()); // a new start carries on from the saved place
    again.tick(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  /**
   * A flow that is backed up refuses the mail: the poll says so in the log and the alarm, the place
   * stays, and the next poll after the flow takes messages again sends it once and clears the alarm.
   */
  @Test
  void aBackedUpFlowRaisesTheAlarmAndLosesNoMail() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    String why = "The inbox of Output out is closed for want of memory";
    h.backedUp = why + "."; // no full stop before the bracket
    node.tick(h);
    node.tick(h);
    String text =
        "Polling Google was refused room, so it keeps its place and tries again at the next poll ("
            + why
            + ")";
    assertThat(h.alarm).isEqualTo(text);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + text)).hasSize(2);
    assertThat(h.emitted).isEmpty();
    h.backedUp = null;
    node.tick(h);
    assertThat(ids(h)).containsExactly("m1");
    assertThat(h.alarm).isNull();
    node.tick(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  /** Polled by hand while the flow is backed up: the caller is told, and the alarm is raised. */
  @Test
  void aBackedUpFlowFailsAPollByHandInWords() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    h.backedUp = "the inbox of Output out is closed for want of memory";
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessage("The server has no room for this now: the inbox of Output out is closed for want of memory");
    assertThat(h.alarm).startsWith("Polling Google was refused room").contains("the inbox of Output out");
    h.backedUp = null;
    node.tick(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  @Test
  void changingTheLabelStartsAgain() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    var h2 = new TestHost<>(config("Label_7", null, "from-now", false));
    h2.contexts.putAll(h.contexts);
    mail.add("a@x.com", "x", "t", "Label_7");
    node.pollOnce(h2);
    assertThat(h2.emitted).isEmpty();
    assertThat(h2.context(Context.Level.NODE).get(GmailIn.CURSOR).get("filter").asString())
        .startsWith("Label_7|");
  }

  @Test
  void downloadsAttachmentsOnRequest() throws Exception {
    var c = new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, true);
    var h = host(c);
    node.pollOnce(h);
    String id = mail.add("a@x.com", "f", "t", "INBOX");
    mail.attach(id, "x.txt", "text/plain", "hey".getBytes(StandardCharsets.UTF_8));
    node.pollOnce(h);
    var m = (com.modcron.node.Message) h.emitted.getFirst()[1];
    assertThat(new String(m.attachments().get("x.txt").copyBytes(), StandardCharsets.UTF_8))
        .isEqualTo("hey");
  }

  /**
   * An attachment that cannot be fetched used to skip the whole mail (or, on
   * a 404, pass it over as deleted). The mail is now sent without it, listing what was left out.
   */
  @Test
  void anAttachmentThatCannotBeFetchedIsLeftOutAndTheMailIsStillSent() throws Exception {
    var c = new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, true);
    var h = host(c);
    h.recordFailures = true;
    node.tick(h);
    String id = mail.add("a@x.com", "f", "t", "INBOX");
    mail.attach(id, "ok.txt", "text/plain", "hey".getBytes(StandardCharsets.UTF_8));
    mail.attach(id, "gone.txt", "text/plain", "x".getBytes(StandardCharsets.UTF_8));
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + id + "/attachments/att-" + id + "-gone.txt",
        s -> FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    node.tick(h);
    assertThat(ids(h)).containsExactly(id);
    var m = (com.modcron.node.Message) h.emitted.getFirst()[1];
    assertThat(m.attachments()).containsOnlyKeys("ok.txt");
    JsonNode leftOut = m.payload().get("attachmentsLeftOut");
    assertThat(leftOut).hasSize(1);
    assertThat(leftOut.get(0).get("name").asString()).isEqualTo("gone.txt");
    assertThat(leftOut.get(0).get("reason").asString()).startsWith("Gmail no longer has it");
    assertThat(h.logLines).anyMatch(l -> l.startsWith("warn: Mail " + id + " is sent without 1"));
    assertThat(h.logLines).noneMatch(l -> l.contains("was deleted") || l.contains("Skipped"));
    assertThat(h.alarm).isNull();
  }

  @Test
  void aRenamedAttachmentIsListedUnderItsNewNameWithItsOriginalName() throws Exception {
    var h = host(new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, true));
    node.tick(h);
    String id = mail.add("a@x.com", "f", "t", "INBOX");
    mail.attach(id, "a.txt", "text/plain", "one".getBytes(StandardCharsets.UTF_8));
    mail.attach(id, "a.txt", "text/plain", "two".getBytes(StandardCharsets.UTF_8));
    node.tick(h);
    var m = (com.modcron.node.Message) h.emitted.getFirst()[1];
    assertThat(m.attachments()).containsOnlyKeys("a.txt", "a (2).txt");
    JsonNode second = m.payload().get("attachments").get(1);
    assertThat(second.get("filename").asString()).isEqualTo("a (2).txt");
    assertThat(second.get("originalName").asString()).isEqualTo("a.txt");
  }

  @Test
  void anAttachmentThatFailsWhileGoogleIsOutOfReachIsTriedAgainWithTheMail() throws Exception {
    var c = new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, true);
    var h = host(c);
    h.recordFailures = true;
    node.tick(h);
    String id = mail.add("a@x.com", "f", "t", "INBOX");
    mail.attach(id, "a.txt", "text/plain", "hey".getBytes(StandardCharsets.UTF_8));
    var down = new java.util.concurrent.atomic.AtomicBoolean(true);
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + id + "/attachments/att-" + id + "-a.txt",
        s ->
            down.get()
                ? FakeGoogle.Answer.error(503, "UNAVAILABLE", "later")
                : FakeGoogle.Answer.ok(
                    "{\"data\":\""
                        + java.util.Base64.getUrlEncoder()
                            .encodeToString("hey".getBytes(StandardCharsets.UTF_8))
                        + "\"}"));
    node.tick(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.alarm).contains("no usable answer from Google").contains("503");
    down.set(false);
    h.advance(java.time.Duration.ofMinutes(15));
    node.tick(h);
    var m = (com.modcron.node.Message) h.emitted.getFirst()[1];
    assertThat(m.attachments()).containsOnlyKeys("a.txt");
    assertThat(m.payload().has("attachmentsLeftOut")).isFalse();
  }

  @Test
  void theIntervalIsASettingWithAFloorOfFiveSeconds() {
    assertThat(PollingTrigger.intervalOf(null).toSeconds()).isEqualTo(60);
    assertThat(PollingTrigger.intervalOf(30).toSeconds()).isEqualTo(30);
    assertThat(PollingTrigger.intervalOf(1).toSeconds()).isEqualTo(5);
    List<Problem> p =
        node.validate(new GmailIn.Config("acc", "INBOX", null, 2, null, null, false, false), null);
    assertThat(p).extracting(Problem::field).containsExactly("pollSeconds");
    assertThat(node.validate(new GmailIn.Config("", "", null, 60, null, null, true, false), null))
        .extracting(Problem::field)
        .containsExactly("whenLabelAdded");
  }

  @Test
  void startPollsAtOnceOnATickOfTheEnginesScheduleAndStopEndsIt() throws Exception {
    mail.add("a@x.com", "there", "t", "INBOX");
    var c = new GmailIn.Config("acc", "INBOX", null, 60, "existing", 10, false, false);
    var h = host(c);
    h.clock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-17T08:00:00Z"), java.time.ZoneOffset.UTC);
    node.start(h);
    // The schedule counts from a last run one interval ago: its first tick is due at once.
    assertThat(h.every).isEqualTo(java.time.Duration.ofSeconds(60));
    assertThat(h.lastRun).isEqualTo(h.now().minus(h.every));
    for (int i = 0; i < 100 && h.emitted.isEmpty(); i++) {
      Thread.sleep(50);
    }
    node.stop(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  @Test
  void aStartOnTheSavedPlaceOfTheReleasedVersionPollsAtOnceWithNothingLostOrTwice()
      throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    node.pollOnce(h); // the node context as the released version saved it: m1 sent
    assertThat(ids(h)).containsExactly("m1");
    mail.add("a@x.com", "two", "t", "INBOX");
    var started = new GmailIn(fake.source()); // the new code, started on that context
    started.start(h);
    for (int i = 0; i < 100 && ids(h).size() < 2; i++) {
      Thread.sleep(50);
    }
    started.stop(h);
    assertThat(ids(h)).containsExactly("m1", "m2");
    new GmailIn(fake.source()).pollOnce(h); // the place moved past m2: nothing again
    assertThat(ids(h)).containsExactly("m1", "m2");
  }

  /**
   * A mail over the 10 MB answer limit can never be sent: it is skipped at
   * once, visibly (the node's alarm names it until the next poll that works).
   */
  @Test
  void aMailOverTheAnswerLimitIsSkippedAtOnceWithAnAlarm() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    String before = mail.add("a@x.com", "before", "t", "INBOX");
    String big = mail.add("reports@x.com", "nightly report", "x".repeat(8_000_000), "INBOX");
    String next = mail.add("anna@x.com", "invoice", "hello", "INBOX");
    node.tick(h);
    assertThat(ids(h)).containsExactly(before, next);
    String skipped =
        "Skipped mail "
            + big
            + " \"nightly report\": it is not sent, as it is too large (The answer is larger than"
            + " 10 MB)";
    assertThat(h.logLines).contains("warn: " + skipped);
    assertThat(h.alarm).isEqualTo(skipped);
    assertThat(h.context(Context.Level.NODE).get(GmailIn.CURSOR).get("historyId").asString())
        .isEqualTo(String.valueOf(mail.historyId));
    assertThat(fake.seen("GET", FakeGmail.P + "/messages/" + before)).hasSize(1);
    node.tick(h); // the next poll that works clears the alarm
    assertThat(h.alarm).isNull();
    assertThat(ids(h)).containsExactly(before, next);
  }

  /** A refusal as a server gives it that can say "never"; no override on an older one. */
  static final class Refused extends com.modcron.node.Overloaded {
    private static final long serialVersionUID = 1L;
    private final boolean never;

    Refused(boolean never) {
      super("There is no room");
      this.never = never;
    }

    public boolean never() {
      return never;
    }
  }

  /** Read, but the flow can never take it: kept, it would hold up every later mail. */
  @Test
  void aMailTheServerCanNeverPassOnIsSkippedAndNamedAndOneRefusedForNowIsKept() throws Exception {
    boolean[] never = {false};
    var h =
        new TestHost<>(config("INBOX", null, "from-now", false)) {
          @Override
          public void emit(String output, com.modcron.node.Message message) {
            if (message.payload().path("subject").asString("").startsWith("huge")) {
              throw new Refused(never[0]);
            }
            super.emit(output, message);
          }
        };
    node.tick(h);
    String huge = mail.add("a@x.com", "huge " + "y".repeat(80), "t", "INBOX");
    String next = mail.add("a@x.com", "next", "t", "INBOX");
    node.tick(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.alarm).startsWith("Polling Google was refused room");
    never[0] = true;
    node.tick(h);
    if (GmailIn.never(new Refused(true))) {
      assertThat(ids(h)).containsExactly(next);
      assertThat(h.alarm)
          .startsWith("Skipped mail " + huge + " \"huge " + "y".repeat(45) + "…\": it is not sent");
    } else { // a server before Node API 0.21 cannot say "never": the mail is kept
      assertThat(h.emitted).isEmpty();
    }
  }

  /** A Gmail 500 on messages.get used to skip mails one by one. */
  @Test
  void a500OnOneMailWhileHistoryWorksSkipsNothingAndRaisesTheAlarm() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    String a = mail.add("a@x.com", "a", "t", "INBOX");
    String b = mail.add("a@x.com", "b", "t", "INBOX");
    var down = new java.util.concurrent.atomic.AtomicBoolean(true);
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + b,
        s ->
            down.get()
                ? FakeGoogle.Answer.error(500, "INTERNAL", "Backend Error")
                : FakeGoogle.Answer.ok(mail.messages.get(b).toString()));
    for (int i = 0; i < 10; i++) {
      node.tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(ids(h)).containsExactly(a);
    assertThat(h.logLines).noneMatch(l -> l.contains("Skipped mail"));
    assertThat(h.failures).isEmpty();
    assertThat(h.alarm).contains("no usable answer from Google").contains("500");
    down.set(false);
    node.tick(h);
    assertThat(ids(h)).containsExactly(a, b);
    assertThat(h.alarm).isNull();
    assertThat(fake.seen("GET", FakeGmail.P + "/messages/" + a)).hasSize(1);
  }

  @Test
  void onlyErrorsThatBelongToTheMailForGoodSkipIt() {
    assertThat(GmailIn.skipReason(new GoogleException(404, "NOT_FOUND", null, "x"))).isNull();
    assertThat(GmailIn.skipReason(new GoogleException(400, "INVALID_ARGUMENT", null, "x")))
        .isNotNull();
    assertThat(
            GmailIn.skipReason(new com.modcron.node.NodeError("The answer is larger than 10 MB")))
        .isNotNull();
    assertThat(GmailIn.skipReason(new IllegalStateException("no payload"))).isNotNull();
    for (int code : new int[] {401, 403, 429, 500, 502, 503, 504}) {
      assertThat(GmailIn.skipReason(new GoogleException(code, "X", null, "x"))).isNull();
    }
    assertThat(
            GmailIn.skipReason(
                new com.modcron.node.NodeError("Could not connect to Google (nothing was sent)")))
        .isNull();
    assertThat(
            GmailIn.skipReason(
                new com.modcron.node.NodeError("The call to Google took longer than 60 s")))
        .isNull();
  }

  @Test
  void signInAndThrottlingTroubleNeverSkipsAMail() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    String a = mail.add("a@x.com", "a", "t", "INBOX");
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + a,
        s -> FakeGoogle.Answer.rate(429, "rateLimitExceeded"));
    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> node.pollOnce(h)).isInstanceOf(GoogleException.class);
    }
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + a,
        s -> FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "no"));
    for (int i = 0; i < 5; i++) {
      assertThatThrownBy(() -> node.pollOnce(h)).isInstanceOf(GoogleException.class);
    }
    assertThat(h.logLines).noneMatch(l -> l.contains("Skipped mail"));
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + a,
        s -> FakeGoogle.Answer.ok(mail.messages.get(a).toString()));
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly(a);
  }

  /** It is no fault of Google's: the alarm says what to change, and the trigger goes on after. */
  @ParameterizedTest(name = "service {0}, label {1}")
  @CsvSource({"acc, Nope, There is no label", ", INBOX, No service is chosen"})
  void aSettingThatCannotBeUsedRaisesTheAlarmAndIsTriedAgain(
      String service, String label, String words) throws Exception {
    fake.on("GET", FakeGmail.P + "/labels", "{\"labels\":[]}");
    var h = host(new GmailIn.Config(service, label, null, 60, "from-now", 50, false, false));
    h.recordFailures = true;
    for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      assertThat(h.alarm)
          .startsWith("A setting of this node cannot be used: check its settings. Still trying")
          .contains(words);
      h.advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).filteredOn(l -> l.startsWith("warn: Polling Google failed")).hasSize(10);
  }

  /** A refused request used to stop the trigger after 5 polls, for ever, with no alarm. */
  @Test
  void aRefusedRequestNeverStopsTheTriggerAndItGoesOnByItself() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    String id = mail.add("a@x.com", "s", "t", "INBOX");
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    String answer =
        "{\"history\":[{\"id\":\"1001\",\"messagesAdded\":[{\"message\":{\"id\":\""
            + id
            + "\"}}]}],\"historyId\":\"1001\"}";
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s ->
            refused.get()
                ? FakeGoogle.Answer.error(400, "FAILED_PRECONDITION", "Bad request")
                : FakeGoogle.Answer.ok(answer));
    for (int i = 0; i < 3 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      assertThat(h.alarm).startsWith("Google refuses what this node asks for").contains("400");
      h.advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(h.failures).isEmpty();
    refused.set(false);
    node.tick(h);
    assertThat(h.alarm).isNull();
    assertThat(ids(h)).containsExactly(id);
  }

  /** A stopped trigger's poll ends between two steps, and loses nothing. */
  @Test
  void aStopEndsThePollBetweenTwoMailsAndTheNextStartCarriesOn() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h); // the first run
    for (int i = 0; i < 4; i++) {
      mail.add("a@x.com", "m" + i, "t", "INBOX");
    }
    fake.on(
        "GET",
        FakeGmail.P + "/messages/m2",
        s -> {
          node.stop(h); // stopped while the second mail is fetched: that call is interrupted
          return FakeGoogle.Answer.ok(mail.messages.get("m2").toString());
        });
    node.tick(h);
    Thread.interrupted(); // the tick ran on this thread
    assertThat(ids(h)).containsExactly("m1");
    assertThat(fake.seen("GET", FakeGmail.P + "/messages/m3")).isEmpty();
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.startsWith("warn:"));
    fake.on(
        "GET",
        FakeGmail.P + "/messages/m2",
        s -> FakeGoogle.Answer.ok(mail.messages.get("m2").toString()));
    var again = new GmailIn(fake.source()); // a new start carries on from the saved place
    again.tick(h);
    assertThat(ids(h)).containsExactly("m1", "m2", "m3", "m4");
  }

  @Test
  void aFailureLateInABigCatchUpRepeatsNothing() throws Exception {
    mail.pageSize = 500;
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    String failing = null;
    for (int i = 0; i < 600; i++) {
      String id = mail.add("a@x.com", "mail " + i, "t", "INBOX");
      if (i == 590) {
        failing = id;
      }
    }
    String f = failing;
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    fake.on(
        "GET",
        FakeGmail.P + "/messages/" + f,
        s ->
            calls.incrementAndGet() <= 4
                ? FakeGoogle.Answer.error(500, "INTERNAL", "Backend Error")
                : FakeGoogle.Answer.ok(mail.messages.get(f).toString()));
    assertThatThrownBy(() -> node.pollOnce(h)).isInstanceOf(GoogleException.class);
    assertThat(h.emitted).hasSize(590);
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(600);
    assertThat(ids(h)).doesNotHaveDuplicates();
    assertThat(fake.seen("GET", FakeGmail.P + "/messages/m1")).hasSize(1);
  }

  @Test
  void aStopBetweenTheTwoWritesOfANewPlaceLosesNothing() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.pollOnce(h);
    var before = h.context(Context.Level.NODE).get(GmailIn.CURSOR).deepCopy();
    mail.add("a@x.com", "a", "t", "INBOX");
    h.disabled = true; // the poll moves the place, then cannot send
    assertThatThrownBy(() -> node.pollOnce(h)).isInstanceOf(com.modcron.node.TriggerDisabled.class);
    // As if the server stopped after the list of mail to send was written, but not the place.
    h.context(Context.Level.NODE).set(GmailIn.CURSOR, before);
    h.disabled = false;
    node.pollOnce(h);
    assertThat(ids(h)).containsExactly("m1");
  }

  /** A Gmail In whose calls go to a closed port while {@code down} is true. */
  private GmailIn withOutage(java.util.concurrent.atomic.AtomicBoolean down) throws Exception {
    int closed;
    try (var socket = new java.net.ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    return new GmailIn(
        new ClientSource() {
          @Override
          public GoogleClient client(com.modcron.node.NodeHost<?> host, String service) {
            throw new AssertionError("a trigger asks for a client signed with its token");
          }

          @Override
          public GoogleClient client(
              com.modcron.node.NodeHost<?> host,
              String service,
              GoogleClient.Sleeper wait,
              TokenSource tokens) {
            return TestHttp.google(
                tokens,
                down.get() ? "http://127.0.0.1:" + closed : fake.base(),
                3,
                fake.sleeps::add);
          }
        });
  }

  /** Outage rule: Google out of reach never fails the trigger. */
  @Test
  void anOutageNeverFailsTheTriggerAndLogsOneLineAtItsStartAndOneAtItsEnd() throws Exception {
    var down = new java.util.concurrent.atomic.AtomicBoolean();
    GmailIn n = withOutage(down);
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    h.clock =
        java.time.Clock.fixed(
            java.time.Instant.parse("2026-12-03T01:02:00Z"), java.time.ZoneOffset.UTC);
    n.tick(h);
    down.set(true);
    for (int i = 0; i < 10; i++) {
      n.tick(h);
      h.advance(java.time.Duration.ofMinutes(15)); // past any back-off, so each tick polls
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: Could not reach Google")))
        .hasSize(10);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("error: ")))
        .singleElement()
        .asString()
        .startsWith(
            "error: Test node has not reached Google since 01:02 UTC (Could not connect to Google")
        .endsWith("; still retrying");
    // The node's alarm is raised at every try, always with the same text, and stays up.
    assertThat(h.alarms).hasSize(10);
    assertThat(h.alarms.stream().distinct())
        .singleElement()
        .asString()
        .startsWith("Test node has not reached Google since 01:02 UTC (");
    assertThat(h.alarm).isNotNull();
    int cleared = h.alarmsCleared.get();
    String m = mail.add("a@x.com", "during", "t", "INBOX");
    down.set(false);
    n.tick(h);
    assertThat(ids(h)).containsExactly(m);
    assertThat(
            h.logLines.stream().filter(l -> l.startsWith("info: Test node reached Google again")))
        .containsExactly("info: Test node reached Google again after 150 minutes");
    assertThat(h.alarm).isNull();
    assertThat(h.alarmsCleared.get()).isGreaterThan(cleared);
    n.tick(h);
    assertThat(h.logLines.stream().filter(l -> l.contains("reached Google again"))).hasSize(1);
  }

  @Test
  void whileGoogleAnswersNotNowTheWaitGrowsToFifteenMinutesAndNoMore() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    h.clock =
        java.time.Clock.fixed(
            java.time.Instant.parse("2026-12-03T01:00:00Z"), java.time.ZoneOffset.UTC);
    node.tick(h);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(503, "UNAVAILABLE", "later"));
    int tries = 0;
    for (int i = 0; i < 12; i++) { // 2 s, 4 s ... 1024 s: the waits reach the cap
      node.tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    tries = (int) h.logLines.stream().filter(l -> l.startsWith("warn: No usable answer")).count();
    assertThat(tries).isEqualTo(12);
    assertThat(h.logLines.getLast()).contains("next in about 900 s");
    node.tick(h); // a try now; the next is 15 minutes (less half an interval) later
    h.advance(java.time.Duration.ofMinutes(14));
    node.tick(h);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: No usable answer"))).hasSize(13);
    h.advance(java.time.Duration.ofSeconds(30));
    node.tick(h);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: No usable answer"))).hasSize(14);
    assertThat(h.failures).isEmpty();
  }

  /**
   * More tries could lock the account, so a refused sign-in ends the polling after 5, without
   * failing the trigger: Modcron would start a failed one again, which would sign in again.
   */
  @Test
  void a401RaisesTheAlarmAtOnceAndEndsThePollingAfterFive() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s ->
            refused.get()
                ? FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "Invalid Credentials")
                : FakeGoogle.Answer.ok("{\"historyId\":\"" + mail.historyId + "\"}"));
    node.tick(h);
    assertThat(h.alarm)
        .isEqualTo(
            "The service 'acc' may need signing in again: Google error 401 UNAUTHENTICATED:"
                + " Invalid Credentials");
    // A fresh token was asked for and tried once before.
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSize(2);
    for (int i = 2; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h); // at the normal interval: no back-off
    }
    assertThat(h.alarm).startsWith("The service 'acc' may need");
    node.tick(h);
    String stopped =
        "Polling has stopped: Google refused the sign-in 5 times. Sign the service 'acc' in again,"
            + " then reset the node. (Google error 401 UNAUTHENTICATED: Invalid Credentials)";
    assertThat(h.alarm).isEqualTo(stopped);
    int calls = fake.seen("GET", FakeGmail.P + "/history").size();
    h.advance(java.time.Duration.ofHours(1));
    node.tick(h);
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSize(calls);
    assertThat(h.alarm).isEqualTo(stopped);
    assertThat(h.failures).isEmpty();
    refused.set(false);
    node.trigger(h, null); // a poll by hand that works starts the polling again
    assertThat(h.alarm).isNull();
    calls = fake.seen("GET", FakeGmail.P + "/history").size();
    node.tick(h);
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSizeGreaterThan(calls);
  }

  /** An outage says nothing of the sign-in; an answer that got past it does. */
  @Test
  void anOutageKeepsTheCountOfRefusedSignInsAndAnyOtherAnswerStartsItAgain() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    int[] code = {401};
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(code[0], "X", "answer " + code[0]));
    for (int next : new int[] {401, 401, 404, 401, 401, 409, 401, 401}) {
      code[0] = next;
      node.tick(h);
      h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    }
    // 404 on the history is a fresh start for Gmail In, so a poll that worked
    assertThat(h.alarm).startsWith("The service 'acc' may need signing in again");
    code[0] = 401;
    node.tick(h);
    assertThat(h.alarm).startsWith("Polling has stopped");
  }

  @Test
  void anErrorAnswerEndsTheOutageAndItsAlarm() throws Exception {
    var down = new java.util.concurrent.atomic.AtomicBoolean();
    GmailIn n = withOutage(down);
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    n.tick(h);
    down.set(true);
    for (int i = 0; i < 8; i++) {
      n.tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(h.alarm).isNotNull();
    down.set(false);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(400, "FAILED_PRECONDITION", "Precondition check failed"));
    int cleared = h.alarmsCleared.get();
    n.tick(h); // Google answers, if with an error: the outage is over, and so is its wait
    assertThat(h.alarm).startsWith("Google refuses what this node asks for");
    assertThat(h.alarmsCleared).hasValue(cleared + 1);
    assertThat(h.logLines).anyMatch(l -> l.startsWith("info: Test node reached Google again"));
    n.tick(h); // no 15-minute wait left over: the next tick polls
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: Polling Google failed")))
        .hasSize(2);
    assertThat(h.failures).isEmpty();
  }

  /** Nothing is asked of Google while signed out, so no number of polls ends the polling. */
  @Test
  void aSignedOutServiceNeverStopsTheTriggerAndASignInAloneStartsItAgain() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    fake.signedOut = true;
    mail.add("a@x.com", "while signed out", "t", "INBOX");
    int asked = fake.seen.size();
    for (int i = 0; i < 3 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      assertThat(h.alarm)
          .isEqualTo(
              "Google is not signed in yet: open the service 'acc' in Settings › Services and press"
                  + " Sign in. The trigger goes on by itself after that.");
    }
    assertThat(fake.seen).hasSize(asked);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: Google is not signed in yet")))
        .hasSize(1);
    fake.signedOut = false;
    node.tick(h); // the next poll, with no reset
    node.tick(h);
    assertThat(h.emitted).hasSize(1);
    assertThat(h.alarm).isNull();
    assertThat(h.failures).isEmpty();
  }

  /** Being signed out says nothing of refused sign-ins: it neither adds to their count nor ends it. */
  @Test
  void pollsWhileSignedOutLeaveTheCountOfRefusedSignInsAsItIs() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "no"));
    for (int i = 1; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
    }
    fake.signedOut = true;
    for (int i = 0; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
    }
    assertThat(h.alarm).startsWith("Google is not signed in yet");
    fake.signedOut = false;
    node.tick(h); // the 5th refusal
    assertThat(h.alarm).startsWith("Polling has stopped: Google refused the sign-in 5 times.");
  }

  /** The wait of an outage does not hold up the first poll after a sign-in. */
  @Test
  void signedOutDuringAnOutageTheTriggerPollsAtItsIntervalAgain() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    int[] code = {503};
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> code[0] == 0 ? mail.history(s) : FakeGoogle.Answer.error(code[0], "X", "later"));
    node.tick(h);
    fake.signedOut = true;
    h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    node.tick(h);
    assertThat(h.alarm).startsWith("Google is not signed in yet");
    assertThat(h.logLines).noneMatch(l -> l.contains("reached Google again"));
    fake.signedOut = false;
    code[0] = 0;
    node.tick(h); // at once: no wait left over
    assertThat(h.logLines).anyMatch(l -> l.contains("reached Google again"));
    assertThat(h.alarm).isNull();
  }

  /** A 403 got past the sign-in, so the refusals before it say nothing of the ones after. */
  @Test
  void anAccountWithoutRightsStartsTheCountOfRefusedSignInsAgain() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    int[] code = {0};
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(code[0], "X", "answer " + code[0]));
    for (int next : new int[] {401, 401, 401, 401, 403, 401}) {
      code[0] = next;
      node.tick(h);
      h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    }
    assertThat(h.alarm).startsWith("The service 'acc' may need signing in again");
  }

  @Test
  void theSubjectOfASkippedMailIsOneLineInTheAlarm() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    mail.add("a@x.com", "two\r\n lines\u0007 here", "x".repeat(8_000_000), "INBOX");
    node.tick(h);
    assertThat(h.alarm).contains(" \"two lines here\": it is not sent");
  }

  @Test
  void a403NamesBothCausesInTheAlarmAndNeverStopsTheTrigger() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "Insufficient Permission"));
    node.tick(h);
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSize(2); // once with a fresh token
    String alarm =
        "Google refused access: give the account of the service 'acc' rights to this mailbox,"
            + " calendar or folder, or sign it in again. Still trying. (Google error 403"
            + " PERMISSION_DENIED: Insufficient Permission)";
    for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
      assertThat(h.alarm).isEqualTo(alarm);
      int calls = fake.seen("GET", FakeGmail.P + "/history").size();
      h.advance(PollingTrigger.MAX_OPERATOR_WAIT);
      node.tick(h);
      assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSizeGreaterThan(calls);
    }
    assertThat(h.failures).isEmpty();
  }

  /** What Google asks for in Retry-After counts between polls too, up to the longest wait. */
  @Test
  void theNextPollWaitsAsLongAsGoogleAsks() throws Exception {
    var h = host(config("INBOX", null, "from-now", false));
    node.tick(h);
    String[] ask = {"600"};
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s ->
            new FakeGoogle.Answer(
                503, "{\"error\":{\"code\":503}}", java.util.Map.of("Retry-After", ask[0])));
    h.advance(java.time.Duration.ZERO); // the clock stands still from here
    node.tick(h);
    int calls = fake.seen("GET", FakeGmail.P + "/history").size();
    h.advance(java.time.Duration.ofMinutes(9));
    node.tick(h);
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSize(calls);
    ask[0] = "86400";
    h.advance(java.time.Duration.ofMinutes(1));
    node.tick(h);
    int more = fake.seen("GET", FakeGmail.P + "/history").size();
    assertThat(more).isGreaterThan(calls);
    h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    node.tick(h);
    assertThat(fake.seen("GET", FakeGmail.P + "/history")).hasSizeGreaterThan(more);
  }

  @Test
  void triggeredByHandDuringAnOutageItTriesAtOnceAndReportsTheRealError() throws Exception {
    var down = new java.util.concurrent.atomic.AtomicBoolean();
    GmailIn n = withOutage(down);
    var h = host(config("INBOX", null, "from-now", false));
    h.recordFailures = true;
    n.tick(h);
    down.set(true);
    for (int i = 0; i < 8; i++) {
      n.tick(h); // the waits grow beyond the interval: later ticks are skipped
    }
    assertThatThrownBy(() -> n.trigger(h, null))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessageStartingWith("Could not connect to Google (nothing was sent)");
    down.set(false);
    n.trigger(h, null);
    assertThat(h.logLines).anyMatch(l -> l.startsWith("info: Test node reached Google again"));
    assertThat(h.failures).isEmpty();
  }

  @Test
  void failuresAreToldApartByWhoCanEndThem() {
    var unreachable = PollingTrigger.Trouble.UNREACHABLE;
    var outage = PollingTrigger.Trouble.OUTAGE;
    var signIn = PollingTrigger.Trouble.SIGN_IN;
    var operator = PollingTrigger.Trouble.OPERATOR_MUST_CHANGE;
    var codes = new java.util.TreeMap<Integer, PollingTrigger.Trouble>();
    for (int c : new int[] {304, 408, 409, 423, 425, 429, 500, 502, 503, 504}) {
      codes.put(c, outage);
    }
    for (int c : new int[] {400, 403, 404, 410, 412}) {
      codes.put(c, operator);
    }
    codes.put(401, signIn);
    codes.forEach(
        (code, kind) ->
            assertThat(PollingTrigger.trouble(new GoogleException(code, "X", null, "x")))
                .as("status %s", code)
                .isEqualTo(kind));
    for (String reason : new String[] {"rateLimitExceeded", "dailyLimitExceeded"}) {
      assertThat(PollingTrigger.trouble(new GoogleException(403, "X", reason, "x")))
          .isEqualTo(outage);
    }
    assertThat(PollingTrigger.trouble(new NoAnswer("whatever", null))).isEqualTo(unreachable);
    assertThat(PollingTrigger.trouble(new BadSetting("whatever"))).isEqualTo(operator);
    // By type, never by the words (core's NeedsSigningIn).
    assertThat(PollingTrigger.trouble(new com.modcron.node.NeedsSigningIn("acc", "whatever")))
        .isEqualTo(PollingTrigger.Trouble.SIGNED_OUT);
    assertThat(
            PollingTrigger.trouble(
                new TokenUnavailable(
                    new com.modcron.node.NodeError("Service 'acc' is not signed in: timeout"))))
        .isEqualTo(unreachable);
    // Not known: never a reason to stop.
    assertThat(PollingTrigger.trouble(new com.modcron.node.NodeError("odd"))).isEqualTo(outage);
    assertThat(PollingTrigger.trouble(new IllegalStateException("odd"))).isEqualTo(outage);
  }
}
