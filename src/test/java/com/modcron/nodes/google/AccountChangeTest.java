// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The saved place belongs to the account it was saved under: a service now
 * signed in as another account starts afresh, and never calls Google with the old account's place
 * or with a token the account was not checked with. Through Gmail In and Drive In, on the shared
 * {@link PollingTrigger}. Gmail In reads the account from its profile ({@code emailAddress}).
 */
class AccountChangeTest {
  static final String SWITCHED =
      "The service 'acc' is now signed in as a different account (account-a \u2192 account-b):"
          + " starting afresh";
  static final String PROFILE = FakeGmail.P + "/profile";
  static final String HISTORY = FakeGmail.P + "/history";

  FakeGoogle fake;
  FakeGmail mail;
  GmailIn node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    mail = new FakeGmail(fake);
    fake.account = "account-a";
    node = new GmailIn(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static TestHost<GmailIn.Config> host(String firstRun) {
    var h =
        new TestHost<>(new GmailIn.Config("acc", "INBOX", null, 60, firstRun, 50, false, false));
    h.recordFailures = true;
    return h;
  }

  static List<String> ids(TestHost<?> h) {
    return h.emitted.stream()
        .map(e -> ((com.modcron.node.Message) e[1]).payload().get("id").asString())
        .toList();
  }

  static JsonNode cursor(TestHost<?> h) {
    return h.context(Context.Level.NODE).get(GmailIn.CURSOR);
  }

  static String account(TestHost<?> h) {
    JsonNode a = h.context(Context.Level.NODE).get(PollingTrigger.ACCOUNT);
    return a == null ? null : a.path("id").asString();
  }

  /** The history calls from {@code after} on that start at {@code historyId}. */
  List<FakeGoogle.Seen> historyFrom(String historyId, int after) {
    var calls = fake.seen("GET", HISTORY);
    return calls.subList(after, calls.size()).stream()
        .filter(s -> historyId.equals(s.q("startHistoryId")))
        .toList();
  }

  int calls(String path) {
    return fake.seen("GET", path).size();
  }

  static String bearer(FakeGoogle.Seen s) {
    return s.headers().get("authorization");
  }

  @Test
  void aDifferentAccountStartsAfreshAndNeverUsesTheOldPlace() throws Exception {
    var h = host("from-now");
    node.tick(h); // account A: its account is read, then the first run, from history id 1000
    assertThat(calls(PROFILE)).isEqualTo(2);
    assertThat(account(h)).isEqualTo("account-a");
    mail.add("a@x.com", "for A", "t", "INBOX");
    node.tick(h); // from the saved place: m1
    assertThat(ids(h)).containsExactly("m1");
    assertThat(calls(PROFILE)).isEqualTo(2); // the account is read once per token, not per poll
    String placeOfA = cursor(h).path("historyId").asString();
    assertThat(placeOfA).isEqualTo("1001");

    // The service is signed in again, as account B (a new token), whose mailbox is further on.
    fake.signInAs("account-b", "token-b");
    mail.historyId = 5000;
    int before = calls(HISTORY);
    node.tick(h);

    assertThat(historyFrom(placeOfA, before)).isEmpty(); // never A's place with B's token
    assertThat(calls(HISTORY)).isEqualTo(before); // a first run: no history call at all
    assertThat(fake.seen("GET", PROFILE).subList(2, 4))
        .extracting(AccountChangeTest::bearer)
        .containsOnly("Bearer token-b"); // B's account read, then B's first run
    assertThat(cursor(h).path("historyId").asString()).isEqualTo("5000");
    assertThat(account(h)).isEqualTo("account-b");
    assertThat(ids(h)).containsExactly("m1"); // from-now: quiet
    assertThat(h.logLines.stream().filter(l -> l.contains("different account")))
        .containsExactly("info: " + SWITCHED);
    assertThat(h.alarm).isEqualTo(SWITCHED); // until the next poll that works
    assertThat(h.failures).isEmpty();

    mail.add("b@x.com", "for B", "t", "INBOX");
    node.tick(h); // same account B: its place is used, no more reads, said only once
    assertThat(h.alarm).isNull();
    assertThat(historyFrom("5000", before)).hasSize(1);
    assertThat(ids(h)).containsExactly("m1", "m2");
    assertThat(calls(PROFILE)).isEqualTo(4);
    assertThat(h.logLines.stream().filter(l -> l.contains("different account"))).hasSize(1);
    assertThat(h.alarms.stream().filter(a -> a.contains("different account"))).hasSize(1);
  }

  @Test
  void triggeredByHandTheAccountIsCheckedToo() throws Exception {
    var h = host("from-now");
    node.trigger(h, null);
    fake.signInAs("account-b", "token-b");
    mail.historyId = 5000;
    int before = calls(HISTORY);
    node.trigger(h, null);
    assertThat(calls(HISTORY)).isEqualTo(before);
    assertThat(cursor(h).path("historyId").asString()).isEqualTo("5000");
    assertThat(h.alarm).isEqualTo(SWITCHED);
  }

  @Test
  void existingEmitsTheNewAccountsMailAgain() throws Exception {
    mail.add("a@x.com", "one", "t", "INBOX");
    mail.add("a@x.com", "two", "t", "INBOX");
    var h = host("existing");
    node.tick(h);
    assertThat(ids(h)).containsExactly("m1", "m2");
    fake.signInAs("account-b", "token-b");
    node.tick(h);
    // The fake's one mailbox stands for B's: its mail is sent again, not taken as already sent.
    assertThat(ids(h)).containsExactly("m1", "m2", "m1", "m2");
  }

  @Test
  void aRenewedTokenOfTheSameAccountKeepsThePlace() throws Exception {
    var h = host("from-now");
    node.tick(h);
    fake.token = "test-token-2"; // the server renewed the token: same account
    mail.add("a@x.com", "new", "t", "INBOX");
    node.tick(h);
    assertThat(calls(PROFILE)).isEqualTo(3); // one more account read, for the new token
    assertThat(historyFrom("1000", 0)).hasSize(1); // the place was used
    assertThat(ids(h)).containsExactly("m1");
    assertThat(h.logLines).noneMatch(l -> l.contains("different account"));
    assertThat(h.alarms).isEmpty();
  }

  @Test
  void anUpgradedNodeAdoptsTheAccountQuietlyThenTheFenceHolds() throws Exception {
    // The node context as the code before the account check saved it: the same cursor, no account beside it.
    var h = host("from-now");
    node.tick(h);
    mail.add("a@x.com", "before the upgrade", "t", "INBOX");
    node.tick(h);
    h.context(Context.Level.NODE).delete(PollingTrigger.ACCOUNT);
    JsonNode saved = cursor(h).deepCopy();
    h.logLines.clear();

    var upgraded = new GmailIn(fake.source()); // the new code, started on that context
    mail.add("a@x.com", "after the upgrade", "t", "INBOX");
    int before = calls(HISTORY);
    upgraded.tick(h);
    assertThat(historyFrom(saved.path("historyId").asString(), before)).hasSize(1); // same place
    assertThat(ids(h)).containsExactly("m1", "m2"); // no gap, no duplicate
    assertThat(account(h)).isEqualTo("account-a");
    assertThat(h.alarms).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.startsWith("info:") || l.startsWith("warn:"));

    // A real switch after that starts afresh and says so once.
    fake.signInAs("account-b", "token-b");
    mail.historyId = 5000;
    upgraded.tick(h);
    upgraded.tick(h);
    assertThat(cursor(h).path("historyId").asString()).isEqualTo("5000");
    assertThat(h.logLines.stream().filter(l -> l.contains("different account")))
        .containsExactly("info: " + SWITCHED);
    assertThat(h.alarms).containsExactly(SWITCHED);
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aNewNodeRecordsItsAccountQuietly() throws Exception {
    var h = host("from-now");
    node.tick(h);
    assertThat(account(h)).isEqualTo("account-a");
    assertThat(h.logLines).noneMatch(l -> l.contains("account"));
    assertThat(h.alarms).isEmpty();
  }

  @Test
  void aFailedReadNeverFallsBackToTheSavedPlace() throws Exception {
    var h = host("from-now");
    node.tick(h);
    fake.token = "test-token-2"; // a new token: the account is read again
    fake.on("GET", PROFILE, s -> FakeGoogle.Answer.error(503, "UNAVAILABLE", "later"));
    int before = calls(HISTORY);
    node.tick(h);
    assertThat(calls(HISTORY)).isEqualTo(before); // no call with the place
    assertThat(h.alarm).contains("no usable answer from Google since");
    assertThat(cursor(h).path("historyId").asString()).isEqualTo("1000"); // kept, not used
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aReadRefusedWith401RaisesTheSignInAlarm() throws Exception {
    var h = host("from-now");
    node.tick(h);
    fake.token = "test-token-2";
    fake.on("GET", PROFILE, s -> FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "no"));
    int before = calls(HISTORY);
    node.tick(h);
    assertThat(calls(HISTORY)).isEqualTo(before);
    assertThat(h.alarm).startsWith("The service 'acc' may need signing in again");
  }

  @Test
  void aServiceNobodyHasSignedInIsSaidAsANextStepWithNoIdsOfTheServer() {
    var h = host("from-now");
    h.signedOut = true;
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> Accounts.tokens(h, "acc").accessToken())
        .isInstanceOf(com.modcron.node.NeedsSigningIn.class)
        .hasMessage("Google is not signed in yet: open the service 'acc' in Settings › Services and press Sign in.");
  }

