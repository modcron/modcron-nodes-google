// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.obj;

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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-contacts",
    name = "Google Contacts",
    category = "google",
    icon = "address-book",
    simulateSafe = false,
    description =
        "Reads and changes the contacts of a Google account (the People API) with a Google"
            + " account service. Pick an operation: list (all contacts, in pages), search"
            + " (by name, e-mail, phone or organisation), get, create, update (only the fields"
            + " you fill in are changed; a list field such as e-mail addresses is replaced as a"
            + " whole), delete. The result is written to the result path: list and search give"
            + " {contacts, count}; get, create and update give Google's person (resourceName such"
            + " as people/c123, names, emailAddresses, phoneNumbers, organizations ...); delete"
            + " gives {resourceName, deleted}. The contact is named by its resourceName, which"
            + " comes from a path, such as {{payload.resourceName}}, so nodes chain. Throttling"
            + " (429, or 403 rateLimitExceeded) is tried again after 1, 2, 4 ... seconds (at most"
            + " 30). These go to the error output with the message unchanged and an error"
            + " record made of Google's code, status and message (for example 'Google error 404"
            + " NOT_FOUND: Requested entity was not found.'): any answer Google refuses; a"
            + " network failure or the time limit; a missing required field; an update with"
            + " nothing to change. The call really happens, even in a preview, so this node is not"
            + " safe to simulate.")
