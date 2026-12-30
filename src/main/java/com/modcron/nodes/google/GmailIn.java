// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.enc;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Overloaded;
import com.modcron.node.Problem;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "gmail-in",
    takesOutsideInput = true,
    name = "Gmail In",
    category = "google",
    icon = "mail-opened",
    description =
        "Sends one message into the flow for each new mail that has a label or matches a Gmail"
            + " search. It asks Gmail's history API for what changed since a saved history id, so"
            + " it can poll often and never misses or repeats a mail. The payload is the parsed"
            + " mail (id, threadId, labelIds, snippet, receivedAt, subject, from, fromAddress, to,"
            + " cc, replyTo, date, messageId, headers, text, html and the list of attachments);"
            + " with 'Download attachments' the files are also put into the message's"
            + " attachments; where a name is taken already, the next one is named 'name (2).ext',"
            + " and its entry in the list has that as filename and its own as originalName. The history id is kept in the node context, so a restart carries on"
            + " where it stopped. If Gmail has dropped that history id (it keeps them for about a"
            + " week), the node starts again from now and also emits the mail that arrived since"
            + " the last successful poll. On the first run it either emits the mail that is there"
            + " ('Emit existing mail', at most 'Existing mail limit', oldest first) or starts from"
            + " now. A search is applied on top of the label: new mail is found by history, then"
            + " checked against the search."
            + PollingTrigger.FAILURES_HELP
            + PollingTrigger.ACCOUNT_HELP
            + " If the account's email address is renamed, the trigger starts afresh once and says"
            + " so."
            + " The place is saved after each mail, so a failed poll sends nothing twice. A mail"
            + " is skipped only when it can never be sent (it is over the 10 MB answer limit, the"
            + " server says it can never pass it on, it cannot be read as a mail, or Gmail refuses its"
            + " id); the skip raises the node's alarm, naming the mail by its Gmail id (and its"
            + " subject if it was too large), until the next poll that works, with a warn line. A mail"
            + " deleted before it could be fetched is passed over with a warn line only. With"
            + " 'Download attachments', an attachment that cannot be fetched (too large, gone,"
            + " unreadable) is left out, the mail is sent without it and the payload lists it in"
            + " attachmentsLeftOut ({name, reason}), with a warn line."
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
// The engine finds the config type from the interface named here, not through PollingTrigger.
public class GmailIn extends PollingTrigger<GmailIn.Config> implements TriggerNode<GmailIn.Config> {
  static final String CURSOR = "gmail.cursor";
  static final String RECENT = "gmail.recent";
  static final int RECENT_KEEP = 500;

