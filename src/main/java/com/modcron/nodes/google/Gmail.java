// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.enc;
import static com.modcron.nodes.google.Support.obj;

import com.modcron.node.Attachment;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "gmail",
    name = "Gmail",
    category = "google",
    icon = "brand-gmail",
    simulateSafe = false,
    description =
        "Reads and sends mail through the Gmail API with a Google account service. Pick an"
            + " operation: list (search with Gmail's own query syntax, such as 'from:a@b.com"
            + " is:unread'), get (one message with its headers, text and HTML bodies and the list"
            + " of its attachments), attachments (puts the attachments of a message into the"
            + " message's attachments), send, reply (stays in the same thread), draft (saves a"
            + " draft), modify (adds and removes labels; this is how to mark read, archive, star"
            + " and trash), delete (permanently), labels-list and labels-create. The result is"
            + " written to the result path: a list gives {messages, count}; get, attachments and"
            + " fetch-each give the parsed message with id, threadId, labelIds, snippet,"
            + " receivedAt, subject, from, fromAddress, to, cc, bcc, replyTo, date, messageId,"
            + " headers, text, html and attachments (filename, mimeType, size, attachmentId; a file"
            + " put into the message under another name, as its own was taken, has that name as"
            + " filename and its own as originalName);"
            + " send, reply and draft give the ids Google made. Message ids come from paths, such"
            + " as {{payload.id}}, so nodes chain. Send, reply and draft attach the message's"
            + " attachments named in 'Attach'. Throttling (429, or 403 rateLimitExceeded) is tried"
            + " again after 1, 2, 4 ... seconds (at most 30). These go to the error output with"
            + " the message unchanged and an error record made of Google's code, status and"
            + " message (for example 'Google error 404 NOT_FOUND: Requested entity was not"
            + " found.'): any answer Google refuses; a network failure or the time limit; an"
            + " empty or invalid required field; an attachment named in 'Attach' that the message"
            + " does not carry. The call really happens, even in a preview, so this node is not"
            + " safe to simulate.")
