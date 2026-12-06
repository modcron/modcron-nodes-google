// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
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
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-api-request",
    name = "Google API Request",
    category = "google",
    icon = "api",
    simulateSafe = false,
    description =
        "Calls any Google REST API with a Google account service: the escape hatch for what the"
            + " other Google nodes do not cover. The address must be https and under"
            + " googleapis.com (for example https://www.googleapis.com/drive/v3/files). The call"
            + " is signed with the service's token; an Authorization or Host header you set is"
            + " refused. The query and header values and the address may use {{path}}; in the"
            + " address, {{path}} values are encoded (an id with / stays one piece), a"
            + " {{path}} in the host is refused, and {{{path}}} inserts a value as it is (for"
            + " a path or a whole address from the message). The body is"
            + " none, JSON (a fixed JSON value whose text values may use {{path}}, or the value at"
            + " 'Body path'), or one of the message's attachments sent as it is. An answer that is"
            + " JSON is written to the result path; any other answer (a file download, for"
            + " example) is put into an attachment named 'response' and the result path gets"
            + " {contentType, size}. With 'Follow paging' the node repeats the call with the"
            + " pageToken Google gives (nextPageToken) and joins the list in each page into one,"
            + " up to 'Most pages'; the result is the first page with the joined list and"
            + " 'pages' added, and no nextPageToken. Throttling (429, or 403 rateLimitExceeded)"
            + " is tried again after 1, 2, 4 ... seconds (at most 30); a 5xx on a GET, PUT or"
            + " DELETE is tried again too, but never on a POST or PATCH, which may have been"
            + " carried out: their error then says it may or may not have been carried out, as"
            + " after a time-out or a lost connection (which no call repeats). These go to the"
            + " error output with"
            + " the message unchanged and an error record made of Google's code, status and"
            + " message (for example 'Google error 403 PERMISSION_DENIED: ...'): any answer"
            + " outside 200 to 299 after the retries; an address that is not https under"
            + " googleapis.com; a network failure or the time limit; an attachment that is not"
            + " on the message; an answer that should be JSON but is not. The call really happens,"
            + " and a POST, PUT, PATCH or DELETE may change data, even in a preview, so this node"
            + " is not safe to simulate.")