  /** The mail found but not sent yet, for the saved history id; the cursor's "done" counts it. */
  static final String PENDING = "gmail.pending";

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Label",
              kind = FieldKind.TEXT,
              defaultValue = "\"INBOX\"",
              help =
                  "Only mail with this label (id or name, for example INBOX, or Invoices). Empty"
                      + " for any mail.")
          String label,
      @Field(
              label = "Search",
              kind = FieldKind.TEXT,
              help =
                  "Optional Gmail search the mail must also match, for example 'from:billing@x.com"
                      + " has:attachment'.")
          String query,
      @Field(
              label = "Poll interval (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to ask Gmail. At least 5.")
          Integer pollSeconds,
      @Field(
              label = "First run",
              kind = FieldKind.SELECT,
              options = {"from-now", "existing"},
              defaultValue = "\"from-now\"",
              help =
                  "from-now: ignore mail that is already there. existing: emit the mail that is"
                      + " already there once (newest 'Existing mail limit' of it). The same applies"
                      + " when the service is signed in as a different account (starting afresh):"
                      + " from-now skips what happened in between; existing emits the new account's"
                      + " newest mail again, up to the limit.")
          String firstRun,
      @Field(
              label = "Existing mail limit",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen = "firstRun=existing",
              help = "The most existing mails to emit on the first run.")
          Integer existingLimit,
      @Field(
              label = "Also when the label is added",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Also emit mail that already existed and gets the label later (for example one"
                      + " that you star or move). Needs a label.")
          Boolean whenLabelAdded,
      @Field(
              label = "Download attachments",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Put the files of each mail into the message's attachments.")
          Boolean downloadAttachments) {}

  private final ClientSource clients;

  public GmailIn() {
    this(Accounts.SERVER);
  }

  GmailIn(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  Duration interval(Config c) {
    return intervalOf(c.pollSeconds());
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    Problem s = checkSeconds(c.pollSeconds());
    if (s != null) {
      p.add(s);
    }
    if (Boolean.TRUE.equals(c.whenLabelAdded()) && blank(c.label())) {
      p.add(Problem.error("whenLabelAdded", "This needs a label."));
    }
    return p;
  }

  @Override
  ClientSource clientSource() {
    return clients;
  }

  /** Gmail's profile names the mailbox's address (gmail scopes, as the first run's call). */
  @Override
  String readAccount(GoogleClient g) throws Exception {
    return g.json(Req.get(Gmail.API + "/profile")).path("emailAddress").asString("");
  }

  /** The account read itself: a first run starts with the same call. */
  @Override
  void callWithoutPlace(TriggerHost<Config> host, GoogleClient g) throws Exception {
    g.json(Req.get(Gmail.API + "/profile"));
  }

  @Override
  List<String> placeKeys() {
    return List.of(CURSOR, RECENT, PENDING);
  }

  @Override
  void placeDropped() {
    unsavedRecent.clear();
  }

  /**
   * Ids sent whose note in {@link #RECENT} was refused (the context was full): kept here, so the
   * poll that tries again does not send them twice. In memory only: a reset or restart while the
   * context is still full forgets them (at least once).
   */
  private final Set<String> unsavedRecent = new LinkedHashSet<>();

  @Override
  String service(Config c) {
    return c.service();
  }

  @Override
  String place(TriggerHost<Config> host) {
    JsonNode c = host.context(Context.Level.NODE).get(CURSOR);
    if (c == null) {
      return "the first run";
    }
    int done = c.path("done").asInt(0);
    return "history id "
        + c.path("historyId").asString("")
        + (done > 0 ? ", after mail " + done + " of those found there" : "");
  }

  @Override
  void poll(TriggerHost<Config> host) throws Exception {
    Config c = host.config();
    GoogleClient g = roundClient(host);
    Context ctx = host.context(Context.Level.NODE);
    String label =
        blank(c.label()) ? null : Gmail.resolveLabels(g, List.of(c.label().strip())).getFirst();
    String query = blank(c.query()) ? "" : c.query().strip();
    String filter = (label == null ? "" : label) + "|" + query + "|" + c.whenLabelAdded();

    JsonNode cursor = ctx.get(CURSOR);
    if (cursor == null || !filter.equals(cursor.path("filter").asString(""))) {
      firstRun(host, g, ctx, label, query, filter);
      return;
    }
    String historyId = cursor.path("historyId").asString();
    List<String> found = new ArrayList<>();
    String newHistoryId = historyId;
    try {
      String token = null;
      do {
        checkNotStopped();
        Req req =
            Req.get(Gmail.API + "/history")
                .param("startHistoryId", historyId)
                .param("historyTypes", "messageAdded")
                .param("labelId", label)
                .param("maxResults", 500)
                .param("pageToken", token);
        if (Boolean.TRUE.equals(c.whenLabelAdded())) {
          req = req.param("historyTypes", "labelAdded");
        }
        JsonNode page = g.json(req);
        collect(page, label, found);
        newHistoryId = page.path("historyId").asString(newHistoryId);
        token = page.path("nextPageToken").asString(null);
      } while (token != null);
    } catch (GoogleException e) {
      if (e.code() != 404) {
        throw e;
      }
      drain(host, g, ctx);
      resync(host, g, ctx, label, query, filter, ctx.get(CURSOR));
      return;
    }
    // Mail of an earlier poll that is not sent yet goes first, in its order.
    drain(host, g, ctx);
    List<String> ids = new ArrayList<>(new LinkedHashSet<>(found));
    ids.removeAll(recent(ctx));
    if (!query.isEmpty() && !ids.isEmpty()) {
      Set<String> matching = new LinkedHashSet<>();
      for (JsonNode m : g.pages(search(label, query, 500), "messages", 5000)) {
        matching.add(m.get("id").asString());
      }
      ids.retainAll(matching);
    }
    moveTo(ctx, newHistoryId, filter, host.now(), ids);
    drain(host, g, ctx);
  }

  private static void collect(JsonNode page, String label, List<String> found) {
    for (JsonNode rec : page.path("history")) {
      for (JsonNode added : rec.path("messagesAdded")) {
        found.add(added.path("message").path("id").asString());
      }
      for (JsonNode x : rec.path("labelsAdded")) {
        for (JsonNode l : x.path("labelIds")) {
          if (label == null || l.asString().equals(label)) {
            found.add(x.path("message").path("id").asString());
            break;
          }
        }
      }
    }
  }

  private void firstRun(
      TriggerHost<Config> host,
      GoogleClient g,
      Context ctx,
      String label,
      String query,
      String filter)
      throws Exception {
    // The history id is read before the existing mail is listed, so mail arriving meanwhile is
    // found by the next poll; the recent ids stop the overlap from being sent twice.
    String hid = g.json(Req.get(Gmail.API + "/profile")).path("historyId").asString();
    List<String> ids = new ArrayList<>();
    if ("existing".equals(host.config().firstRun())) {
      int limit =
          host.config().existingLimit() == null ? 50 : Math.max(0, host.config().existingLimit());
      for (JsonNode m :
          g.pages(
              search(label, query, Math.min(500, limit == 0 ? 500 : limit)), "messages", limit)) {
        ids.add(m.get("id").asString());
      }
      ids = new ArrayList<>(ids.reversed());
      ids.removeAll(recent(ctx));
    }
    moveTo(ctx, hid, filter, host.now(), ids);
    host.log().info("Gmail In started from history id " + hid);
    drain(host, g, ctx);
  }

  /** Gmail dropped our history id: start a new one and catch up by search, without repeats. */
  private void resync(
      TriggerHost<Config> host,
      GoogleClient g,
      Context ctx,
      String label,
      String query,
      String filter,
      JsonNode cursor)
      throws Exception {
    host.log()
        .warn(
            "Gmail no longer knows history id "
                + cursor.path("historyId").asString()
                + ": resyncing");
    String hid = g.json(Req.get(Gmail.API + "/profile")).path("historyId").asString();
    long since = cursor.path("polledAt").asLong(0) / 1000 - 60;
    List<String> ids = new ArrayList<>();
    if (since > 0) {
      String q = (query + " after:" + since).strip();
      for (JsonNode m : g.pages(search(label, q, 500), "messages", 5000)) {
        ids.add(m.get("id").asString());
      }
      ids = new ArrayList<>(ids.reversed());
      ids.removeAll(recent(ctx));
    }
    moveTo(ctx, hid, filter, host.now(), ids);
    drain(host, g, ctx);
  }

  private static Req search(String label, String query, int pageSize) {
    return Req.get(Gmail.API + "/messages")
        .param("q", query)
        .param("labelIds", label)
        .param("maxResults", pageSize);
  }

  /**
   * Sends the mail still to send for the saved history id, oldest first, and saves the place after
   * each one, so a failure repeats nothing that was sent. A mail is skipped only for an error that
   * belongs to it for good ({@link #skipReason}), and the skip is made visible (node alarm and a
   * warn line); any other failure fails the poll and leaves the place on that mail, so nothing is
   * lost while Google has trouble.
   */
  private void drain(TriggerHost<Config> host, GoogleClient g, Context ctx) throws Exception {
    JsonNode cursor = ctx.get(CURSOR);
    JsonNode pending = ctx.get(PENDING);
    if (cursor == null
        || pending == null
        || !cursor.path("historyId").asString("").equals(pending.path("historyId").asString(""))) {
      return;
    }
    JsonNode ids = pending.path("ids");
    for (int i = cursor.path("done").asInt(0); i < ids.size(); i++) {
      checkNotStopped();
      String id = ids.get(i).asString();
      if (!recent(ctx).contains(id)) {
        emitOne(host, g, ctx, id);
      }
      ObjectNode next = ((ObjectNode) ctx.get(CURSOR)).deepCopy();
      next.put("done", i + 1);
      ctx.set(CURSOR, next);
    }
  }

  private void emitOne(TriggerHost<Config> host, GoogleClient g, Context ctx, String id)
      throws Exception {
    Message m;
    JsonNode raw;
    // Whether the mail is sent, skipped or passed over as deleted is decided on messages.get only.
    try {
      raw = g.json(Req.get(Gmail.API + "/messages/" + enc(id)).param("format", "full"));
      m = host.newMessage(GmailParse.parse(raw));
    } catch (NodeError | RuntimeException e) {
      if (e instanceof TriggerDisabled) {
        throw e;
      }
      if (e instanceof GoogleException ge && (ge.code() == 404 || ge.code() == 410)) {
        // Deleted since it arrived: nothing is lost, so a warn line and no alarm.
        host.log().warn("Mail " + id + " was deleted before it could be fetched; it is not sent");
        return;
      }
      if (tooLarge(e)) {
        skipTooLarge(host, id, subject(g, id), e);
        return;
      }
      String why = skipReason(e);
      if (why == null) {
        throw e;
      }
      skipped(
          host, "Skipped mail " + id + ": " + why + " (" + Why.of(e) + "). It is not sent.");
      return;
    }
    if (Boolean.TRUE.equals(host.config().downloadAttachments())) {
      // An attachment that can never be fetched is left out and listed; the mail is still sent. One that may pass (an outage) fails the poll, to be tried again.
      ArrayNode leftOut = Support.arr();
      try (Downloads into = new Downloads(host.memory(), host.simulating())) {
        ObjectNode payload = ((ObjectNode) m.payload()).deepCopy();
        m =
            Gmail.addAttachments(
                g, id, raw, Gmail.listed(payload), m, List.of(), leftOut, into);
        if (!leftOut.isEmpty()) {
          payload.set("attachmentsLeftOut", leftOut);
        }
        m = m.withPayload(payload);
      }
      if (!leftOut.isEmpty()) {
        host.log()
            .warn(
                "Mail "
                    + id
                    + " is sent without "
                    + leftOut.size()
                    + " attachment"
                    + (leftOut.size() == 1 ? "" : "s")
                    + ": "
                    + leftOut);
      }
    }
    try {
      host.emit("out", m);
    } catch (Overloaded e) {
      if (!never(e)) {
        throw e;
      }
      skipTooLarge(host, id, m.payload().path("subject").asString(""), e);
      return;
    }
    remember(ctx, id);
  }

  private static boolean tooLarge(Throwable e) {
    return e instanceof NodeError
        && e.getMessage() != null
        && e.getMessage().startsWith("The answer is larger than");
  }

  /** {@code Overloaded.never()}, or null on a server that does not have it yet. */
  private static final Method NEVER = neverMethod();

  private static Method neverMethod() {
    try {
      return Overloaded.class.getMethod("never");
    } catch (NoSuchMethodException older) {
      return null;
    }
  }

  /** Whether the server says that it can never take the message; false if it cannot say. */
  static boolean never(Overloaded e) {
    try {
      return NEVER != null && (Boolean) NEVER.invoke(e);
    } catch (ReflectiveOperationException impossible) {
      return false;
    }
  }

  /**
   * Skips a mail that is too large to read, or for the server ever to pass on (kept, it would hold
   * up every later mail), naming it so a person can find it in Gmail.
   */
  private void skipTooLarge(TriggerHost<Config> host, String id, String subject, Throwable e) {
    // The subject is the sender's text: one line of it, and short, as Modcron cuts a long alarm.
    String s = subject.replaceAll("[\\p{Cntrl}\\p{Cf}\\s]+", " ").strip();
    if (s.codePointCount(0, s.length()) > 50) {
      s = s.substring(0, s.offsetByCodePoints(0, 50)) + "…";
    }
    skipped(
        host,
        "Skipped mail "
            + id
            + (s.isEmpty() ? "" : " \"" + s + "\"")
            + ": it is not sent, as it is too large ("
            + Why.inBrackets(e)
            + ")");
  }

  /** The subject of a mail too large to read, or "" if it cannot be had: the skip does not wait. */
  private static String subject(GoogleClient g, String id) {
    try {
      JsonNode mail =
          g.json(
              Req.get(Gmail.API + "/messages/" + enc(id))
                  .param("format", "metadata")
                  .param("metadataHeaders", "Subject"));
      return GmailParse.parse(mail).path("subject").asString("");
    } catch (NodeError | RuntimeException e) {
      return "";
    }
  }

  /**
   * Why a failure to fetch or read one mail means it can never be sent, or null if it may pass and
   * the mail must be tried again: Gmail refuses that id (400), it is over the answer limit, or the
   * answer is not a mail that can be read. (A mail Gmail no longer has, 404 or 410, was deleted: it
   * is passed over with a warn line only, as nothing is lost.) A 5xx, a timeout, throttling or a
   * sign-in problem never skips a mail.
   */
  static String skipReason(Throwable e) {
    if (e instanceof GoogleException g) {
      return switch (g.code()) {
        case 400 -> "Gmail refuses this id";
        default -> null;
      };
    }
    if (tooLarge(e)) {
      return "it is too large";
    }
    // GmailParse failing on an answer that is JSON: it is not a mail that can be read.
    return e instanceof RuntimeException ? "it cannot be read as a mail" : null;
  }

  // ------------------------------------------------------------ the cursor

  /**
   * Moves the saved place to {@code historyId}, with the mail found up to there still to send. The
   * list is written first and belongs to that history id, so a stop between the two writes leaves
   * the old place, and the next poll finds the same mail again.
   */
  private static void moveTo(
      Context ctx, String historyId, String filter, Instant polledAt, List<String> ids) {
    if (ids.isEmpty()) {
      ctx.delete(PENDING);
    } else {
      ObjectNode p = Support.obj();
      p.put("historyId", historyId);
      p.set("ids", Support.arr(ids));
      ctx.set(PENDING, p);
    }
    ObjectNode c = Support.obj();
    c.put("historyId", historyId);
    c.put("filter", filter);
    c.put("polledAt", polledAt.toEpochMilli());
    c.put("done", 0);
    ctx.set(CURSOR, c);
  }

  private List<String> recent(Context ctx) {
    List<String> r = new ArrayList<>();
    JsonNode n = ctx.get(RECENT);
    if (n != null && n.isArray()) {
      n.forEach(x -> r.add(x.asString()));
    }
    for (String id : unsavedRecent) {
      if (!r.contains(id)) {
        r.add(id);
      }
    }
    return r;
  }

  /**
   * Notes a mail as sent. If the note is refused (the context is full), the id is kept in memory
   * and the refusal goes on: the poll ends there, and the next one skips the mail.
   */
  private void remember(Context ctx, String id) {
    List<String> r = recent(ctx);
    if (!r.contains(id)) {
      r.add(id);
    }
    ArrayNode a = Support.arr(r.subList(Math.max(0, r.size() - RECENT_KEEP), r.size()));
    try {
      ctx.set(RECENT, a);
      unsavedRecent.clear();
    } catch (ContextFull e) {
      unsavedRecent.add(id);
      while (unsavedRecent.size() > RECENT_KEEP) {
        unsavedRecent.remove(unsavedRecent.iterator().next());
      }
      throw e;
    }
  }
}