public class Gmail implements ProcessNode<Gmail.Config> {
  static final String API = "https://gmail.googleapis.com/gmail/v1/users/me";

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
                "attachments",
                "send",
                "reply",
                "draft",
                "modify",
                "delete",
                "labels-list",
                "labels-create"
              },
              defaultValue = "\"list\"",
              help = "What to do. The fields below apply to the operations named in their help.")
          String operation,
      @Field(
              templates = true,
              label = "Search",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help =
                  "Gmail search, as typed in Gmail: 'from:a@b.com is:unread newer_than:2d'."
                      + " Empty lists everything."
                      + Support.TEMPLATE)
          String query,
      @Field(
              templates = true,
              label = "Only in labels",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help =
                  "Label ids or names, separated by commas, that a message must have, for example"
                      + " INBOX. Empty for any."
                      + Support.TEMPLATE)
          String filterLabels,
      @Field(
              label = "Most messages",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen = "operation=list",
              help = "How many messages at most; more pages are fetched as needed. 0 for all.")
          Integer limit,
      @Field(
              label = "Fetch each message",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=list",
              help =
                  "Off: the list holds only id and threadId. On: one more call per message, and the"
                      + " list holds the parsed messages (as get gives them).")
          Boolean fetchEach,
      @Field(
              label = "Include spam and trash",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=list",
              help = "Search in Spam and Trash too.")
          Boolean includeSpamTrash,
      @Field(
              templates = true,
              label = "Message id",
              kind = FieldKind.TEXT,
              showWhen = "operation=get|attachments|reply|modify|delete",
              defaultValue = "\"{{payload.id}}\"",
              help =
                  "The id of the message. Used by get, attachments, reply, modify and delete."
                      + Support.TEMPLATE)
          String messageId,
      @Field(
              label = "Put attachments in the message",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=get",
              help = "Also download the attachments into the message's attachments.")
          Boolean downloadAttachments,
      @Field(
              templates = true,
              label = "Only attachments named",
              kind = FieldKind.TEXT,
              showWhen = "operation=attachments",
              help =
                  "File names, separated by commas. Empty for all attachments of the message."
                      + Support.TEMPLATE)
          String attachmentNames,
      @Field(
              templates = true,
              label = "To",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|reply|draft",
              help =
                  "Addresses, separated by commas ('Ann <ann@x.com>, bob@y.com'). Used by send and"
                      + " draft. On reply: empty answers the sender (and with 'Reply to all' the"
                      + " others); filled replaces the recipients."
                      + Support.TEMPLATE)
          String to,
      @Field(
              templates = true,
              label = "Cc",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|reply|draft",
              help = "Copy addresses. Used by send, reply and draft." + Support.TEMPLATE)
          String cc,
      @Field(
              templates = true,
              label = "Bcc",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|reply|draft",
              help = "Blind copy addresses. Used by send, reply and draft." + Support.TEMPLATE)
          String bcc,
      @Field(
              templates = true,
              label = "Subject",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|reply|draft",
              help =
                  "The subject. Used by send and draft. On reply: empty keeps the original's"
                      + " subject with 'Re: '."
                      + Support.TEMPLATE)
          String subject,
      @Field(
              templates = true,
              label = "Body",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=send|reply|draft",
              help =
                  "The text or HTML of the mail. Used by send, reply and draft." + Support.TEMPLATE)
          String body,
      @Field(
              label = "Body is",
              kind = FieldKind.SELECT,
              showWhen = "operation=send|reply|draft",
              options = {"text", "html"},
              defaultValue = "\"text\"",
              help = "Whether the body is plain text or HTML.")
          String bodyType,
      @Field(
              templates = true,
              label = "Attach",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|reply|draft",
              help =
                  "Names of the message's attachments to send, separated by commas; * for all."
                      + " Empty for none. Used by send, reply and draft."
                      + Support.TEMPLATE)
          String attach,
      @Field(
              label = "Reply to all",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=reply",
              help = "Also answer the original's other recipients (not yourself).")
          Boolean replyAll,
      @Field(
              templates = true,
              label = "Add labels",
              kind = FieldKind.TEXT,
              showWhen = "operation=modify",
              help =
                  "Label ids or names, separated by commas. System labels: STARRED, UNREAD, INBOX,"
                      + " TRASH, SPAM, IMPORTANT. To archive remove INBOX; to mark read remove"
                      + " UNREAD; to trash add TRASH."
                      + Support.TEMPLATE)
          String addLabels,
      @Field(
              templates = true,
              label = "Remove labels",
              kind = FieldKind.TEXT,
              showWhen = "operation=modify",
              help = "Label ids or names, separated by commas." + Support.TEMPLATE)
          String removeLabels,
      @Field(
              templates = true,
              label = "Label name",
              kind = FieldKind.TEXT,
              showWhen = "operation=labels-create",
              help =
                  "The name of the new label; 'Parent/Child' makes a nested one."
                      + Support.TEMPLATE)
          String labelName,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private final ClientSource clients;

  public Gmail() {
    this(Accounts.SERVER);
  }

  Gmail(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  public List<Problem> validate(Config c, com.modcron.node.DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (blank(c.operation())) {
      p.add(Problem.error("operation", "Choose an operation."));
    } else if (!OPERATIONS.contains(c.operation())) {
      p.add(Problem.error("operation", "Unknown operation '" + c.operation() + "'."));
    }
    return p;
  }

  static final Set<String> OPERATIONS =
      Set.of(
          "list",
          "get",
          "attachments",
          "send",
          "reply",
          "draft",
          "modify",
          "delete",
          "labels-list",
          "labels-create");

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = blank(c.operation()) ? "list" : c.operation();
    GoogleClient g = clients.client(host, c.service());
    Message out =
        switch (op) {
          case "list" -> list(g, c, in);
          case "get" -> get(g, c, in, host);
          case "attachments" -> attachments(g, c, in, host);
          case "send" -> send(g, c, in, false);
          case "draft" -> send(g, c, in, true);
          case "reply" -> reply(g, c, in);
          case "modify" -> modify(g, c, in);
          case "delete" -> delete(g, c, in);
          case "labels-list" -> Support.put(in, c.resultPath(), g.json(Req.get(API + "/labels")));
          case "labels-create" -> labelsCreate(g, c, in);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", out);
  }

  // ----------------------------------------------------------------- operations

  private Message list(GoogleClient g, Config c, Message in) throws NodeError {
    int limit = c.limit() == null ? 50 : Math.max(0, c.limit());
    Req req =
        Req.get(API + "/messages")
            .param("q", Support.text(c.query(), in))
            .param("maxResults", limit == 0 ? 500 : Math.min(limit, 500))
            .param("includeSpamTrash", Boolean.TRUE.equals(c.includeSpamTrash()) ? "true" : null);
    List<String> labels = Support.list(c.filterLabels(), in);
    if (!labels.isEmpty()) {
      req = req.params("labelIds", resolveLabels(g, labels));
    }
    ArrayNode found = g.pages(req, "messages", limit);
    ArrayNode messages = Support.arr();
    for (JsonNode ref : found) {
      messages.add(Boolean.TRUE.equals(c.fetchEach()) ? fetch(g, ref.get("id").asString()) : ref);
    }
    ObjectNode result = obj();
    result.set("messages", messages);
    result.put("count", messages.size());
    return Support.put(in, c.resultPath(), result);
  }

  private Message get(GoogleClient g, Config c, Message in, NodeHost<Config> host)
      throws NodeError {
    String id = Support.required(c.messageId(), in, "Message id");
    JsonNode raw = g.json(Req.get(API + "/messages/" + enc(id)).param("format", "full"));
    ObjectNode mail = GmailParse.parse(raw);
    Message out = in;
    if (Boolean.TRUE.equals(c.downloadAttachments())) {
      try (Downloads into = new Downloads(host.memory(), host.simulating())) {
        out = addAttachments(g, id, raw, listed(mail), out, List.of(), null, into);
      }
    }
    return Support.put(out, c.resultPath(), mail);
  }

  private Message attachments(GoogleClient g, Config c, Message in, NodeHost<Config> host)
      throws NodeError {
    String id = Support.required(c.messageId(), in, "Message id");
    JsonNode raw = g.json(Req.get(API + "/messages/" + enc(id)).param("format", "full"));
    ObjectNode mail = GmailParse.parse(raw);
    Message out;
    try (Downloads into = new Downloads(host.memory(), host.simulating())) {
      out =
          addAttachments(
              g, id, raw, listed(mail), in, Support.list(c.attachmentNames(), in), null, into);
    }
    return Support.put(out, c.resultPath(), mail);
  }

  /** The parsed mail's own list of its attachments. */
  static ArrayNode listed(JsonNode mail) {
    return (ArrayNode) mail.get("attachments");
  }

  /**
   * Adds the mail's attachments to the message, each read into working memory reserved for it
   * first ({@code into}; working memory bounds them all) and attached from there. Its entry in
   * {@code listed} gets the name it is attached under, so a flow can find it; {@code originalName}
   * then keeps the name it had, if it had one.
   * With {@code leftOut} given, an attachment that can never be fetched (too large,
   * gone, unreadable: {@code leaveOut} says why, or null if the failure may pass) is left out and
   * listed there as {name, reason}, and the rest still come; without it, any failure is thrown.
   */
  static Message addAttachments(
      GoogleClient g,
      String id,
      JsonNode raw,
      ArrayNode listed,
      Message out,
      List<String> only,
      tools.jackson.databind.node.ArrayNode leftOut,
      Downloads into)
      throws NodeError {
    for (JsonNode a : listed) {
      String own = a.path("filename").asString("");
      String name = own;
      if (name.isEmpty()) {
        name = "attachment-" + a.path("partId").asString("");
      }
      if (!only.isEmpty() && !only.contains(name)) {
        continue;
      }
      String type = a.path("mimeType").asString("");
      try {
        if (a.hasNonNull("attachmentId")) {
          // The answer's base64url text is decoded as it comes, into room reserved first.
          byte[] data =
              g.send(
                      Req.get(
                              API
                                  + "/messages/"
                                  + enc(id)
                                  + "/attachments/"
                                  + enc(a.get("attachmentId").asString()))
                          .allowBytes(Req.DOWNLOAD_MAX),
                      into.base64Reader("data", a.path("size").asLong(0), g.timeout()))
                  .body();
          name = uniqueName(out, name);
          out = into.attach(out, name, type, data);
        } else {
          byte[] data = GmailParse.inlineData(raw, a.path("partId").asString(""));
          if (data == null) {
            continue;
          }
          name = uniqueName(out, name);
          out = into.attachHeld(out, name, type, data, g.timeout());
        }
        if (!name.equals(own)) {
          ((ObjectNode) a).put("filename", name);
          if (!own.isEmpty()) {
            ((ObjectNode) a).put("originalName", own);
          }
        }
      } catch (NodeError | RuntimeException e) {
        String why = leftOut == null ? null : leaveOut(e);
        if (why == null) {
          throw e;
        }
        var o = leftOut.addObject();
        o.put("name", own.isEmpty() ? name : own);
        o.put("reason", why + " (" + Why.of(e) + ")");
        continue;
      }
    }
    return out;
  }

  /**
   * Why an attachment can never be fetched, or null if the failure may pass (Google out of reach,
   * throttling, sign-in trouble), when the mail must be tried again.
   */
  static String leaveOut(Throwable e) {
    if (e instanceof GoogleException g) {
      return switch (g.code()) {
        case 404, 410 -> "Gmail no longer has it";
        case 400 -> "Gmail refuses it";
        default -> null;
      };
    }
    String m = e.getMessage() == null ? "" : e.getMessage();
    if (e instanceof NodeError && m.startsWith("The answer is larger than")) {
      return "it is larger than Google's answer limit";
    }
    return e instanceof IllegalArgumentException ? "it cannot be read" : null;
  }

  private static String uniqueName(Message m, String name) {
    if (!m.attachments().containsKey(name)) {
      return name;
    }
    int dot = name.lastIndexOf('.');
    String stem = dot > 0 ? name.substring(0, dot) : name;
    String ext = dot > 0 ? name.substring(dot) : "";
    for (int i = 2; ; i++) {
      String n = stem + " (" + i + ")" + ext;
      if (!m.attachments().containsKey(n)) {
        return n;
      }
    }
  }

  private Message send(GoogleClient g, Config c, Message in, boolean draft) throws NodeError {
    String to = Support.text(c.to(), in);
    String cc = Support.text(c.cc(), in);
    String bcc = Support.text(c.bcc(), in);
    if (to.isEmpty() && cc.isEmpty() && bcc.isEmpty()) {
      throw new NodeError("'To' is empty: there is nobody to send to");
    }
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("To", to);
    headers.put("Cc", cc);
    headers.put("Bcc", bcc);
    headers.put("Subject", Support.text(c.subject(), in));
    String raw = mail(c, in, headers);
    ObjectNode body = obj();
    JsonNode result;
    if (draft) {
      body.putObject("message")
          .put("raw", Support.b64url(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      result = g.json(Req.of("POST", API + "/drafts").json(body));
    } else {
      body.put("raw", Support.b64url(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      result = g.json(Req.of("POST", API + "/messages/send").json(body));
    }
    return Support.put(in, c.resultPath(), result);
  }

  private Message reply(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.messageId(), in, "Message id");
    JsonNode original =
        g.json(
            Req.get(API + "/messages/" + enc(id))
                .param("format", "metadata")
                .param("metadataHeaders", "Message-ID")
                .param("metadataHeaders", "References")
                .param("metadataHeaders", "Subject")
                .param("metadataHeaders", "From")
                .param("metadataHeaders", "Reply-To")
                .param("metadataHeaders", "To")
                .param("metadataHeaders", "Cc"));
    Map<String, String> h = new LinkedHashMap<>();
    for (JsonNode x : original.path("payload").path("headers")) {
      h.putIfAbsent(x.path("name").asString("").toLowerCase(), x.path("value").asString(""));
    }
    String to = Support.text(c.to(), in);
    String cc = Support.text(c.cc(), in);
    if (to.isEmpty()) {
      to =
          !h.getOrDefault("reply-to", "").isBlank()
              ? h.get("reply-to")
              : h.getOrDefault("from", "");
      if (Boolean.TRUE.equals(c.replyAll())) {
        String me =
            Mime.address(g.json(Req.get(API + "/profile")).path("emailAddress").asString(""));
        List<String> others = new ArrayList<>();
        for (String field : List.of("to", "cc")) {
          for (String a : Mime.splitAddresses(h.getOrDefault(field, ""))) {
            if (!Mime.address(a).equals(me) && !to.toLowerCase().contains(Mime.address(a))) {
              others.add(a);
            }
          }
        }
        if (!others.isEmpty()) {
          cc = cc.isEmpty() ? String.join(", ", others) : cc + ", " + String.join(", ", others);
        }
      }
    }
    if (to.isBlank()) {
      throw new NodeError("The message has no sender to answer: set 'To'");
    }
    String subject = Support.text(c.subject(), in);
    if (subject.isEmpty()) {
      String s = h.getOrDefault("subject", "");
      subject = s.regionMatches(true, 0, "Re:", 0, 3) ? s : "Re: " + s;
    }
    String msgId = h.getOrDefault("message-id", "");
    String refs = h.getOrDefault("references", "");
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("To", to);
    headers.put("Cc", cc);
    headers.put("Bcc", Support.text(c.bcc(), in));
    headers.put("Subject", subject);
    headers.put("In-Reply-To", msgId);
    headers.put("References", (refs + " " + msgId).strip());
    String raw = mail(c, in, headers);
    ObjectNode body = obj();
    body.put("raw", Support.b64url(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    body.put("threadId", original.path("threadId").asString(""));
    return Support.put(
        in, c.resultPath(), g.json(Req.of("POST", API + "/messages/send").json(body)));
  }

  private String mail(Config c, Message in, Map<String, String> headers) throws NodeError {
    boolean html = "html".equals(c.bodyType());
    List<Mime.Attached> files = new ArrayList<>();
    List<String> names = Support.list(c.attach(), in);
    if (!names.isEmpty()) {
      if (names.contains("*")) {
        for (var e : in.attachments().entrySet()) {
          files.add(attached(e.getKey(), e.getValue()));
        }
      } else {
        for (String n : names) {
          Attachment a = in.attachments().get(n);
          if (a == null) {
            throw new NodeError("The message has no attachment named '" + n + "'");
          }
          files.add(attached(n, a));
        }
      }
    }
    return Mime.build(headers, Support.raw(c.body(), in), html, files);
  }

  private static Mime.Attached attached(String name, Attachment a) {
    return new Mime.Attached(name, a.contentType(), a.copyBytes());
  }

  private Message modify(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.messageId(), in, "Message id");
    List<String> add = Support.list(c.addLabels(), in);
    List<String> remove = Support.list(c.removeLabels(), in);
    if (add.isEmpty() && remove.isEmpty()) {
      throw new NodeError("Nothing to change: set 'Add labels' or 'Remove labels'");
    }
    ObjectNode body = obj();
    body.set("addLabelIds", Support.arr(resolveLabels(g, add)));
    body.set("removeLabelIds", Support.arr(resolveLabels(g, remove)));
    return Support.put(
        in,
        c.resultPath(),
        g.json(Req.of("POST", API + "/messages/" + enc(id) + "/modify").json(body)));
  }

  private Message delete(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.messageId(), in, "Message id");
    g.send(Req.of("DELETE", API + "/messages/" + enc(id)));
    ObjectNode r = obj();
    r.put("id", id);
    r.put("deleted", true);
    return Support.put(in, c.resultPath(), r);
  }

  private Message labelsCreate(GoogleClient g, Config c, Message in) throws NodeError {
    ObjectNode body = obj();
    body.put("name", Support.required(c.labelName(), in, "Label name"));
    body.put("labelListVisibility", "labelShow");
    body.put("messageListVisibility", "show");
    return Support.put(in, c.resultPath(), g.json(Req.of("POST", API + "/labels").json(body)));
  }

  // -------------------------------------------------------------------- helpers

  static JsonNode fetch(GoogleClient g, String id) throws NodeError {
    return GmailParse.parse(g.json(Req.get(API + "/messages/" + enc(id)).param("format", "full")));
  }

  private static final java.util.regex.Pattern SYSTEM =
      java.util.regex.Pattern.compile("[A-Z_]+|CATEGORY_[A-Z]+");

  /** Turns label names into ids. System labels (INBOX, UNREAD ...) and ids are kept as they are. */
  static List<String> resolveLabels(GoogleClient g, List<String> labels) throws NodeError {
    List<String> out = new ArrayList<>();
    JsonNode all = null;
    for (String l : labels) {
      if (SYSTEM.matcher(l).matches() || l.startsWith("Label_")) {
        out.add(l);
        continue;
      }
      if (all == null) {
        all = g.json(Req.get(API + "/labels")).path("labels");
      }
      String found = null;
      for (JsonNode x : all) {
        if (l.equals(x.path("id").asString(""))
            || l.equalsIgnoreCase(x.path("name").asString(""))) {
          found = x.get("id").asString();
          break;
        }
      }
      if (found == null) {
        throw new BadSetting("There is no label '" + l + "'");
      }
      out.add(found);
    }
    return out;
  }
}