  @Test
  void everyCallOfAPollCarriesTheTokenTheAccountWasCheckedWith() throws Exception {
    var h = host("from-now");
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    // Signed in again as B while A's poll is between its history call and the mail's.
    fake.on(
        "GET",
        HISTORY,
        s -> {
          fake.signInAs("account-b", "token-b");
          return mail.history(s);
        });
    int before = fake.seen.size();
    node.tick(h);
    assertThat(fake.seen.subList(before, fake.seen.size()))
        .extracting(AccountChangeTest::bearer)
        .containsOnly("Bearer test-token");
    assertThat(ids(h)).containsExactly("m1");
    assertThat(account(h)).isEqualTo("account-a");
  }

  @Test
  void aRefusedTokenPartWayIsReplacedOnlyByOneOfTheSameAccount() throws Exception {
    var h = host("from-now");
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    refuseMailOf("test-token", "test-token-2", "account-a");
    node.tick(h);
    var gets = fake.seen("GET", FakeGmail.P + "/messages/[^/]+");
    assertThat(gets)
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer test-token", "Bearer test-token-2");
    assertThat(ids(h)).containsExactly("m1");
    assertThat(h.alarm).isNull();
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aRefusedTokenPartWayReplacedByAnotherAccountsEndsThePollAndStartsAfresh() throws Exception {
    var h = host("from-now");
    node.tick(h);
    mail.add("a@x.com", "one", "t", "INBOX");
    refuseMailOf("test-token", "token-b", "account-b");
    int before = fake.seen.size();
    node.tick(h);
    // After the 401 nothing more of A's place: B's token only reads B's account and first run.
    assertThat(fake.seen.subList(before, fake.seen.size()))
        .filteredOn(s -> "Bearer token-b".equals(bearer(s)))
        .extracting(FakeGoogle.Seen::path)
        .allMatch(p -> p.equals(PROFILE) || p.equals(FakeGmail.P + "/labels"));
    assertThat(ids(h)).isEmpty(); // m1 was A's; B starts from now
    assertThat(account(h)).isEqualTo("account-b");
    assertThat(h.alarm).isEqualTo(SWITCHED);
    assertThat(h.failures).isEmpty();
  }

  /**
   * The mail's fetch with {@code refused} is answered 401, by when the server's current token is
   * {@code next}, of {@code nextAccount}.
   */
  void refuseMailOf(String refused, String next, String nextAccount) {
    fake.on(
        "GET",
        FakeGmail.P + "/messages/[^/]+",
        s -> {
          if (("Bearer " + refused).equals(bearer(s))) {
            fake.signInAs(nextAccount, next);
            return FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "Expired");
          }
          return mail.get(s);
        });
  }

