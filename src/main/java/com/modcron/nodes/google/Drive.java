// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.enc;
import static com.modcron.nodes.google.Support.obj;

import com.modcron.node.Attachment;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-drive",
    name = "Google Drive",
    category = "google",
    icon = "brand-google-drive",
    simulateSafe = false,
    description =
        "Works with files in Google Drive (My Drive and shared drives) with a Google account"
            + " service. Pick an operation: list (search with Drive's query syntax, or the"
            + " files in a folder), get (a file's details), download (the file's content goes"
            + " into the message's attachments; a Google document, sheet or slide is exported"
            + " as pdf, docx, xlsx, pptx, csv, txt, html or png), upload (an attachment of the"
            + " message becomes a new file, or replaces the content of an existing one; big files"
            + " use a resumable upload), create-folder, move (to another folder), copy, trash"
            + " (can be undone in Drive), delete (permanently) and share (give a person, group,"
            + " domain or anyone with the link a role). The result is written to the result path:"
            + " list gives {files, count}; the others give Google's file (id, name, mimeType,"
            + " parents, size, modifiedTime, webViewLink, trashed ...); share gives the"
            + " permission and fileId; delete gives {id, deleted}. File and folder ids come from"
            + " paths, such as {{payload.id}}, so nodes chain. Throttling (429, or 403"
            + " rateLimitExceeded) is tried again after 1, 2, 4 ... seconds (at most 30). These go"
            + " to the error output with the message unchanged and an error record made of"
            + " Google's code, status and message (for example 'Google error 404 NOT_FOUND: File"
            + " not found: abc.'): any answer Google refuses; a network failure or the time"
            + " limit; a missing required field; an attachment that is not on the message; a"
            + " file that is not exportable as the type asked for. The call really happens, even"
            + " in a preview, so this node is not safe to simulate.")
public class Drive implements ProcessNode<Drive.Config> {
  static final String API = "https://www.googleapis.com/drive/v3";
  static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3";
  static final String FOLDER = "application/vnd.google-apps.folder";
  static final String FILE_FIELDS =
      "id,name,mimeType,parents,size,createdTime,modifiedTime,webViewLink,trashed,driveId,md5Checksum,owners(emailAddress,displayName)";

  /** Uploads above this many bytes use the resumable upload. Not final so tests can lower it. */
  static int resumableOver = 5 * 1024 * 1024;

