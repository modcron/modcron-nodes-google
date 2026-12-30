// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;

import com.modcron.node.Context;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-drive-in",
    name = "Google Drive In",
    category = "google",
    icon = "cloud-download",
    description =
        "Sends one message into the flow for each file in Google Drive that is created or changed,"
            + " using Drive's changes API: it asks for what changed since a saved page token, so"
            + " it can poll often and never misses or repeats a change. The payload is the file"
            + " (id, name, mimeType, parents, size, modifiedTime, webViewLink, trashed ...) plus"
            + " change (created, updated, trashed or removed) and changedAt. 'Only in folder'"
            + " limits it to files directly in one folder. Files that are trashed or removed are"
            + " sent only with 'Also trashed and removed files' (a removed file has only id,"
            + " change and removed). The first run starts from now: files that are already there"
            + " are not sent. The page token is kept in the node context, so a restart carries on"
            + " where it stopped. If Google refuses the saved token but takes a new one (the"
            + " saved one no longer exists), the node starts from now with the new one and writes a"
            + " warning to the node log; changes in between are lost. If it refuses the new one too"
            + " (a shared drive out of reach), the saved token stays, and the changes in between are"
            + " sent once Google answers again. After a switch of account it starts from now too, and"
            + " what happened in between is not sent."
            + PollingTrigger.FAILURES_HELP
            + PollingTrigger.ACCOUNT_HELP
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
// The engine finds the config type from the interface named here, not through PollingTrigger.
public class DriveIn extends PollingTrigger<DriveIn.Config> implements TriggerNode<DriveIn.Config> {
  static final String CURSOR = "drive.cursor";

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Only in folder",
              kind = FieldKind.TEXT,
              help = "A folder id. Only files directly in this folder are sent. Empty: all files.")
          String folder,
      @Field(
              label = "Shared drive",
              kind = FieldKind.TEXT,
              help = "A shared drive id to watch instead of My Drive. Empty: My Drive.")
          String driveId,
      @Field(
              label = "Also trashed and removed files",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Send a message when a file is moved to the trash or removed.")
          Boolean includeRemoved,
      @Field(
              label = "Poll interval (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to ask Drive. At least 5.")
          Integer pollSeconds) {}

  private final ClientSource clients;

  public DriveIn() {
    this(Accounts.SERVER);
  }

  DriveIn(ClientSource clients) {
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
    return p;
  }

  private static final String CHANGE_FIELDS =
      "nextPageToken,newStartPageToken,changes(changeType,removed,fileId,time,file("
          + Drive.FILE_FIELDS
          + "))";

  @Override
  ClientSource clientSource() {
    return clients;
  }

  /** Drive's own id of the user (drive scopes, as the changes calls). */
  @Override
  String readAccount(GoogleClient g) throws Exception {
    return g.json(Req.get(Drive.API + "/about").param("fields", "user(permissionId)"))
        .path("user")
        .path("permissionId")
        .asString("");
  }

  @Override
  void callWithoutPlace(TriggerHost<Config> host, GoogleClient g) throws Exception {
    startToken(g, scope(host.config()));
  }

  private static String scope(Config c) {
    return blank(c.driveId()) ? "" : c.driveId().strip();
  }

  @Override
  List<String> placeKeys() {
    return List.of(CURSOR);
  }

  /**
   * The page whose changes were sent while the place was not saved (the context was full), and the
   * keys of the changes sent: in memory only, so the page read again sends none of them twice. A
   * reset or restart while the context is still full forgets them (at least once).
   */
  private String sentToken;

  private Set<String> sentChanges;

  @Override
  void placeDropped() {
    sentToken = null;
    sentChanges = null;
  }

  @Override
  String service(Config c) {
    return c.service();
  }

  @Override
  String place(TriggerHost<Config> host) {
    JsonNode cursor = host.context(Context.Level.NODE).get(CURSOR);
    return cursor == null ? "the first run" : "page token " + cursor.path("pageToken").asString("");
  }

  @Override
  void poll(TriggerHost<Config> host) throws Exception {
    Config c = host.config();
    GoogleClient g = roundClient(host);
    Context ctx = host.context(Context.Level.NODE);
    String scope = scope(c);
    JsonNode cursor = ctx.get(CURSOR);
    if (cursor == null || !scope.equals(cursor.path("driveId").asString(""))) {
      save(ctx, startToken(g, scope), scope);
      return;
    }
    String token = cursor.path("pageToken").asString();
    while (token != null) {
      checkNotStopped();
      JsonNode page;
      try {
        page = page(g, token, scope);
      } catch (GoogleException e) {
        if (e.code() != 400 && e.code() != 404) {
          throw e;
        }
        // The page token may be no longer valid, or something else is wrong (a shared drive out of
        // reach, a proxy's 404), which can pass: then the place must stay, or every change in
        // between is lost. It is the token only if a new one is taken and this one still is not.
        String fresh = startToken(g, scope);
        page(g, fresh, scope);
        try {
          page = page(g, token, scope);
        } catch (GoogleException still) {
          if (still.code() != 400 && still.code() != 404) {
            throw still;
          }
          host.log()
              .warn(
                  "Drive no longer accepts the page token ("
                      + Why.of(still)
                      + "): starting from now");
          save(ctx, fresh, scope);
          return;
        }
      }
      // The changes of this page already sent, if the place was not saved last time (the context
      // was full): they are not sent again.
      Set<String> sent =
          token.equals(sentToken) && sentChanges != null ? sentChanges : new LinkedHashSet<>();
      sentToken = token;
      sentChanges = sent;
      for (JsonNode change : page.path("changes")) {
        String key =
            change.path("fileId").asString("")
                + "@"
                + change.path("time").asString("")
                + "@"
                + change.path("removed").asBoolean(false);
        if (sent.contains(key)) {
          continue;
        }
        emit(host, change);
        sent.add(key);
      }
      String next = page.path("nextPageToken").asString(null);
      if (next != null) {
        save(ctx, next, scope);
      } else {
        save(ctx, page.path("newStartPageToken").asString(token), scope);
      }
      sentToken = null; // the place has moved past this page
      sentChanges = null;
      token = next;
    }
  }

  private static JsonNode page(GoogleClient g, String token, String scope) throws NodeError {
    return g.json(
        Req.get(Drive.API + "/changes")
            .param("pageToken", token)
            .param("pageSize", 100)
            .param("includeRemoved", "true")
            .param("includeItemsFromAllDrives", "true")
            .param("supportsAllDrives", "true")
            .param("driveId", scope)
            .param("fields", CHANGE_FIELDS));
  }

  private static String startToken(GoogleClient g, String scope) throws Exception {
    return g.json(
            Req.get(Drive.API + "/changes/startPageToken")
                .param("supportsAllDrives", "true")
                .param("driveId", scope))
        .path("startPageToken")
        .asString();
  }

  private void emit(TriggerHost<Config> host, JsonNode change) {
    Config c = host.config();
    boolean also = Boolean.TRUE.equals(c.includeRemoved());
    String id = change.path("fileId").asString("");
    JsonNode file = change.path("file");
    ObjectNode payload;
    if (change.path("removed").asBoolean(false) || !file.isObject()) {
      if (!also) {
        return;
      }
      payload = Support.obj();
      payload.put("id", id);
      payload.put("removed", true);
      payload.put("change", "removed");
    } else {
      if (!blank(c.folder()) && !hasParent(file, c.folder().strip())) {
        return;
      }
      if (file.path("trashed").asBoolean(false) && !also) {
        return;
      }
      payload = ((ObjectNode) file).deepCopy();
      payload.put("change", change(file));
    }
    payload.put("changedAt", change.path("time").asString(host.now().toString()));
    host.emit("out", host.newMessage(payload));
  }

  private static boolean hasParent(JsonNode file, String folder) {
    for (JsonNode p : file.path("parents")) {
      if (p.asString().equals(folder)) {
        return true;
      }
    }
    return false;
  }

  static String change(JsonNode file) {
    if (file.path("trashed").asBoolean(false)) {
      return "trashed";
    }
    try {
      Instant created = Instant.parse(file.path("createdTime").asString());
      Instant modified = Instant.parse(file.path("modifiedTime").asString());
      return Duration.between(created, modified).abs().compareTo(Duration.ofSeconds(5)) <= 0
          ? "created"
          : "updated";
    } catch (RuntimeException e) {
      return "updated";
    }
  }

  private static void save(Context ctx, String pageToken, String scope) {
    ObjectNode n = Support.obj();
    n.put("pageToken", pageToken);
    n.put("driveId", scope);
    ctx.set(CURSOR, n);
  }
}