  @Test
  void driveInDoesNotUseTheOldAccountsPageToken() throws Exception {
    driveRoutes();
    var drive = new DriveIn(fake.source());
    var h = new TestHost<>(new DriveIn.Config("acc", null, null, false, 60));
    h.recordFailures = true;
    drive.tick(h);
    drive.tick(h);
    fake.signInAs("account-b", "token-b");
    int before = calls("/drive/v3/changes");
    drive.tick(h);
    drive.tick(h);
    var after = fake.seen("GET", "/drive/v3/changes");
    assertThat(after.subList(before, after.size()))
        .extracting(s -> s.q("pageToken"))
        .containsExactly("account-b-1");
    assertThat(h.alarms).containsExactly(SWITCHED);
    assertThat(fake.accountLookups).hasSize(2); // Drive's about: once per token
  }

  @Test
  void anAccountThatCannotBeReadLeavesThePlaceInUseAndSaysSoOnce() throws Exception {
    driveRoutes();
    // Signed in with scopes that do not reach Drive's about (or Google refuses it).
    fake.on("GET", "/drive/v3/about", s -> FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "no"));
    var drive = new DriveIn(fake.source());
    var h = new TestHost<>(new DriveIn.Config("acc", null, null, false, 60));
    h.recordFailures = true;
    drive.tick(h);
    drive.tick(h);
    fake.token = "test-token-2";
    drive.tick(h);
    assertThat(fake.seen("GET", "/drive/v3/changes"))
        .extracting(s -> s.q("pageToken"))
        .containsExactly("account-a-1", "account-a-1"); // the place is used
    // Read once per token, one call each: a 403 is not sent again with the same token.
    assertThat(fake.seen("GET", "/drive/v3/about"))
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer test-token", "Bearer test-token-2");
    assertThat(h.logLines.stream().filter(l -> l.contains("Cannot read which account")))
        .hasSize(1)
        .allMatch(l -> l.startsWith("info: "));
    assertThat(h.alarms).isEmpty();
    assertThat(h.failures).isEmpty();
    assertThat(account(h)).isNull();
  }

  @Test
  void anAccountThatCanNoLongerBeReadAfterOneWasRecordedStartsAfreshOnce() throws Exception {
    // Calendar In: the account is the primary calendar's id. After a new sign-in that account
    // has none (404): it may be another account, so the old sync token is not used.
    var cal = new FakeCalendar(fake);
    cal.put("e1", "one", "2026-12-10T10:00:00Z");
    var node = new CalendarIn(fake.source());
    var h =
        new TestHost<>(
            new CalendarIn.Config("acc", "primary", "changes", 10, 60, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    assertThat(account(h)).isEqualTo("account-a");
    JsonNode placeOfA = h.context(Context.Level.NODE).get(CalendarIn.CURSOR).deepCopy();
    String syncOfA = placeOfA.path("syncToken").asString();

    fake.signInAs("account-b", "token-b");
    fake.on(
        "GET",
        "/calendar/v3/calendars/primary",
        s -> FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    int before = calls(FakeCalendar.EVENTS);
    node.tick(h);
    var after = fake.seen("GET", FakeCalendar.EVENTS);
    assertThat(after.subList(before, after.size()))
        .noneMatch(s -> syncOfA.equals(s.q("syncToken"))); // never A's place
    String text =
        "The service 'acc' is now signed in as a different account (account-a \u2192 an account"
            + " that cannot be read): starting afresh";
    assertThat(h.alarm).isEqualTo(text);
    assertThat(account(h)).isNull();

    node.tick(h); // the check is off now: the new place is used, nothing more is said
    assertThat(h.alarm).isNull();
    assertThat(h.alarms.stream().filter(a -> a.contains("different account"))).hasSize(1);
    assertThat(h.logLines.stream().filter(l -> l.contains("Cannot read which account"))).hasSize(1);
    assertThat(h.failures).isEmpty();
  }

  /** One trigger with its fake: something new can happen, and what was sent is told by its id. */
  record Watched(PollingTrigger<?> node, TestHost<?> host, String cursor, Runnable change) {
    @SuppressWarnings("unchecked")
    void tick() {
      ((PollingTrigger<Record>) node).tick((TestHost<Record>) host);
    }

    Watched startedAgain(PollingTrigger<?> fresh) {
      return new Watched(fresh, host, cursor, change);
    }

    JsonNode place() {
      return host.context(Context.Level.NODE).get(cursor).deepCopy();
    }
  }

  PollingTrigger<?> trigger(String which) {
    return switch (which) {
      case "gmail" -> new GmailIn(fake.source());
      case "calendar" -> new CalendarIn(fake.source());
      default -> new DriveIn(fake.source());
    };
  }

  Watched watched(String which) throws Exception {
    switch (which) {
      case "gmail" -> {
        return new Watched(
            trigger(which),
            host("from-now"),
            GmailIn.CURSOR,
            () -> mail.add("a@x.com", "new", "t", "INBOX"));
      }
      case "calendar" -> {
        var cal = new FakeCalendar(fake);
        var h =
            new TestHost<>(
                new CalendarIn.Config("acc", "primary", "changes", 10, 60, "from-now", false));
        return new Watched(
            trigger(which), h, CalendarIn.CURSOR, () -> cal.put("m1", "new", "2026-12-10T10:00:00Z"));
      }
      default -> {
        int[] changes = {0};
        fake.on(
            "GET",
            "/drive/v3/changes/startPageToken",
            s -> FakeGoogle.Answer.ok("{\"startPageToken\":\"" + changes[0] + "\"}"));
        fake.on(
            "GET",
            "/drive/v3/changes",
            s ->
                FakeGoogle.Answer.ok(
                    "{\"newStartPageToken\":\""
                        + changes[0]
                        + "\",\"changes\":["
                        + (Integer.parseInt(s.q("pageToken")) < changes[0]
                            ? "{\"fileId\":\"m1\",\"file\":{\"id\":\"m1\",\"parents\":[\"p\"]}}"
                            : "")
                        + "]}"));
        var h = new TestHost<>(new DriveIn.Config("acc", null, null, false, 60));
        return new Watched(trigger(which), h, DriveIn.CURSOR, () -> changes[0]++);
      }
    }
  }

  /**
   * Google refusing every call was taken for an account that cannot be read: the place was dropped,
   * and what came in until Google answered again was never sent.
   */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0}, {1}, {2}")
  @org.junit.jupiter.params.provider.CsvSource({
    "gmail, 403, a new token", "gmail, 404, a new token", "gmail, 403, a restart",
    "calendar, 403, a new token", "calendar, 404, a new token", "calendar, 403, a restart",
    "drive, 403, a new token", "drive, 404, a new token", "drive, 403, a restart"
  })
  void whileGoogleRefusesEveryCallThePlaceStaysAndNothingIsLost(
      String which, int status, String then) throws Exception {
    var w = watched(which);
    w.host().recordFailures = true;
    w.tick(); // the first run
    JsonNode place = w.place();
    w.change().run();
    fake.refuseWith = status;
    fake.refuseNext = Integer.MAX_VALUE;
    if (then.equals("a restart")) {
      w = w.startedAgain(trigger(which));
    } else {
      fake.token = "test-token-2"; // the server renewed it: the account is read again
    }
    for (int i = 0; i < 3; i++) {
      w.tick();
      assertThat(w.place()).isEqualTo(place);
      assertThat(account(w.host())).isEqualTo("account-a");
      assertThat(w.host().alarm).startsWith("Google refuse").contains("" + status);
      w.host().advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    fake.refuseNext = 0;
    w.tick();
    assertThat(ids(w.host())).containsExactly("m1");
    assertThat(w.host().alarm).isNull();
    assertThat(w.host().logLines)
        .noneMatch(l -> l.contains("different account") || l.contains("Cannot read"));
  }

  private static boolean carriesAPlace(FakeGoogle.Seen s) {
    return s.q("startHistoryId") != null || s.q("syncToken") != null || s.q("pageToken") != null;
  }

  /** Whose account it is cannot be told while all is refused: the place is kept, but never used. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"gmail", "calendar", "drive"})
  void anotherAccountWhoseCallsAreAllRefusedNeverUsesThePlaceAndIsFoundOutLater(String which)
      throws Exception {
    var w = watched(which);
    w.tick();
    JsonNode placeOfA = w.place();
    w.change().run();
    fake.signInAs("account-b", "token-b");
    fake.refuseNext = Integer.MAX_VALUE;
    for (int i = 0; i < 3; i++) {
      w.tick();
      w.host().advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(fake.refused).isNotEmpty().noneMatch(AccountChangeTest::carriesAPlace);
    assertThat(w.place()).isEqualTo(placeOfA);
    fake.refuseNext = 0;
    int before = fake.seen.size();
    w.tick();
    assertThat(fake.seen.subList(before, fake.seen.size()))
        .noneMatch(AccountChangeTest::carriesAPlace);
    assertThat(account(w.host())).isEqualTo("account-b");
    assertThat(w.host().alarm).isEqualTo(SWITCHED);
    assertThat(w.host().emitted).isEmpty();
  }

  /**
   * The usual way into such a trouble: the poll's own call is refused, so a current token is asked
   * for, and it is another one by then. Its account cannot be read either.
   */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0}, {1}")
  @org.junit.jupiter.params.provider.CsvSource({
    "gmail, 403", "calendar, 403", "drive, 403", "gmail, 401", "calendar, 401", "drive, 401"
  })
  void aNewTokenPartWayThroughAPollWhoseCallsAreAllRefusedKeepsThePlace(
      String which, int first) throws Exception {
    var w = watched(which);
    w.host().recordFailures = true;
    w.tick();
    JsonNode place = w.place();
    w.change().run();
    fake.before =
        s -> {
          boolean pollsOwn = carriesAPlace(s) && fake.refuseNext == 0;
          fake.refuseWith = pollsOwn ? first : 403;
          if (pollsOwn) {
            fake.token = "test-token-2";
            fake.refuseNext = Integer.MAX_VALUE;
          }
        };
    for (int i = 0; i < 3; i++) {
      w.tick();
      assertThat(w.place()).isEqualTo(place);
      assertThat(account(w.host())).isEqualTo("account-a");
      assertThat(w.host().alarm).startsWith("Google refused access");
      w.host().advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(fake.refused)
        .filteredOn(s -> "Bearer test-token-2".equals(bearer(s)))
        .isNotEmpty()
        .noneMatch(AccountChangeTest::carriesAPlace);
    fake.before = s -> {};
    fake.refuseNext = 0;
    w.tick();
    assertThat(ids(w.host())).containsExactly("m1");
    assertThat(w.host().alarm).isNull();
    assertThat(w.host().logLines).noneMatch(l -> l.contains("different account"));
  }

  /** The refusal ends between the account read and the call after it: the account is read again. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"gmail", "calendar", "drive"})
  void aRefusalThatEndsWithTheAccountReadLosesNothing(String which) throws Exception {
    var w = watched(which);
    w.tick();
    w.change().run();
    fake.token = "test-token-2";
    fake.refuseNext = 1;
    w.tick();
    assertThat(ids(w.host())).containsExactly("m1");
    assertThat(w.host().alarm).isNull();
    assertThat(account(w.host())).isEqualTo("account-a");
  }

  @Test
  void aSourceThatCannotSignWithTheGivenTokenIsRefusedBeforeAnyCall() throws Exception {
    // A source with only the older methods would sign with its own (unchecked) token: refused.
    ClientSource unpinned =
        new ClientSource() {
          @Override
          public GoogleClient client(com.modcron.node.NodeHost<?> host, String service) {
            return fake.client();
          }

          @Override
          public GoogleClient client(
              com.modcron.node.NodeHost<?> host, String service, GoogleClient.Sleeper wait) {
            return fake.client();
          }
        };
    var h = host("from-now");
    var node = new GmailIn(unpinned);
    node.tick(h);
    assertThat(fake.seen).isEmpty(); // no call went out
    assertThat(h.logLines).anyMatch(l -> l.contains("cannot sign with a given token"));
    assertThat(cursor(h)).isNull();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "403 rateLimitExceeded",
        "403 userRateLimitExceeded",
        "403 dailyLimitExceeded",
        "403 quotaExceeded",
        "429 rateLimitExceeded",
        "503 backendError"
      })
  void aThrottledOrFailingReadOfARecordedAccountKeepsThePlace(String answer) throws Exception {
    int code = Integer.parseInt(answer.split(" ")[0]);
    String reason = answer.split(" ")[1];
    var cal = new FakeCalendar(fake);
    cal.put("e1", "one", "2026-12-10T10:00:00Z");
    var node = new CalendarIn(fake.source());
    var h =
        new TestHost<>(
            new CalendarIn.Config("acc", "primary", "changes", 10, 60, "from-now", false));
    h.recordFailures = true;
    node.tick(h);
    assertThat(account(h)).isEqualTo("account-a");
    JsonNode placeOfA = h.context(Context.Level.NODE).get(CalendarIn.CURSOR).deepCopy();

    fake.token = "test-token-2"; // a new token: the account is read again, and Google refuses
    var refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
    fake.on(
        "GET",
        "/calendar/v3/calendars/primary",
        s ->
            refuse.get()
                ? FakeGoogle.Answer.rate(code, reason)
                : FakeGoogle.Answer.ok("{\"id\":\"account-a\"}"));
    int before = calls(FakeCalendar.EVENTS);
    node.tick(h);
    assertThat(calls(FakeCalendar.EVENTS)).isEqualTo(before); // the place is not used
    assertThat(h.alarm).contains("no usable answer from Google since"); // an outage
    assertThat(h.context(Context.Level.NODE).get(CalendarIn.CURSOR)).isEqualTo(placeOfA);
    assertThat(account(h)).isEqualTo("account-a");
    assertThat(h.logLines)
        .noneMatch(l -> l.contains("different account") || l.contains("Cannot read"));

    refuse.set(false); // Google answers again: the same account, the place carries on
    h.advance(java.time.Duration.ofMinutes(20)); // past the back-off
    node.tick(h);
    var after = fake.seen("GET", FakeCalendar.EVENTS);
    assertThat(after.subList(before, after.size()))
        .extracting(s -> s.q("syncToken"))
        .containsExactly(placeOfA.path("syncToken").asString());
    assertThat(h.alarm).isNull();
    assertThat(h.alarms).noneMatch(a -> a.contains("different account"));
    assertThat(h.failures).isEmpty();
  }

  void driveRoutes() {
    fake.on(
        "GET",
        "/drive/v3/changes/startPageToken",
        s -> FakeGoogle.Answer.ok("{\"startPageToken\":\"" + fake.account + "-1\"}"));
    fake.on(
        "GET",
        "/drive/v3/changes",
        s ->
            FakeGoogle.Answer.ok(
                "{\"changes\":[],\"newStartPageToken\":\"" + s.q("pageToken") + "\"}"));
  }
}
