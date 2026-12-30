# modcron-nodes-google

Modcron plugin: Google nodes, over Google's REST APIs. No Google SDK: the JDK HTTP client and Jackson only.

Package `com.modcron.nodes.google`, artifact `com.modcron:modcron-nodes-google`, version `0.3.0`.

## Install

Needs a Modcron server whose Node API version matches this plugin's (the jar's manifest names the Node API it was built for).

1. Get `modcron-nodes-google-<version>.jar` from this repository's GitHub releases.
2. Put it in the server's plugins folder, which is `plugins` inside the server's data directory (`modcron.data-dir`) unless the `modcron.plugins-dir` setting (`MODCRON_PLUGINS_DIR`) names another one, and restart the server. Every jar in that folder loads at start.
3. Or, on a running server, use the Plugins tab: upload the jar, or install it from its GitHub release.

A plugin catalogue will later replace the manual download. A plugin is Java code that runs with the server's full rights, so install only jars you trust.

## Node types

| Node type | Kind | What it does |
|---|---|---|
| Gmail | processing | list and search, get, attachments, send, reply, draft, modify labels (read, archive, star, trash), delete, labels |
| Gmail In | trigger | one message per new mail with a label or matching a search, from the history API |
| Google Calendar | processing | list events in a range, get, create, update, delete, quick add, free/busy, calendars |
| Google Calendar In | trigger | one message per created, changed or cancelled event (sync tokens), or a set time before an event starts |
| Google API Request | processing | any call under googleapis.com, signed with the service; JSON or attachment body; paging followed on request |
| Google Drive | processing | list, get, download (export of Google documents), upload (resumable for big files), create folder, move, copy, trash, delete, share |
| Google Drive In | trigger | one message per created or changed file (changes API) |
| Google Sheets | processing | read a range, write a range, append rows (optionally matched to the header row), clear, list tabs |
| Google Contacts | processing | People API: list, search, get, create, update, delete |
| Google Tasks | processing | task lists and tasks: list, get, create, update, complete, delete, clear |

The triggers poll. The interval is a setting on each (default 60 seconds, at least 5); the cursor (Gmail history id,
Calendar sync token, Drive page token) is kept in node context, so a restart carries on without missing or repeating.
Polling runs on the engine's schedule, the poll at start too: at a server start or a deploy the trigger polls at once.
A disabled trigger is stopped: it does not poll and does not call Google at all (also not once at its start, if it is
deployed disabled). An enabled poller polls one interval after the enable, never at once, and catches up from where it
stopped: the saved place is in node context, which a disable keeps, so
nothing is missed or sent twice. If it is disabled part-way through a poll, what was not yet sent is found again after
the enable (the saved place did not move).

**The saved place belongs to one account.** Beside it the node context keeps which account the service is signed in as
(`google.account`), read with a call each trigger already makes, with the scopes it already needs (no scope is added):
Gmail In, the profile's `emailAddress` (`users/me/profile`); Calendar In, the id of the primary calendar
(`calendars/primary`, which is the account's address); Drive In, Drive's `about.user.permissionId`. It is read once per
access token (so about once an hour, when the server renews the token, and at once after a new sign-in), before each
poll's first call that uses the saved place, and every call of that poll is signed with the token it was read with: if
Google refuses that token part-way (401 or 403) and the server's current token is another one, its account is read
before it is used, and a different account ends the poll there. If the service is now signed in as a different account,
the place and what goes with it (Gmail In's mail to send and recent ids, Calendar In's recent ids) are dropped and the
trigger starts afresh as on its first run: with *First run* `from-now` what happened in between is skipped, with
`existing` the new account's mail or upcoming events are sent again; Drive In always starts from now. It says so once:
one info line in the node log and the node's alarm, until the next poll that works, naming both ("The service 'x' is now
signed in as a different account (… → …): starting afresh"). A place saved before this check (no account beside it)
adopts the account seen at its first check, quietly, and is kept: an upgrade loses and repeats nothing. A read that
fails is a failed poll like any other (Google cannot be reached, or the service may need signing in again) and the saved
place is not used. If Google refuses the read itself (403 or 404, for example with narrower scopes such as
`calendar.events`), the account cannot be read: the check is off for that token, the place is used as before, and the
node log says so once (info). If an account had been recorded and the new token's cannot be read (for example Calendar
In on another calendar, signed in as an account with no primary calendar), it may be another account: the place is
dropped once, with the info line and the alarm as for a switch ("… → an account that cannot be read"), and the check is
off after that. It is dropped only if Google takes another call with that token, one that does not use the place. If
Google refuses that call too, it refuses more than the account: the poll fails, and the place stays. Gmail and Calendar
give an address, which can change (a renamed account): the trigger then starts afresh once.