  static final Set<String> OPERATIONS =
      Set.of(
          "list",
          "get",
          "download",
          "upload",
          "create-folder",
          "move",
          "copy",
          "trash",
          "delete",
          "share");

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {
                "list",
                "get",
                "download",
                "upload",
                "create-folder",
                "move",
                "copy",
                "trash",
                "delete",
                "share"
              },
              defaultValue = "\"list\"",
              help = "What to do. The fields below apply to the operations named in their help.")
          String operation,
      @Field(
              templates = true,
              label = "Query",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help =
                  "Drive search, for example \"name contains 'invoice' and mimeType ="
                      + " 'application/pdf'\". Empty lists everything (not the trash)."
                      + Support.TEMPLATE)
          String query,
      @Field(
              templates = true,
              label = "In folder",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help =
                  "Only files directly in this folder id (root for My Drive)." + Support.TEMPLATE)
          String inFolder,
      @Field(
              label = "Include the trash",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=list",
              help = "Also list files in the trash.")
          Boolean includeTrashed,
      @Field(
              label = "Order by",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help = "For example 'modifiedTime desc' or 'name'. Empty: Drive's own order.")
          String orderBy,
      @Field(
              label = "Most files",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list",
              help = "How many files at most; more pages are fetched as needed. 0 for all.")
          Integer limit,
      @Field(
              templates = true,
              label = "File id",
              kind = FieldKind.TEXT,
              showWhen = "operation=get|download|upload|move|copy|trash|delete|share",
              defaultValue = "\"{{payload.id}}\"",
              help =
                  "The id of the file or folder. Used by get, download, move, copy, trash, delete"
                      + " and share; with upload it names the file whose content is replaced"
                      + " (empty: a new file)."
                      + Support.TEMPLATE)
          String fileId,
      @Field(
              label = "Export as",
              kind = FieldKind.TEXT,
              showWhen = "operation=download",
              help =
                  "For Google documents, sheets and slides: pdf, docx, xlsx, pptx, csv, txt, html,"
                      + " png, or a full MIME type. Empty: docx, xlsx and pptx, and pdf for"
                      + " others. Ignored for ordinary files.")
          String exportAs,
      @Field(
              templates = true,
              label = "Attachment",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload",
              help = "The name of the message's attachment to upload." + Support.TEMPLATE)
          String attachment,
      @Field(
              templates = true,
              label = "Name",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload|create-folder|copy",
              help =
                  "The file or folder name. Used by upload (empty: the attachment's name),"
                      + " create-folder and copy (empty: Drive's 'Copy of ...')."
                      + Support.TEMPLATE)
          String name,
      @Field(
              templates = true,
              label = "Folder",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload|create-folder|copy|move",
              help =
                  "A folder id. Used by upload, create-folder and copy (where the new file goes;"
                      + " empty: My Drive) and move (the folder to move to)."
                      + Support.TEMPLATE)
          String folder,
      @Field(
              label = "Content type",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload",
              help = "Empty: the attachment's own content type.")
          String contentType,
      @Field(
              label = "Share with",
              kind = FieldKind.SELECT,
              options = {"user", "group", "domain", "anyone"},
              defaultValue = "\"user\"",
              showWhen = "operation=share",
              help = "Who gets access: a person, a group, a whole domain, or anyone with the link.")
          String shareType,
      @Field(
              templates = true,
              label = "Address or domain",
              kind = FieldKind.TEXT,
              showWhen = "operation=share",
              help =
                  "The e-mail address of the person or group, or the domain. Not used for"
                      + " anyone."
                      + Support.TEMPLATE)
          String shareWith,
      @Field(
              label = "Role",
              kind = FieldKind.TEXT,
              options = {"reader", "commenter", "writer"},
              defaultValue = "\"reader\"",
              showWhen = "operation=share",
              help =
                  "What they may do. The names offered are the usual ones; any other role Google"
                      + " accepts (such as organizer or fileOrganizer on a shared drive) is sent as"
                      + " typed.")
          String role,
      @Field(
              label = "Tell them by e-mail",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=share",
              help = "Send Google's notification e-mail to a person or group.")
          Boolean tellThem,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private final ClientSource clients;

  public Drive() {
    this(Accounts.SERVER);
  }

  Drive(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (blank(c.operation()) || !OPERATIONS.contains(c.operation())) {
      p.add(Problem.error("operation", "Choose an operation."));
    }
    return p;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = blank(c.operation()) ? "list" : c.operation();
    GoogleClient g = clients.client(host, c.service());
    Message out =
        switch (op) {
          case "list" -> list(g, c, in);
          case "get" -> Support.put(in, c.resultPath(), g.json(file(c, in)));
          case "download" -> {
            // The file is read into working memory reserved for it first, and attached from there.
            try (Downloads into = new Downloads(host.memory(), host.simulating())) {
              yield download(g, c, in, into);
            }
          }
          case "upload" -> upload(g, c, in);
          case "create-folder" -> createFolder(g, c, in);
          case "move" -> move(g, c, in);
          case "copy" -> copy(g, c, in);
          case "trash" -> trash(g, c, in);
          case "delete" -> delete(g, c, in);
          case "share" -> share(g, c, in);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", out);
  }

  private static Req withDrives(Req r) {
    return r.param("supportsAllDrives", "true");
  }

  private Req file(Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    return withDrives(Req.get(API + "/files/" + enc(id))).param("fields", FILE_FIELDS);
  }

  private Message list(GoogleClient g, Config c, Message in) throws NodeError {
    List<String> terms = new ArrayList<>();
    String q = Support.text(c.query(), in);
    if (!q.isEmpty()) {
      terms.add("(" + q + ")");
    }
    String folder = Support.text(c.inFolder(), in);
    if (!folder.isEmpty()) {
      terms.add("'" + folder.replace("\\", "\\\\").replace("'", "\\'") + "' in parents");
    }
    if (!Boolean.TRUE.equals(c.includeTrashed())) {
      terms.add("trashed = false");
    }
    int limit = c.limit() == null ? 100 : Math.max(0, c.limit());
    Req req =
        withDrives(Req.get(API + "/files"))
            .param("includeItemsFromAllDrives", "true")
            .param("q", String.join(" and ", terms))
            .param("orderBy", c.orderBy())
            .param("pageSize", limit == 0 ? 1000 : Math.min(limit, 1000))
            .param("fields", "nextPageToken,files(" + FILE_FIELDS + ")");
    ArrayNode files = g.pages(req, "files", limit);
    ObjectNode r = obj();
    r.set("files", files);
    r.put("count", files.size());
    return Support.put(in, c.resultPath(), r);
  }

  private static final Map<String, String> EXPORT_TYPES =
      Map.ofEntries(
          Map.entry("pdf", "application/pdf"),
          Map.entry(
              "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
          Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
          Map.entry(
              "pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
          Map.entry("csv", "text/csv"),
          Map.entry("txt", "text/plain"),
          Map.entry("html", "text/html"),
          Map.entry("png", "image/png"));

  private Message download(GoogleClient g, Config c, Message in, Downloads into)
      throws NodeError {
    JsonNode meta = g.json(file(c, in));
    String id = meta.path("id").asString();
    String name = meta.path("name").asString(id);
    String mime = meta.path("mimeType").asString("");
    Reply content;
    String type = mime;
    if (mime.startsWith("application/vnd.google-apps.")) {
      if (mime.equals(FOLDER)) {
        throw new NodeError("A folder cannot be downloaded");
      }
      String ext = Support.text(c.exportAs(), in).toLowerCase();
      if (ext.isEmpty()) {
        ext =
            switch (mime) {
              case "application/vnd.google-apps.document" -> "docx";
              case "application/vnd.google-apps.spreadsheet" -> "xlsx";
              case "application/vnd.google-apps.presentation" -> "pptx";
              case "application/vnd.google-apps.drawing" -> "png";
              default -> "pdf";
            };
      }
      type = EXPORT_TYPES.getOrDefault(ext, ext);
      if (EXPORT_TYPES.containsKey(ext)) {
        name = name + "." + ext;
      }
      content =
          g.send(
              Req.get(API + "/files/" + enc(id) + "/export")
                  .param("mimeType", type)
                  .allowBytes(Req.DOWNLOAD_MAX),
              into.reader(g.timeout()));
    } else {
      content =
          g.send(
              withDrives(Req.get(API + "/files/" + enc(id)))
                  .param("alt", "media")
                  .allowBytes(Req.DOWNLOAD_MAX),
              into.reader(g.timeout()));
    }
    Message out = Support.put(in, c.resultPath(), meta);
    return into.attach(out, unique(out, name), type, content.body());
  }

  private static String unique(Message m, String name) {
    if (!m.attachments().containsKey(name)) {
      return name;
    }
    for (int i = 2; ; i++) {
      String n = name + " (" + i + ")";
      if (!m.attachments().containsKey(n)) {
        return n;
      }
    }
  }

  private Message upload(GoogleClient g, Config c, Message in) throws NodeError {
    String attName = Support.required(c.attachment(), in, "Attachment");
    Attachment a = in.attachments().get(attName);
    if (a == null) {
      throw new NodeError("The message has no attachment named '" + attName + "'");
    }
    byte[] data = a.copyBytes();
    String type = blank(c.contentType()) ? a.contentType() : c.contentType().strip();
    if (blank(type)) {
      type = "application/octet-stream";
    }
    String existing = Support.text(c.fileId(), in);
    String name = Support.text(c.name(), in);
    ObjectNode meta = obj();
    if (!name.isEmpty() || existing.isEmpty()) {
      meta.put("name", name.isEmpty() ? attName : name);
    }
    String folder = Support.text(c.folder(), in);
    if (!folder.isEmpty() && existing.isEmpty()) {
      meta.putArray("parents").add(folder);
    }
    String method = existing.isEmpty() ? "POST" : "PATCH";
    String url = UPLOAD + "/files" + (existing.isEmpty() ? "" : "/" + enc(existing));
    JsonNode result;
    if (data.length > resumableOver) {
      Reply start =
          g.send(
              withDrives(Req.of(method, url))
                  .param("uploadType", "resumable")
                  .param("fields", FILE_FIELDS)
                  .header("X-Upload-Content-Type", type)
                  .json(meta));
      String session = start.header("location");
      if (blank(session)) {
        throw new NodeError("Google gave no upload address");
      }
      GoogleApiRequest.checkUrl(session);
      Reply done = g.send(Req.of("PUT", session).bytes(type, data));
      result = parse(done);
    } else {
      String boundary = "modcron-" + UUID.randomUUID();
      ByteArrayOutputStream body = new ByteArrayOutputStream();
      write(
          body,
          "--"
              + boundary
              + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
              + meta
              + "\r\n");
      write(body, "--" + boundary + "\r\nContent-Type: " + Mime.clean(type) + "\r\n\r\n");
      body.writeBytes(data);
      write(body, "\r\n--" + boundary + "--");
      Req req =
          withDrives(Req.of(method, url))
              .param("uploadType", "multipart")
              .param("fields", FILE_FIELDS)
              .bytes("multipart/related; boundary=" + boundary, body.toByteArray());
      result = g.json(req);
    }
    return Support.put(in, c.resultPath(), result);
  }

  private static JsonNode parse(Reply r) throws NodeError {
    try {
      return r.json();
    } catch (RuntimeException e) {
      throw GoogleClient.notJson(r, e);
    }
  }

  private static void write(ByteArrayOutputStream out, String s) {
    out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
  }

  private Message createFolder(GoogleClient g, Config c, Message in) throws NodeError {
    ObjectNode body = obj();
    body.put("name", Support.required(c.name(), in, "Name"));
    body.put("mimeType", FOLDER);
    String folder = Support.text(c.folder(), in);
    if (!folder.isEmpty()) {
      body.putArray("parents").add(folder);
    }
    Req req = withDrives(Req.of("POST", API + "/files")).param("fields", FILE_FIELDS).json(body);
    return Support.put(in, c.resultPath(), g.json(req));
  }

  private Message move(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    String to = Support.required(c.folder(), in, "Folder");
    JsonNode current =
        g.json(withDrives(Req.get(API + "/files/" + enc(id))).param("fields", "parents"));
    List<String> old = new ArrayList<>();
    current.path("parents").forEach(p -> old.add(p.asString()));
    Req req =
        withDrives(Req.of("PATCH", API + "/files/" + enc(id)))
            .param("addParents", to)
            .param("removeParents", String.join(",", old))
            .param("fields", FILE_FIELDS)
            .json(obj());
    return Support.put(in, c.resultPath(), g.json(req));
  }

  private Message copy(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    ObjectNode body = obj();
    String name = Support.text(c.name(), in);
    if (!name.isEmpty()) {
      body.put("name", name);
    }
    String folder = Support.text(c.folder(), in);
    if (!folder.isEmpty()) {
      body.putArray("parents").add(folder);
    }
    Req req =
        withDrives(Req.of("POST", API + "/files/" + enc(id) + "/copy"))
            .param("fields", FILE_FIELDS)
            .json(body);
    return Support.put(in, c.resultPath(), g.json(req));
  }

  private Message trash(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    ObjectNode body = obj();
    body.put("trashed", true);
    Req req =
        withDrives(Req.of("PATCH", API + "/files/" + enc(id)))
            .param("fields", FILE_FIELDS)
            .json(body);
    return Support.put(in, c.resultPath(), g.json(req));
  }

  private Message delete(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    g.send(withDrives(Req.of("DELETE", API + "/files/" + enc(id))));
    ObjectNode r = obj();
    r.put("id", id);
    r.put("deleted", true);
    return Support.put(in, c.resultPath(), r);
  }

  private Message share(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.fileId(), in, "File id");
    String type = blank(c.shareType()) ? "user" : c.shareType();
    ObjectNode body = obj();
    body.put("type", type);
    body.put("role", blank(c.role()) ? "reader" : c.role());
    if (!type.equals("anyone")) {
      String with = Support.required(c.shareWith(), in, "Address or domain");
      body.put(type.equals("domain") ? "domain" : "emailAddress", with);
    }
    boolean notify =
        Boolean.TRUE.equals(c.tellThem()) && (type.equals("user") || type.equals("group"));
    Req req =
        withDrives(Req.of("POST", API + "/files/" + enc(id) + "/permissions"))
            .param("sendNotificationEmail", notify ? "true" : "false")
            .json(body);
    JsonNode permission = g.json(req);
    ObjectNode r = obj();
    r.put("fileId", id);
    r.set("permission", permission);
    return Support.put(in, c.resultPath(), r);
  }
}