public class GoogleApiRequest implements ProcessNode<GoogleApiRequest.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Method",
              kind = FieldKind.SELECT,
              options = {"GET", "POST", "PUT", "PATCH", "DELETE"},
              defaultValue = "\"GET\"",
              help = "The HTTP method.")
          String method,
      @Field(
              templates = true,
              label = "Address",
              kind = FieldKind.TEXT,
              required = true,
              help =
                  "The full address, https under googleapis.com, for example"
                      + " https://gmail.googleapis.com/gmail/v1/users/me/messages/{{payload.id}}."
                      + " Values of {{path}} are encoded, so an id with / or + stays one piece; a"
                      + " path from the message needs {{{payload.path}}}, and a {{path}} in the"
                      + " host is refused (write {{{path}}}). A field that is only a placeholder"
                      + " takes a whole address as it is. It must still be https under"
                      + " googleapis.com.")
          String url,
      @Field(
              templates = true,
              label = "Query",
              kind = FieldKind.KEY_VALUE,
              help =
                  "Query parameters. An empty value leaves the parameter out." + Support.TEMPLATE)
          Map<String, String> query,
      @Field(
              templates = true,
              label = "Headers",
              kind = FieldKind.KEY_VALUE,
              help = "Extra headers. Not Authorization or Host." + Support.TEMPLATE)
          Map<String, String> headers,
      @Field(
              label = "Body",
              kind = FieldKind.SELECT,
              options = {"none", "json", "attachment"},
              defaultValue = "\"none\"",
              showWhen = "method=POST|PUT|PATCH",
              help = "What to send as the body (POST, PUT and PATCH only).")
          String bodyType,
      @Field(
              templates = true,
              label = "JSON body",
              kind = FieldKind.JSON,
              showWhen = "bodyType=json",
              help =
                  "The JSON to send. Text values may use {{path}}. Ignored when 'Body path' is"
                      + " set.")
          JsonNode body,
      @Field(
              label = "Body path",
              kind = FieldKind.PATH,
              showWhen = "bodyType=json",
              help = "Optional. Send the value at this path as the JSON body instead.")
          String bodyPath,
      @Field(
              templates = true,
              label = "Attachment",
              kind = FieldKind.TEXT,
              showWhen = "bodyType=attachment",
              help = "The name of the message's attachment to send." + Support.TEMPLATE)
          String attachment,
      @Field(
              label = "Content type",
              kind = FieldKind.TEXT,
              showWhen = "bodyType=attachment",
              help = "Empty: the attachment's own content type.")
          String contentType,
      @Field(
              label = "Follow paging",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Fetch the next pages while Google gives a nextPageToken, and join them.")
          Boolean followPaging,
      @Field(
              label = "List in the answer",
              kind = FieldKind.TEXT,
              showWhen = "followPaging=true",
              help =
                  "The name of the list to join across pages, such as items, files or messages."
                      + " Empty: the first list in the first page.")
          String listField,
      @Field(
              label = "Most pages",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "followPaging=true",
              help = "Stop after this many pages.")
          Integer maxPages,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

  private final ClientSource clients;

  public GoogleApiRequest() {
    this(Accounts.SERVER);
  }

  GoogleApiRequest(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new java.util.ArrayList<>();
    if (blank(c.service())) {
      p.add(Problem.error("service", "Choose a Google account service."));
    }
    if (blank(c.url())) {
      p.add(Problem.error("url", "Enter an address."));
    } else if (!c.url().contains("{{")) {
      try {
        checkUrl(c.url());
      } catch (NodeError e) {
        p.add(Problem.error("url", e.getMessage()));
      }
    } else {
      Path.checkUrlTemplate(c.url()).forEach(t -> p.add(Problem.error("url", t)));
    }
    if (c.method() != null && !METHODS.contains(c.method())) {
      p.add(Problem.error("method", "Choose GET, POST, PUT, PATCH or DELETE."));
    }
    return p;
  }

  /**
   * Only https addresses under googleapis.com: the service's token is never sent elsewhere. The
   * same check as every signed call ({@link GoogleClient#checkAddress}).
   */
  static URI checkUrl(String url) throws NodeError {
    return GoogleClient.checkAddress(url);
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String method = blank(c.method()) ? "GET" : c.method().toUpperCase();
    if (!METHODS.contains(method)) {
      throw new NodeError("Unknown method '" + method + "'");
    }
    String url;
    try {
      url = Path.renderUrl(c.url() == null ? "" : c.url(), in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad address: " + e.getMessage(), e);
    }
    if (url.isEmpty()) {
      throw new NodeError("There is no Address");
    }
    checkUrl(url);
    GoogleClient g = clients.client(host, c.service());

    Req req = Req.of(method, url).allowBytes(Req.DOWNLOAD_MAX);
    if (c.query() != null) {
      for (var e : c.query().entrySet()) {
        req = req.param(e.getKey(), Support.text(e.getValue(), in));
      }
    }
    if (c.headers() != null) {
      for (var e : c.headers().entrySet()) {
        String name = e.getKey().strip();
        if (name.equalsIgnoreCase("authorization") || name.equalsIgnoreCase("host")) {
          throw new NodeError("The header " + name + " is set by the service and cannot be given");
        }
        req = req.header(name, Mime.clean(Support.text(e.getValue(), in)));
      }
    }
    String bodyType = blank(c.bodyType()) ? "none" : c.bodyType();
    if (method.equals("GET") || method.equals("DELETE")) {
      bodyType = "none"; // the form hides the body for these; a saved one is not sent
    }
    switch (bodyType) {
      case "none" -> {}
      case "json" -> req = req.json(jsonBody(c, in));
      case "attachment" -> {
        String name = Support.required(c.attachment(), in, "Attachment");
        Attachment a = in.attachments().get(name);
        if (a == null) {
          throw new NodeError("The message has no attachment named '" + name + "'");
        }
        String type = blank(c.contentType()) ? a.contentType() : c.contentType().strip();
        req = req.bytes(blank(type) ? "application/octet-stream" : type, a.copyBytes());
      }
      default -> throw new NodeError("Unknown body type '" + bodyType + "'");
    }

    Reply first = g.send(req);
    Message out;
    if (!isJson(first)) {
      ObjectNode meta = obj();
      meta.put("contentType", String.valueOf(first.contentType()));
      meta.put("size", first.body().length);
      out =
          Support.put(in, c.resultPath(), meta)
              .withAttachment(
                  "response",
                  first.contentType() == null ? "application/octet-stream" : first.contentType(),
                  first.body());
      return Outputs.to("out", out);
    }
    JsonNode result = parse(first);
    if (Boolean.TRUE.equals(c.followPaging())) {
      result = follow(g, req, result, c);
    }
    return Outputs.to("out", Support.put(in, c.resultPath(), result));
  }

  private static boolean isJson(Reply r) {
    String t = r.contentType();
    return r.body().length == 0 || (t != null && t.toLowerCase().contains("json"));
  }

  private static JsonNode parse(Reply r) throws NodeError {
    try {
      return r.json();
    } catch (RuntimeException e) {
      throw GoogleClient.notJson(r, e);
    }
  }

  private JsonNode follow(GoogleClient g, Req req, JsonNode firstPage, Config c) throws NodeError {
    if (!firstPage.isObject()) {
      return firstPage;
    }
    int max = c.maxPages() == null ? 100 : Math.max(1, c.maxPages());
    String field = blank(c.listField()) ? null : c.listField().strip();
    if (field == null) {
      for (var e : firstPage.properties()) {
        if (e.getValue().isArray()) {
          field = e.getKey();
          break;
        }
      }
    }
    ObjectNode result = ((ObjectNode) firstPage).deepCopy();
    ArrayNode all = field == null ? null : Support.arr();
    JsonNode page = firstPage;
    int pages = 1;
    while (true) {
      if (all != null && page.path(field).isArray()) {
        all.addAll((ArrayNode) page.get(field));
      }
      String next = page.path("nextPageToken").asString(null);
      if (blank(next) || pages >= max) {
        break;
      }
      page = g.json(req.withParam("pageToken", next));
      pages++;
    }
    if (all != null) {
      result.set(field, all);
    }
    result.remove("nextPageToken");
    result.put("pages", pages);
    return result;
  }

  private JsonNode jsonBody(Config c, Message in) throws NodeError {
    if (!blank(c.bodyPath())) {
      JsonNode v;
      try {
        v = in.valueAt(c.bodyPath().strip());
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad body path: " + e.getMessage(), e);
      }
      if (v == null) {
        throw new NodeError("There is no value at " + c.bodyPath());
      }
      return v;
    }
    if (c.body() == null) {
      throw new NodeError("There is no JSON body: set 'JSON body' or 'Body path'");
    }
    return render(c.body(), in);
  }

  private static JsonNode render(JsonNode n, Message in) throws NodeError {
    if (n.isString()) {
      return Support.JSON.getNodeFactory().stringNode(Support.raw(n.asString(), in));
    }
    if (n.isObject()) {
      ObjectNode o = obj();
      for (var e : n.properties()) {
        o.set(e.getKey(), render(e.getValue(), in));
      }
      return o;
    }
    if (n.isArray()) {
      ArrayNode a = Support.arr();
      for (JsonNode x : n) {
        a.add(render(x, in));
      }
      return a;
    }
    return n;
  }
}