Only a refused sign-in makes a trigger stop calling Google. After any other failed poll it keeps its saved place, so that what came
in meanwhile is sent when a poll works again, keeps the node's alarm raised and tries again for ever, after 2, 4, 8 ...
seconds up to a longest wait, skipping the scheduled polls in between (an interval longer than the wait wins). It goes
on by itself once the trouble is over. Every try has a warn line; while the service is not signed in, only the first.

| What happened | Longest wait | The alarm |
|---|---|---|
| **Google cannot be reached**: no connection, a dropped one, a timeout, an answer that stops part-way, no access token to be had for now | 1 minute | "Gmail In has not reached Google since 01:02 UTC (...); still retrying" |
| **Google answers "not now"**: 429 or a rate-limit 403, any 5xx, 408, 409, 423, 425, an answer that is not JSON, or an error the trigger does not know | 15 minutes, or as long as Google asks (`Retry-After`) up to that | "Gmail In has had no usable answer from Google since 01:02 UTC (...); still retrying" |
| **An operator must change something**: 403 (no rights, or a sign-in without the access), 404, 400 and other refusals; or a setting cannot be used (no service chosen, a label that does not exist) | 5 minutes | "Google refused access: give the account ... rights ...", or "Google refuses what this node asks for: check its settings ..." |
| **The service is not signed in**: never, or signed out, also because Google refused to renew its access; nothing is asked of Google | the normal interval | "Google is not signed in: open the service 'x' in Settings › Services and press Sign in. The trigger goes on by itself after that." |
| **The sign-in is refused**: 401 with a fresh token too | one interval, then 5 intervals and 110 seconds; after 5 refusals **no more calls with the access token that was refused** | "The service 'x' may need signing in again: ...", then "Google refused the sign-in 5 times. Sign the service 'x' in again in Settings › Services; the trigger then goes on by itself." |

More tries of a refused sign-in could lock the account. The 5 tries are spread over 16 intervals and 331 seconds (about
21 minutes with 60 seconds), as long as Google 0.5.5 went on trying. An outage in between does not start the count again; a poll that
works does, and so does an answer that got past the sign-in. At every scheduled poll, also between two tries, the trigger
looks whether the server has a new access token, without asking Google. A new one is tried once: after a new sign-in the
trigger goes on by itself, with no reset, and a token that the server renewed by itself (about every hour) costs one more
try. If that is refused too, nothing new is said, and the alarm stays. After it stops the node still shows as Enabled. A
reset, a deploy that changes the node, a disable and enable or a server restart starts the 5 tries anew, and a poll by hand that works ends the stop. **At an interval of 150 seconds or more
the trigger does not stop:** it tries at every interval, its alarm says "The sign-in at Google is still being refused; the
trigger tries again every ...", and the log says so once. An outage has one error line in the node log when it begins or its cause
changes, and one info line when it ends ("... reached Google again after 42 minutes").

