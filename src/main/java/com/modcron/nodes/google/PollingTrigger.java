// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.AlreadyBeingTriggered;
import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.Overloaded;
import com.modcron.node.Problem;
import com.modcron.node.Registration;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;

/**
 * A trigger that asks Google for what is new, again and again, with a cursor it keeps in node
 * context. Every poll is a tick of the engine's schedule, the poll at start too, so it runs inside
 * the engine's call into the node. A disabled trigger is stopped (no ticks, no poll at start);
 * enabling starts it anew from the saved place, with its first poll one interval later (the engine
 * gives a schedule started by an enable its next run on its beat, never one at once); a server
 * start or a deploy polls at once. It can be triggered by hand: one poll now, under the same lock as the scheduled
 * ones.
 *
 * <p>A failed poll is one of three kinds of {@link Trouble} (poller rule):
 *
 * <ul>
 *   <li>Google cannot be reached (no connection, a timeout, throttling, any 5xx): never stops,
 *       never skips an item. The node's alarm is raised at every failed try; it tries again with a
 *       back-off of up to {@link #MAX_OUTAGE_WAIT}, skipping the ticks in between. The start of the
 *       outage is one error line in the node log, its end one info line.
 *   <li>The service may need signing in again (401, or 403 after a fresh token was tried, or the
 *       engine's "not signed in"): the alarm is raised at once and polling goes on at the normal
 *       interval; after {@link #GIVE_UP_AFTER} in a row the trigger is failed.
 *   <li>Stuck at the saved place (any other error): after {@link #GIVE_UP_AFTER} failures in a row
 *       at the same place with the same status and code, the trigger is failed.
 * </ul>
 *
 * <p>Every poll that works clears the alarm, except right after an item was skipped ({@link
 * #skipped}) or the account changed: that alarm stays until the next poll that works.
 *
 * <p>The saved place belongs to one account. Which account the service is
 * signed in as is read with a call the trigger already makes, with the scopes it already needs
 * ({@link #readAccount}), and kept beside the place, in {@link #ACCOUNT}. Before each poll, so
 * before any call that uses the saved place, it is checked; if the service is now signed in as a
 * different account, the place is dropped ({@link #placeKeys}) and the poll starts afresh as a
 * first run. A place saved before this check adopts the account seen at its first check, quietly.
 * Every call of a poll is signed with the token the account was checked with ({@link RoundToken}).
 * If the account cannot be read at all (Google refuses that call: 403 or 404), the check is off for
 * that token: the place is used as before, with one info line in the node log.
 */
abstract class PollingTrigger<C extends Record> implements TriggerNode<C>, Triggerable<C> {
  static final int DEFAULT_SECONDS = 60;
  static final int MIN_SECONDS = 5;

  /**
   * Failures in a row before the trigger is failed: needs signing in, or stuck at the same saved
   * place with the same status and code.
   */
  static final int GIVE_UP_AFTER = 5;

  /** How the trigger handles failed polls, for the node descriptions. */
  static final String FAILURES_HELP =
      " A poller polls at once when the server starts or the flow is deployed. Enabled again, it"
          + " polls one interval after the enable and catches up from where it stopped. A trigger"
          + " has no"
          + " error output: a failed poll is written to the node log and tried again. While Google"
          + " cannot be reached (no connection, a timeout, throttling, any 5xx) it keeps trying,"
          + " waiting longer each time but at most 15 minutes, and skips nothing; meanwhile the"
          + " node's alarm is raised, and the node log says when the outage began and when it"
          + " ended. If Google answers 401 (the service may need signing in again) or 403 (signing"
          + " in again, or the account has no rights), each with a fresh token, the alarm is raised"
          + " at once and the trigger is reported as failed after 5 polls in a row. If a poll fails"
          + " 5 times in a row at the same saved place with the same error, the trigger is reported"
          + " as failed. Either way it then stops polling until it is reset or deployed. A poll"
          + " that works clears the alarm. If the node's context is full and the saved place cannot"
          + " be written, the alarm says so, the place stays where it was, the poll does not count"
          + " towards the 5, and the next poll tries again; what was already sent is not sent again"
          + " while the node runs."
          + " If the flow is backed up, the server makes the poll wait for room or refuses a"
          + " message; a refusal is told: the alarm says so, the place stays where it was, the poll"
          + " does not count towards the 5, and the next poll tries again. Either way nothing"
          + " is lost.";