public class Contacts implements ProcessNode<Contacts.Config> {
  static final String API = "https://people.googleapis.com/v1";
  static final String DEFAULT_FIELDS =
      "names,emailAddresses,phoneNumbers,organizations,addresses,biographies,birthdays";
  static final Set<String> OPERATIONS =
      Set.of("list", "search", "get", "create", "update", "delete");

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
              options = {"list", "search", "get", "create", "update", "delete"},
              defaultValue = "\"list\"",
              help = "What to do.")
          String operation,
      @Field(
              templates = true,
              label = "Search text",
              kind = FieldKind.TEXT,
              showWhen = "operation=search",
              help =
                  "Part of a name, e-mail address, phone number or organisation."
                      + Support.TEMPLATE)
          String query,
      @Field(
              label = "Most contacts",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list",
              help = "How many contacts at most; more pages are fetched as needed. 0 for all.")
          Integer limit,
      @Field(
              templates = true,
              label = "Contact",
              kind = FieldKind.TEXT,
              showWhen = "operation=get|update|delete",
              defaultValue = "\"{{payload.resourceName}}\"",
              help =
                  "The contact's resourceName, such as people/c123. Used by get, update and"
                      + " delete."
                      + Support.TEMPLATE)
          String resourceName,
      @Field(
              templates = true,
              label = "Given name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String givenName,
      @Field(
              templates = true,
              label = "Family name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String familyName,
      @Field(
              templates = true,
              label = "E-mail addresses",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Separated by commas. Used by create and update." + Support.TEMPLATE)
          String emails,
      @Field(
              templates = true,
              label = "Phone numbers",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Separated by commas. Used by create and update." + Support.TEMPLATE)
          String phones,
      @Field(
              templates = true,
              label = "Organisation",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String organization,
      @Field(
              templates = true,
              label = "Job title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String jobTitle,
      @Field(
              templates = true,
              label = "Notes",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String notes,
      @Field(
              label = "Fields to read",
              kind = FieldKind.TEXT,
              help =
                  "Google's personFields, separated by commas. Empty: names, emailAddresses,"
                      + " phoneNumbers, organizations, addresses, biographies, birthdays.")
          String personFields,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private final ClientSource clients;

  public Contacts() {
    this(Accounts.SERVER);
  }

  Contacts(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (blank(c.service())) {
      p.add(Problem.error("service", "Choose a Google account service."));
    }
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
    JsonNode result =
        switch (op) {
          case "list" -> list(g, c, in);
          case "search" -> search(g, c, in);
          case "get" -> g.json(Req.get(API + "/" + name(c, in)).param("personFields", fields(c)));
          case "create" -> create(g, c, in);
          case "update" -> update(g, c, in);
          case "delete" -> delete(g, c, in);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", Support.put(in, c.resultPath(), result));
  }

  private static String fields(Config c) {
    return blank(c.personFields()) ? DEFAULT_FIELDS : c.personFields().replaceAll("\\s+", "");
  }

  /** The resource name, checked to be people/<id> so it cannot reach another path. */
  private static String name(Config c, Message in) throws NodeError {
    String n = Support.required(c.resourceName(), in, "Contact");
    if (!n.matches("people/[A-Za-z0-9_\\-]+")) {
      throw new NodeError("'" + n + "' is not a contact resourceName (people/c123)");
    }
    return n;
  }

  private JsonNode list(GoogleClient g, Config c, Message in) throws NodeError {
    int limit = c.limit() == null ? 100 : Math.max(0, c.limit());
    Req req =
        Req.get(API + "/people/me/connections")
            .param("personFields", fields(c))
            .param("pageSize", limit == 0 ? 1000 : Math.min(limit, 1000))
            .param("sortOrder", "LAST_NAME_ASCENDING");
    ArrayNode people = g.pages(req, "connections", limit);
    ObjectNode r = obj();
    r.set("contacts", people);
    r.put("count", people.size());
    return r;
  }

  private JsonNode search(GoogleClient g, Config c, Message in) throws NodeError {
    String q = Support.required(c.query(), in, "Search text");
    JsonNode a =
        g.json(
            Req.get(API + "/people:searchContacts")
                .param("query", q)
                .param("readMask", fields(c))
                .param("pageSize", 30));
    ArrayNode people = Support.arr();
    for (JsonNode hit : a.path("results")) {
      people.add(hit.path("person"));
    }
    ObjectNode r = obj();
    r.set("contacts", people);
    r.put("count", people.size());
    return r;
  }

  /** The person fields the filled-in config sets, as a person body; also tells which to update. */
  private ObjectNode body(Config c, Message in, Set<String> updated) throws NodeError {
    ObjectNode b = obj();
    String given = Support.text(c.givenName(), in);
    String family = Support.text(c.familyName(), in);
    if (!given.isEmpty() || !family.isEmpty()) {
      ObjectNode n = b.putArray("names").addObject();
      if (!given.isEmpty()) n.put("givenName", given);
      if (!family.isEmpty()) n.put("familyName", family);
      updated.add("names");
    }
    List<String> emails = Support.list(c.emails(), in);
    if (!emails.isEmpty()) {
      ArrayNode a = b.putArray("emailAddresses");
      emails.forEach(e -> a.addObject().put("value", e));
      updated.add("emailAddresses");
    }
    List<String> phones = Support.list(c.phones(), in);
    if (!phones.isEmpty()) {
      ArrayNode a = b.putArray("phoneNumbers");
      phones.forEach(e -> a.addObject().put("value", e));
      updated.add("phoneNumbers");
    }
    String org = Support.text(c.organization(), in);
    String title = Support.text(c.jobTitle(), in);
    if (!org.isEmpty() || !title.isEmpty()) {
      ObjectNode o = b.putArray("organizations").addObject();
      if (!org.isEmpty()) o.put("name", org);
      if (!title.isEmpty()) o.put("title", title);
      updated.add("organizations");
    }
    String notes = Support.raw(c.notes(), in);
    if (!notes.isBlank()) {
      b.putArray("biographies").addObject().put("value", notes).put("contentType", "TEXT_PLAIN");
      updated.add("biographies");
    }
    return b;
  }

  private JsonNode create(GoogleClient g, Config c, Message in) throws NodeError {
    Set<String> updated = new LinkedHashSet<>();
    ObjectNode b = body(c, in, updated);
    if (b.isEmpty()) {
      throw new NodeError("There is nothing to create: fill in at least a name, e-mail or phone");
    }
    return g.json(
        Req.of("POST", API + "/people:createContact").param("personFields", fields(c)).json(b));
  }

  private JsonNode update(GoogleClient g, Config c, Message in) throws NodeError {
    String name = name(c, in);
    Set<String> updated = new LinkedHashSet<>();
    ObjectNode b = body(c, in, updated);
    if (b.isEmpty()) {
      throw new NodeError("Nothing to change: fill in at least one contact field");
    }
    // Google wants the etag of the version being changed, so that two edits cannot overwrite each
    // other.
    JsonNode current = g.json(Req.get(API + "/" + name).param("personFields", "metadata"));
    b.put("etag", current.path("etag").asString(""));
    return g.json(
        Req.of("PATCH", API + "/" + name + ":updateContact")
            .param("updatePersonFields", String.join(",", updated))
            .param("personFields", fields(c))
            .json(b));
  }

  private JsonNode delete(GoogleClient g, Config c, Message in) throws NodeError {
    String name = name(c, in);
    g.send(Req.of("DELETE", API + "/" + name + ":deleteContact"));
    ObjectNode r = obj();
    r.put("resourceName", name);
    r.put("deleted", true);
    return r;
  }
}