**The node's context is full** (the share set by `modcron.context.memory`; the engine refuses a write that would grow
it with `ContextFull`): the place (cursor, sync token, page token, the recent ids) cannot be saved. This is handled like
storage that cannot be reached, not as a failed poll: the node's alarm says "Context is full: the trigger's place could
not be saved", the poll ends with the saved place where it was, and the
next poll tries again; the next poll that works clears the alarm. Nothing is lost (the place did not move) and nothing
is sent twice while the node runs: what a poll already sent from the page (Gmail In's and Calendar In's recent ids,
Drive In's changes of the page) is kept in memory and skipped when the page is read again. Only a reset, deploy or
restart of the trigger while the context is still full forgets that memory, and then the page is sent again (at least
once). Free room in the context or raise `modcron.context.memory` to end it.

Every poll that works clears the alarm. Gmail In skips a mail only when it can never be sent: Gmail refuses its id
(400), it is over the 10 MB answer limit, the server says it can never pass it on, or it cannot be read as a mail. (A mail deleted before it could be fetched,
404 or 410, is passed over with a warn line only: nothing is lost.) A skip raises the
node's alarm naming the mail ("Skipped mail <id>: ...", with its subject if it was too large, so you can find it in Gmail) until the next poll that works, with a warn line; the mail is
not sent on `out`.

Triggered by hand, a poll runs at once, also during an
outage, and its caller gets the real error.

Every node says in its description what goes to the error output. A Google error becomes the error record
`Google error <code> <status>: <message>`. Throttling (429, 403 rateLimitExceeded, and 5xx on calls other than POST and
PATCH) is tried again after 1, 2, 4 ... seconds, at most 30, and Retry-After is respected. A POST or PATCH that Google
may have received is never sent again by itself: after a 5xx, a timeout or a lost connection its error ends with
"it may or may not have been carried out". A call that could not connect says that nothing was sent. A 401 (Google
refused the token, so nothing was done) is tried once more, signed with the server's current token. A 403 that is not
a rate limit is not repeated by a node (a token does not give the account a right or scope it lacks; a mail is not sent
twice): it goes to the error output at once. Triggers keep one more try after such a 403, as described above, because
for them it may mean the service is now signed in as another account.

### Addresses and the sign-in token

- **Values in addresses are encoded.** The nodes put ids and names (message, event, file, task list, spreadsheet ids, ranges) into an address as one encoded piece, so an id with `/`, `+` or `=` works. Google API Request's *Address* is a whole address rendered with `Path.renderUrl` (Modcron's path rules): `{{payload.id}}` is encoded too, a `{{path}}` in the host is refused, and a path taken from the message needs `{{{payload.path}}}` (inserted as it is). A field that is only a placeholder takes a whole address as it is (`{{payload.url}}`).
- **The token only goes to googleapis.com.** Every signed call is checked first (`GoogleClient.checkAddress`): https, port 443, no user info, a host that is `googleapis.com` or under it, and no part of the path that steps up to a folder above, however it is written. Otherwise the message goes to the error output naming the address. Whole addresses are accepted on purpose in two places, both through that check: Google API Request's *Address*, and the address of a resumable upload session that Google gives to Google Drive. Paging uses `pageToken` only, never an address from an answer. A redirect is followed and signed only when it passes the same check.

## Build