  /** What a switch of account does, for the node descriptions. */
  static final String ACCOUNT_HELP =
      " The saved place belongs to the account the service is signed in as. If the service is"
          + " signed in as a different account, the saved place is dropped and the trigger starts"
          + " afresh, as on its first run; the node log has one info line and the node's alarm"
          + " names the old and new accounts until the next poll that works. A place saved before"
          + " this check adopts the account it first sees. If Google refuses to say which account"
          + " it is, the check is off and the node log says so once.";

  /** Node context key: {@code {id}}, the account the saved place belongs to. */
  static final String ACCOUNT = "google.account";

  /** The longest wait between two polls while Google cannot be reached. */
  static final Duration MAX_OUTAGE_WAIT = Duration.ofMinutes(15);

  /** The longest wait between two polls while stuck at one place. */
  static final Duration MAX_STUCK_WAIT = Duration.ofMinutes(5);

  /** What kind of failure a poll had. */
  enum Trouble {
    /** Google could not be reached, or asked us to slow down: wait and try again, for ever. */
    UNREACHABLE,
    /** The service may need signing in again: alarm at once, fail after 5 in a row. */
    SIGN_IN,
    /** Anything else: fail the trigger when it repeats at the same place. */
    STUCK
  }

  private static final DateTimeFormatter HOUR_MINUTE =
      DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC);

  private volatile boolean stopped;

  /** Counted down by {@code stop}: it ends a wait between the tries of a call at once. */
  private volatile java.util.concurrent.CountDownLatch stopping =
      new java.util.concurrent.CountDownLatch(1);

  /**
   * How this trigger's client waits between the tries of a throttled call: a wait its stop ends at
   * once, never a sleep a stop cannot end (a trigger has no {@code host.sleep}).
   */
  final GoogleClient.Sleeper waitBetweenTries() {
    return millis -> {
      if (stopped || stopping.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        throw new InterruptedException("The trigger is stopping");
      }
    };
  }

  /** The engine's interval schedule: closed by {@code stop}, so a disabled trigger has none. */
  private volatile Registration ticks;

  /** The thread of the scheduled poll under way, interrupted by {@code stop}. */
  private volatile Thread polling;

  /** Held by the poll under way, from a tick or triggered by hand. */
  private final ReentrantLock pollLock = new ReentrantLock();

  // Guarded by pollLock, kept in memory only.
  /** No poll before this (engine clock), or null. */
  private Instant notBefore;

  /** Stuck: failures in a row, and the place and error of the last one and how often in a row. */
  private int failures;

  private String lastFailure;
  private int sameInARow;

  /** Needs signing in: failures of that kind in a row. */
  private int signInTries;

  /** Unreachable: since when (null if Google was reached at the last try), and tries since. */
  private Instant outageSince;

  private int outageTries;
  private String outageText;

  /** An item was skipped in the poll under way: its alarm stays until the next poll that works. */
  private boolean keepSkipAlarm;

  /**
   * The access token the account was read with, and the account (null: it cannot be read): one call
   * per token, not per poll. Kept in memory only.
   */
  private volatile String accountToken;

  private volatile String accountId;

  /** The info line that the account cannot be read has been written. */
  private volatile boolean unreadableSaid;

  /** The token of the poll under way, or null between polls. */
  private volatile RoundToken roundToken;

  /** This poll found a different account: the alarm text, raised once the poll has worked. */
  private String accountChange;

  /** The polling interval from the config, in seconds. Null or too small is corrected. */
  static Duration intervalOf(Integer seconds) {
    int s = seconds == null ? DEFAULT_SECONDS : Math.max(MIN_SECONDS, seconds);
    return Duration.ofSeconds(s);
  }

  static Problem checkSeconds(Integer seconds) {
    return seconds != null && seconds < MIN_SECONDS
        ? Problem.warning(
            "pollSeconds",
            "The interval is at least " + MIN_SECONDS + " seconds; a smaller number is raised.")
        : null;
  }

  abstract Duration interval(C config);

  /**
   * The saved place a poll starts from, in words for the node log and the failure, such as "history
   * id 1234". Read from node context; two polls from the same place give the same text.
   */
  abstract String place(TriggerHost<C> host);

  /** The name of the Google account service in the config, for the messages. */
  abstract String service(C config);

  /**
   * Thrown between two steps of a poll once the trigger is stopped, so a poll that runs long (many
   * pages, many mails) ends soon after a stop and keeps nothing of the plugin alive.
   * Nothing is saved for the step not taken; the next start carries on from the saved place.
   */
  static final class Stopped extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Stopped() {
      super("The trigger was stopped", null, false, false);
    }
  }

  /** Between two steps of a poll: throws {@link Stopped} if the trigger has been stopped. */
  final void checkNotStopped() {
    if (stopped) {
      throw new Stopped();
    }
  }

  /** One look at Google: emit what is new and save the cursor. Throw on failure. */
  abstract void poll(TriggerHost<C> host) throws Exception;

  /** Where this trigger gets its client (tests give a fake's). */
  abstract ClientSource clientSource();

  /**
   * The node context keys of the saved place and what goes with it: dropped when the service is
   * signed in as a different account.
   */
  abstract List<String> placeKeys();

  /**
   * Which account the service is signed in as, read with a call this trigger already makes, with
   * the scopes it already needs; blank if the answer does not say. A 403 or 404 means it cannot be
   * read: the check is then off for that token.
   */
  abstract String readAccount(GoogleClient g) throws Exception;

  /**
   * The client of the poll under way: every call is signed with the token the account was checked
   * with ({@link RoundToken}).
   */
  final GoogleClient roundClient(TriggerHost<C> host) throws NodeError {
    RoundToken t = roundToken;
    if (t == null) {
      throw new NodeError("No poll is under way");
    }
    return clientSource().client(host, service(host.config()), waitBetweenTries(), t);
  }

  /**
   * Thrown by {@code RoundToken} when the current token, asked for after a 401 or 403 part-way
   * through a poll, belongs to another account: the poll ends there, saving nothing more.
   */
  static final class AccountChangedInRound extends NodeError {
    private static final long serialVersionUID = 1L;

    AccountChangedInRound() {
      super("The service was signed in as a different account during the poll");
    }
  }

  /**
   * The one token every call of a poll is signed with: the one the account was checked with, so a
   * place is never read with another account's token. Only after Google refused it (401 or 403,
   * {@link #invalidate}) is a current token asked for; if that is another token, its account is
   * read first, and a different account ends the poll ({@link AccountChangedInRound}).
   */
  private final class RoundToken implements TokenSource {
    private final TriggerHost<C> host;
    private final TokenSource server;
    private final String account;
    private String token;
    private boolean renew;

    RoundToken(TriggerHost<C> host, TokenSource server, String token, String account) {
      this.host = host;
      this.server = server;
      this.token = token;
      this.account = account;
    }

    @Override
    public synchronized String accessToken() throws NodeError {
      if (renew) {
        renew = false;
        String current = server.accessToken();
        if (!current.equals(token)) {
          // A token of another account, or of one that cannot be read, after a readable one:
          // the poll ends here; the next finds out which and starts afresh.
          if (account != null && !account.equals(account(host, current))) {
            throw new AccountChangedInRound();
          }
          token = current;
        }
      }
      return token;
    }

    @Override
    public synchronized void invalidate() {
      renew = true;
      server.invalidate();
    }

    @Override
    public boolean mayRenewForAccessDenied() {
      return true;
    }
  }

  /**
   * The account a token is signed in as, or null if it cannot be read (Google refuses the call with
   * 403 or 404, or does not say); read once per token. Other failures (unreachable, 401) throw, as
   * any call of the poll would.
   */
  private String account(TriggerHost<C> host, String token) throws NodeError {
    if (token.equals(accountToken)) {
      return accountId;
    }
    // Signed with exactly this token (a 401 is tried once more with the same).
    GoogleClient g =
        clientSource().client(host, service(host.config()), waitBetweenTries(), () -> token);
    String id;
    String why = "the answer names no account";
    try {
      id = readAccount(g);
    } catch (GoogleException e) {
      if (GoogleClient.throttled(e) || (e.code() != 403 && e.code() != 404)) {
        throw e;
      }
      id = null;
      why = e.getMessage();
    } catch (NodeError e) {
      throw e;
    } catch (Exception e) {
      throw new NodeError(Why.of(e), e);
    }
    if (id != null && id.isBlank()) {
      id = null;
    }
    if (id == null && !unreadableSaid) {
      unreadableSaid = true;
      host.log()
          .info(
              "Cannot read which account the service '"
                  + service(host.config())
                  + "' is signed in as ("
                  + why
                  + "): the saved place is used without checking the account");
    }
    accountId = id;
    accountToken = token;
    return id;
  }

  /**
   * Before a poll: reads the token every call of it is signed with, and checks that the saved place
   * is this account's. A different account than the one saved beside the place drops the place,
   * with one info line, and the poll then makes a first run. A place with no account saved beside
   * it (saved before this check) adopts this one, quietly. A failed read throws, failing the poll
   * as any call would, and the saved place is not used.
   */
  private void beginRound(TriggerHost<C> host) throws Exception {
    String service = service(host.config());
    if (service == null || service.isBlank()) {
      throw new NodeError("No service is chosen: pick a Google account service");
    }
    TokenSource server = clientSource().tokens(host, service);
    String token = server.accessToken();
    String id = account(host, token);
    roundToken = new RoundToken(host, server, token, id);
    Context ctx = host.context(Context.Level.NODE);
    JsonNode saved = ctx.get(ACCOUNT);
    String before = saved == null ? "" : saved.path("id").asString("");
    if (id == null) {
      if (!before.isEmpty()) {
        // An account was recorded and this token's cannot be read (a Calendar In on another
        // calendar, signed in as an account with no primary calendar): it may be another
        // account, so the place is not used. Afresh, once; the check is off after that.
        dropPlace(host, ctx, before, "an account that cannot be read");
        ctx.delete(ACCOUNT);
      }
      return; // cannot be read: the check is off for this token
    }
    if (before.equals(id)) {
      return;
    }
    if (before.isEmpty()) {
      try {
        ctx.set(ACCOUNT, Support.obj().put("id", id)); // a new node, or saved before the check
      } catch (ContextFull e) {
        // Not written now: the poll goes on, and the next one writes it (the place is not
        // dropped for a missing account).
        host.log()
            .debug("The account of the saved place could not be saved yet: " + Why.of(e));
      }
      return;
    }
    dropPlace(host, ctx, before, id);
    // Only after the old place is gone: a stop in between leaves no place, not a wrong one.
    ctx.set(ACCOUNT, Support.obj().put("id", id));
  }

  /** Drops the saved place of the account {@code before}; says so once if there was one. */
  private void dropPlace(TriggerHost<C> host, Context ctx, String before, String now) {
    boolean hadPlace = false;
    for (String key : placeKeys()) {
      if (ctx.get(key) != null) {
        hadPlace = true;
        ctx.delete(key);
      }
    }
    placeDropped();
    if (hadPlace) {
      String text =
          "The service '"
              + service(host.config())
              + "' is now signed in as a different account ("
              + before
              + " \u2192 "
              + now
              + "): starting afresh";
      host.log().info(text);
      accountChange = text;
    }
  }

  /**
   * The saved place was dropped (another account): forget what was kept in memory for it, such as
   * items sent whose note in node context was refused (context full).
   */
  void placeDropped() {}

  /**
   * The account check, then the poll, signed with one token. If the account changed part-way (a new
   * token after a 401 or 403), once more at once, which finds the new account and starts afresh.
   */
  private void checkedPoll(TriggerHost<C> host, String[] at) throws Exception {
    try {
      try {
        beginRound(host);
        at[0] = place(host);
        poll(host);
      } catch (AccountChangedInRound e) {
        host.log().debug(Why.of(e) + "; polling again as the new account");
        beginRound(host);
        at[0] = place(host);
        poll(host);
      }
    } finally {
      roundToken = null;
    }
  }

  /**
   * Polls on each tick of the engine's schedule, the first at once: the schedule counts from a last
   * run one interval ago, so the poll at start is a tick like the others, inside the engine's call
   * into the node. After an enable the engine gives the next tick on the schedule's beat, so the
   * first poll comes one interval later. The engine runs no tick while the trigger is disabled (or
   * failed), so a disabled trigger does not call Google.
   */
  @Override
  public void start(TriggerHost<C> host) {
    stopped = false;
    stopping = new java.util.concurrent.CountDownLatch(1);
    Duration every = interval(host.config());
    // A tick due at once from inside start() waits until start() has returned.
    ticks = host.schedule().every(every, host.now().minus(every), run -> round(host, every));
  }

  @Override
  public void stop(TriggerHost<C> host) {
    stopped = true;
    stopping.countDown();
    // The poll first (it may wait for room in an emit), then the schedule. The engine has
    // closed the schedule before it stops a trigger, so this order is only a precaution.
    Thread t = polling;
    // Not the poll that is stopping itself (a failed poll calls stop, then host.fail).
    if (t != null && t != Thread.currentThread()) {
      t.interrupt();
    }
    Registration r = ticks;
    if (r != null) {
      r.close();
    }
  }

  /** One scheduled poll; skipped while another runs or while backing off after failures. */
  private void round(TriggerHost<C> host, Duration every) {
    if (stopped) {
      return;
    }
    if (!pollLock.tryLock()) {
      host.log().debug("Poll skipped: the poll before is still running");
      return;
    }
    Instant began = host.now();
    String at = "an unknown place";
    try {
      if (notBefore != null && began.isBefore(notBefore)) {
        return;
      }
      polling = Thread.currentThread();
      String[] place = {at};
      try {
        checkedPoll(host, place);
      } finally {
        at = place[0];
      }
      succeeded(host);
    } catch (Overloaded e) {
      // Before TriggerDisabled: Overloaded is one. The flow or the memory is short, not stopped.
      if (!stopped) {
        busy(host, e);
      }
    } catch (TriggerDisabled e) {
      // Nothing is sent while the trigger is disabled; the cursor has not moved, so look again.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ContextFull e) {
      if (!stopped) {
        contextFull(host, e);
      }
    } catch (Throwable e) {
      if (!stopped) {
        try {
          failed(host, every, began, at, e);
        } catch (TriggerDisabled stale) {
          // The listener went stale meanwhile (a reset or deploy): its host refuses the alarm or
          // the failure. Nothing more to do; the new listener polls on.
        }
      }
    } finally {
      polling = null;
      pollLock.unlock();
    }
  }

  /**
   * The server refused a message: the flow is backed up or the memory short ({@link Overloaded}).
   * The place stays where it was, nothing counts towards failing, and the next poll tries again;
   * the next poll that works clears the alarm.
   */
  private void busy(TriggerHost<C> host, Overloaded e) {
    String text = busyText(e);
    host.log().warn(text);
    try {
      host.alarm(text);
    } catch (TriggerDisabled stale) {
      // The listener went stale meanwhile (a reset or deploy); the new one polls on.
    }
  }

  static String busyText(Overloaded e) {
    return "The server is busy ("
        + Why.of(e)
        + "): the trigger's place stays where it was, and the next poll tries again";
  }

  /**
   * The saved place (or what notes the items sent) could not be written: the node's context is full
   * (ContextFull). Like unreachable storage: the alarm names it, the poll ends with the place where it
   * was, nothing is counted towards {@link #GIVE_UP_AFTER}, and the next poll tries again; the next
   * poll that works clears the alarm. Items already sent are kept in memory by the triggers, so the
   * next poll does not send them again.
   */
  private void contextFull(TriggerHost<C> host, ContextFull e) {
    String text = contextFullText(e);
    host.log().warn(text);
    try {
      host.alarm(text);
    } catch (TriggerDisabled stale) {
      // The listener went stale meanwhile (a reset or deploy); the new one polls on.
    }
  }

  private static String contextFullText(ContextFull e) {
    return "Context is full: the trigger's place could not be saved; it stays where it was, and"
        + " the next poll tries again (items already sent are not sent again while the node"
        + " runs). Free room in the context or raise modcron.context.memory. "
        + Why.of(e);
  }

  /** Google answered: an outage, if there was one, is over. */
  private void reached(TriggerHost<C> host) {
    if (outageSince != null) {
      long minutes = Duration.between(outageSince, host.now()).toMinutes();
      outageEnded(
          host,
          host.node().name()
              + " reached Google again after "
              + (minutes < 1
                  ? "less than a minute"
                  : minutes + " minute" + (minutes == 1 ? "" : "s")));
      notBefore = null; // the outage's back-off is over too
    }
    outageSince = null;
    outageTries = 0;
    outageText = null;
  }

  /** After a poll that worked: the counts start again, an outage is over, the alarm cleared. */
  private void succeeded(TriggerHost<C> host) {
    reached(host);
    failures = 0;
    lastFailure = null;
    sameInARow = 0;
    signInTries = 0;
    notBefore = null;
    if (keepSkipAlarm) {
      keepSkipAlarm = false; // raised by this poll: it stays until the next one that works
    } else if (accountChange != null) {
      host.alarm(accountChange); // the same: until the next poll that works
    } else {
      host.clearAlarm();
    }
    accountChange = null;
  }

  /**
   * An item was skipped for good (it can never be read): the node's alarm names it, with a warn
   * line, until the next poll that works. Called by the poll, under the lock.
   */
  void skipped(TriggerHost<C> host, String text) {
    host.alarm(text);
    host.log().warn(text);
    keepSkipAlarm = true;
  }

  private void failed(TriggerHost<C> host, Duration every, Instant began, String at, Throwable e) {
    keepSkipAlarm = false;
    Trouble trouble = trouble(e);
    if (trouble != Trouble.UNREACHABLE) {
      reached(host); // it answered, if with an error: the outage is over
    }
    if (trouble != Trouble.SIGN_IN) {
      signInTries = 0;
    }
    switch (trouble) {
      case SIGN_IN -> signIn(host, e);
      case UNREACHABLE -> unreachable(host, every, began, e);
      case STUCK -> stuck(host, every, began, at, e);
    }
  }

  /**
   * 401, 403 after a fresh token, or not signed in: a consent or licence can take a while to come
   * through at a first sign-in, so the alarm is raised at once and polling goes on at the normal
   * interval; after {@link #GIVE_UP_AFTER} in a row the trigger is failed.
   */
  private void signIn(TriggerHost<C> host, Throwable e) {
    signInTries++;
    String service = service(host.config());
    // A 403 has two causes Google does not tell apart; a 401 or a refused refresh has one.
    boolean forbidden = e instanceof GoogleException g && g.code() == 403;
    String alarm =
        forbidden
            ? "Google refused access ("
                + Why.of(e)
                + "): the service '"
                + service
                + "' may need signing in again, or the signed-in account has no rights to this"
                + " mailbox, calendar or folder"
            : e instanceof NeedsSigningIn
                ? Accounts.notSignedIn(service)
                : "The service '" + service + "' may need signing in again: " + Why.of(e);
    host.alarm(alarm);
    notBefore = null;
    if (signInTries < GIVE_UP_AFTER) {
      host.log()
          .warn(alarm + " (" + signInTries + " of " + GIVE_UP_AFTER + " before the trigger fails)");
      return;
    }
    String text =
        forbidden
            ? alarm + ". Polling has stopped; fix it, then reset or deploy the node."
            : e instanceof NeedsSigningIn
                ? alarm + " Polling has stopped; sign in, then reset or deploy the node."
            : "The service '"
                + service
                + "' needs signing in again: "
                + Why.of(e)
                + ". Polling has stopped; sign in, then reset or deploy the node.";
    host.log().error(text, e);
    stop(host);
    host.fail(new NodeError(text, e));
  }

  /** Google cannot be reached: never stops; the alarm is raised at every try. */
  private void unreachable(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    outageTries++;
    if (outageSince == null) {
      outageSince = began;
      outageText =
          host.node().name()
              + " has not reached Google since "
              + HOUR_MINUTE.format(began)
              + " ("
              + Why.of(e)
              + "); still retrying";
      outageStarted(host, outageText, e);
    } else {
      // Again at every try: an alarm ended meanwhile (the trigger was disabled and enabled)
      // comes back. Raising the same text again writes no event.
      host.alarm(outageText);
    }
    Duration wait = backoff(outageTries, MAX_OUTAGE_WAIT);
    host.log()
        .warn(
            "Could not reach Google (try "
                + outageTries
                + ", next in about "
                + Math.max(wait.toSeconds(), every.toSeconds())
                + " s): "
                + Why.of(e));
    waitAfter(began, wait, every);
  }

  /** Stuck at the saved place: failed after 5 in a row there with the same status and code. */
  private void stuck(TriggerHost<C> host, Duration every, Instant began, String at, Throwable e) {
    failures++;
    String failure = at + "\n" + errorKey(e);
    sameInARow = failure.equals(lastFailure) ? sameInARow + 1 : 1;
    lastFailure = failure;
    host.log()
        .warn(
            "Polling Google failed at "
                + at
                + " ("
                + failures
                + " in a row, "
                + sameInARow
                + " with this error): "
                + Why.of(e));
    if (sameInARow >= GIVE_UP_AFTER) {
      stop(host);
      host.fail(
          new NodeError(
              "Polling Google failed "
                  + sameInARow
                  + " times in a row at "
                  + at
                  + " with the same error: "
                  + Why.of(e)
                  + ". Polling has stopped; reset or deploy the node to start it again.",
              e));
      return;
    }
    waitAfter(began, backoff(failures, MAX_STUCK_WAIT), every);
  }

  /**
   * What makes two failures "the same error": Google's status code, status word and reason, not the
   * message, which may carry a request id; for other errors their kind and the text before the
   * first colon (an answer quoted after it may differ each time).
   */
  static String errorKey(Throwable e) {
    if (e instanceof GoogleException g) {
      return "google " + g.code() + " " + g.status() + " " + g.reason();
    }
    String m = e.getMessage() == null ? "" : e.getMessage();
    int colon = m.indexOf(':');
    return e.getClass().getName() + ": " + (colon < 0 ? m : m.substring(0, colon));
  }

  /** 2, 4, 8 ... seconds after the n-th failure, at most {@code max}. */
  static Duration backoff(int n, Duration max) {
    long s = 1L << Math.min(Math.max(n, 1), 20);
    return s >= max.toSeconds() ? max : Duration.ofSeconds(s);
  }

  /**
   * Ticks come every interval: a wait no longer than that needs nothing; a longer one skips ticks
   * until about its end (half an interval early, so the tick nearest to it polls).
   */
  private void waitAfter(Instant began, Duration wait, Duration every) {
    notBefore = wait.compareTo(every) > 0 ? began.plus(wait).minus(every.dividedBy(2)) : null;
  }

  /** One scheduled poll now, as a tick would run it. For tests. */
  void tick(TriggerHost<C> host) {
    round(host, interval(host.config()));
  }

  /** What kind of failure this is; see {@link Trouble}. */
  static Trouble trouble(Throwable e) {
    if (e instanceof GoogleException g) {
      if (GoogleClient.throttled(g)) {
        return Trouble.UNREACHABLE;
      }
      // GoogleClient has asked for a fresh token and tried once more before giving a 401 or 403.
      if (g.code() == 401 || g.code() == 403) {
        return Trouble.SIGN_IN;
      }
      return g.code() >= 500 ? Trouble.UNREACHABLE : Trouble.STUCK;
    }
    String m = e.getMessage() == null ? "" : e.getMessage();
    if (e instanceof NodeError
        && (m.startsWith(GoogleClient.NOT_CONNECTED)
            || m.startsWith(GoogleClient.TOO_SLOW)
            || m.startsWith(GoogleClient.CALL_FAILED))) {
      return Trouble.UNREACHABLE;
    }
    // The engine says by type when the service needs signing in again; any other failure to get a
    // token may pass by itself (Google's token address not answering a refresh).
    if (e instanceof NeedsSigningIn) {
      return Trouble.SIGN_IN;
    }
    if (e instanceof TokenUnavailable) {
      return Trouble.UNREACHABLE;
    }
    return Trouble.STUCK;
  }

  /**
   * One poll now, triggered by hand: the same poll, under the same lock, as a scheduled one, so the
   * cursor moves (or stays, on a failure) as it would. It runs at once, also while waiting out an
   * outage. A failure is thrown for the caller and logged; it does not count towards giving up, and
   * the scheduled polls go on as before. A success ends an outage.
   *
   * @throws AlreadyBeingTriggered if a poll is already running
   */
  @Override
  public void trigger(TriggerHost<C> host, JsonNode payload) throws Exception {
    if (payload != null) {
      throw new NodeError("This trigger takes no payload");
    }
    if (stopped) {
      throw new NodeError("This trigger is not polling");
    }
    if (!pollLock.tryLock()) {
      throw new AlreadyBeingTriggered();
    }
    try {
      checkedPoll(host, new String[1]);
      succeeded(host);
    } catch (Overloaded e) {
      busy(host, e);
      throw new NodeError("The server is busy: " + Why.of(e), e);
    } catch (TriggerDisabled | InterruptedException e) {
      throw e;
    } catch (ContextFull e) {
      String text = contextFullText(e);
      host.log().warn(text + " (triggered by hand)");
      try {
        host.alarm(text);
      } catch (TriggerDisabled stale) {
        // stale: the new listener polls on
      }
      throw new NodeError(text, e);
    } catch (Exception e) {
      host.log().warn("Polling Google failed (triggered by hand): " + Why.of(e));
      throw e instanceof NodeError n
          ? n
          : new NodeError("Polling Google failed: " + Why.of(e), e);
    } finally {
      pollLock.unlock();
    }
  }

  /** Runs one poll now, on the calling thread. For tests. */
  void pollOnce(TriggerHost<C> host) throws Exception {
    checkedPoll(host, new String[1]);
  }

  /**
   * The service has not been reached since the first failed try: the node's alarm is raised (it
   * shows under alarms, with an event) and one error line is written, for the whole outage.
   */
  private void outageStarted(TriggerHost<C> host, String text, Throwable cause) {
    host.alarm(text);
    host.log().error(text, cause);
  }

  /** The service was reached again: the alarm ends, and one info line is written. */
  private void outageEnded(TriggerHost<C> host, String text) {
    host.clearAlarm();
    host.log().info(text);
  }
}