Needs Java 26 or newer and Maven. It compiles against the [Modcron Node API](https://github.com/modcron/modcron-node-api) (`com.modcron:modcron-node-api`; its [releases page](https://github.com/modcron/modcron-node-api/releases) has the jar and the `mvn install:install-file` command in its README). Its tests run on Modcron's engine and test harness, which are not public yet, so the full `mvn verify` cannot be run from outside yet. Until then, install the released plugin jar into a Modcron server (Plugins tab, "Install from GitHub", or copy it into `<dataDir>/plugins`).

On a machine that has the Node API and Modcron's engine and test harness, `mvn package` builds `target/modcron-nodes-google-<version>.jar`. Its manifest carries the plugin descriptor (`Modcron-Plugin-Repository: modcron/modcron-nodes-google`). `release.sh` makes a GitHub release of it.

## Not yet verified against the live Google APIs

Nothing in this plugin has called the real Google yet: every test runs against `FakeGoogle` and `FakeGmail`, which answer the way the documentation says Google does. These are the first things to try when you sign in:

- **The account check of the triggers** (Gmail `users/me/profile`, Calendar `calendars/primary?fields=id`, Drive `about?fields=user(permissionId)`, once per access token) follows the API documentation; it has not been seen with a real account, nor a switch of account on a service, nor which narrower scopes refuse which of these reads.
- **The sign-in itself.** The service adds `access_type=offline&prompt=consent` to the authorisation address so Google returns a refresh token every time. Neither that nor the token refresh has been tried with Google; the server's OAuth flow has only been run against a fake provider. The 7-day limit for apps in *Testing* has not been seen either.
- **Scopes.** The default set is broad (`gmail.modify`, `calendar`, `drive`, `spreadsheets`, `contacts`, `tasks`). Whether an unverified app in *Production* gets all of them for a single owner without more steps has not been tried.
- **Gmail In** reads `history.list` from a saved `historyId`, and treats `404` as "Google no longer has that history" and starts again from the profile's current `historyId`. With a search, the history result is cross-checked against a search of up to 5,000 messages. Neither the 404 path nor history across several pages has been seen with real Gmail.
- **Google Calendar In** uses sync tokens (`410` means start again). Google gives no sync token for a list bounded by `timeMin` or `updatedMin` and refuses them next to a token, so the token comes from a full list of the calendar (deleted events included), and "upcoming" (first run) and "changed since the last poll" (after a `410`) are decided by the plugin. In *before-start* mode it lists upcoming events with repeating events expanded. How Google pages a large calendar, and its time zones for whole-day events, have not been tried.
- **Google Drive In** starts from `changes/startPageToken` and takes `400` and `404` on a saved page token as "start again" only if Google takes a new page token; otherwise the saved one stays, and the changes in between are sent once Google answers again. Shared drives (the `supportsAllDrives` parameters) have not been tried.
- **Drive upload.** Files over 5 MB use a resumable upload, sent in **one** `PUT` to the session address Google returns (not in pieces, and with no resume after a failure). How Google handles big files that way has not been tried. Exports of Google documents follow the export formats in the documentation, which were not checked.
- **Sheets** writes with `valueInputOption` and appends with `insertDataOption=INSERT_ROWS`. With *Input* `user-entered` (the default) text that starts with `=`, `+`, `-` or `@` and is not a number gets a leading `'`, which Sheets takes as "text" and does not show, so a value from a message never becomes a formula (`IMPORTXML` and the like could fetch or send data when the sheet is opened); `user-entered-formulas` lets formulas through, `raw` stores everything as given. That the apostrophe is hidden and the cell stays text has not been checked against the live API. *Match columns by header* reads the header row before it appends. Sheet names with spaces or quotes in A1 notation have not been tried.
- **Contacts** (People API) uses `people:searchContacts` with a `readMask`. Google says a search needs a warm-up request first, and the node does not send one, so the first search after a while may come back empty.
- **Throttling** waits for `Retry-After`, or backs off 1, 2, 4 … seconds (at most 30). Google's real per-user and per-project quotas were not tried.

## Register your own OAuth client (once per owner)

Modcron ships no Google client id: you register your own in Google Cloud.

1. In the [Google Cloud console](https://console.cloud.google.com/) create a project and enable the APIs you will use (Gmail API, Google Calendar API, Google Drive API, Google Sheets API, People API, Tasks API).
2. Open *APIs & Services > OAuth consent screen*, choose *External*, fill in the app name and your address, add your own Google account as a *test user*.
3. Open *Credentials > Create credentials > OAuth client ID*, type *Web application*, and add the redirect address that the service form shows as an authorised redirect URI.
4. Copy the client id and the client secret into a new service of type `google-account` in Modcron, then press Sign in.

   **A server without an https address** (for example `http://192.168.1.20:8080` on a LAN): Google accepts a plain `http` redirect URI only for `localhost`, and no bare IP addresses. On the service's form choose *Use a different redirect URL…* and enter one Google accepts, such as `http://localhost/modcron/callback` or an `https` address on a domain you control, and add exactly that as the authorised redirect URI in step 3. It need not reach the server. Deploy, press Sign in, allow the access; the browser then lands on that address (usually a page that does not load). Copy the whole address from the address bar into *Paste the address your browser ended up at* and press Finish, within 15 minutes. Do not use someone else's site: the address carries the one-off code.
5. Google shows *"Google hasn't verified this app"*: that is your own app, so choose *Advanced > Go to (app name)*, and allow the access. While the app is in *Testing*, Google ends the sign-in after 7 days; set the publishing status to *In production* (it stays unverified, with a warning screen, for a single owner) to stop that.

The default scopes cover the nodes in this plugin and can be edited on the service.

## First flow: new mail to the Debug node

1. Register your OAuth client as above and keep the client id and secret at hand.
2. In Modcron, add a **service** of type `google-account` (to the server, or to the namespace of the flow). Paste the client id and the client secret, leave the default scopes, save, and press *Sign in*. Allow the access on the Google screens (including the "unverified app" one). The service now shows as signed in.
3. In a flow, drag in a **Gmail In** node. Choose the service, leave Label on `INBOX`, and keep *First run* on `from-now` (use `existing` to emit the mail that is already there). The poll interval is 60 seconds; lower it to as little as 5.
4. Drag in a **Debug** node and wire the output of Gmail In to it. Deploy.
5. Send yourself a mail. Within one interval a message appears in Debug: the payload holds `subject`, `from`, `text`, `html`, `attachments` and the rest.
6. To answer it, add a **Gmail** node after Gmail In: operation `reply`, Message id `{{payload.id}}`, Body `Thanks, got it.` Wire its error output to a Debug node to see Google's `code`, `status` and `message` if a call fails.

## Licence

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright 2026 Luumo Factory Limited.
