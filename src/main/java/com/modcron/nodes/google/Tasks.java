// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.enc;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-tasks",
    name = "Google Tasks",
    category = "google",
    icon = "checklist",
    simulateSafe = false,
    description =
        "Reads and changes the to-do lists of a Google account (Google Tasks) with a Google"
            + " account service. Pick an operation: lists (the task lists), create-list,"
            + " list (the tasks of one list), get, create, update (only the fields you fill in"
            + " are changed), complete (marks a task done), delete and clear (removes the"
            + " completed tasks of a list from view). The result is written to the result path:"
            + " lists gives {lists, count}; list gives {tasks, count}; the others give Google's"
            + " task or list (id, title, notes, status, due, completed, parent ...); delete gives"
            + " {id, deleted}; clear gives {listId, cleared}. A task list is named by its id"
            + " ('@default' is the account's first list) and a task by its id; both come from"
            + " paths, such as {{payload.id}}, so nodes chain. A due date is a date or date-time"
            + " ('2026-12-24', 'today', 'tomorrow'); Google Tasks keeps only the day. Throttling"
            + " (429, or 403 rateLimitExceeded) is tried again after 1, 2, 4 ... seconds (at most"
            + " 30). These go to the error output with the message unchanged and an error"
            + " record made of Google's code, status and message (for example 'Google error 404"
            + " NOT_FOUND: Not Found'): any answer Google refuses; a network failure or the time"
            + " limit; a missing required field; a due date that cannot be read; an update with"
            + " nothing to change. The call really happens, even in a preview, so this node is"
            + " not safe to simulate.")
public class Tasks implements ProcessNode<Tasks.Config> {
  static final String API = "https://tasks.googleapis.com/tasks/v1";
  static final Set<String> OPERATIONS =
      Set.of(
          "lists", "create-list", "list", "get", "create", "update", "complete", "delete", "clear");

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
                "lists",
                "create-list",
                "list",
                "get",
                "create",
                "update",
                "complete",
                "delete",
                "clear"
              },
              defaultValue = "\"list\"",
              help = "What to do.")
          String operation,
      @Field(
              templates = true,
              label = "Task list",
              kind = FieldKind.TEXT,
              showWhen = "operation!=lists|create-list",
              defaultValue = "\"@default\"",
              help = "The id of the task list, or @default for the first one." + Support.TEMPLATE)
          String listId,
      @Field(
              templates = true,
              label = "Task id",
              kind = FieldKind.TEXT,
              showWhen = "operation=get|update|complete|delete",
              defaultValue = "\"{{payload.id}}\"",
              help =
                  "The id of the task. Used by get, update, complete and delete."
                      + Support.TEMPLATE)
          String taskId,
      @Field(
              templates = true,
              label = "Title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|create-list|update",
              help =
                  "The task's title (or the new list's title). Used by create, create-list and"
                      + " update."
                      + Support.TEMPLATE)
          String title,
      @Field(
              templates = true,
              label = "Notes",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String notes,
      @Field(
              templates = true,
              label = "Due",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help =
                  "A date such as 2026-12-24, today, tomorrow, or a date-time. Used by create and"
                      + " update."
                      + Support.TEMPLATE)
          String due,
      @Field(
              templates = true,
              label = "Parent task",
              kind = FieldKind.TEXT,
              showWhen = "operation=create",
              help =
                  "Make the new task a subtask of this task id. Empty for a top-level task."
                      + Support.TEMPLATE)
          String parent,
      @Field(
              label = "Show completed",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=list",
              help = "Also list tasks that are done.")
          Boolean showCompleted,
      @Field(
              label = "Most tasks",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list",
              help = "How many tasks at most; more pages are fetched as needed. 0 for all.")
          Integer limit,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private final ClientSource clients;

  public Tasks() {
    this(Accounts.SERVER);
  }

  Tasks(ClientSource clients) {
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
    String listName =
        blank(Support.text(c.listId(), in)) ? "@default" : Support.text(c.listId(), in);
    String list = API + "/lists/" + enc(listName);
    JsonNode result =
        switch (op) {
          case "lists" -> {
            ArrayNode all =
                g.pages(Req.get(API + "/users/@me/lists").param("maxResults", 100), "items", 0);
            ObjectNode r = obj();
            r.set("lists", all);
            r.put("count", all.size());
            yield r;
          }
          case "create-list" -> {
            ObjectNode b = obj();
            b.put("title", Support.required(c.title(), in, "Title"));
            yield g.json(Req.of("POST", API + "/users/@me/lists").json(b));
          }
          case "list" -> {
            int limit = c.limit() == null ? 100 : Math.max(0, c.limit());
            boolean done = Boolean.TRUE.equals(c.showCompleted());
            Req req =
                Req.get(list + "/tasks")
                    .param("maxResults", limit == 0 ? 100 : Math.min(limit, 100))
                    .param("showCompleted", done ? "true" : "false")
                    .param("showHidden", done ? "true" : null);
            ArrayNode all = g.pages(req, "items", limit);
            ObjectNode r = obj();
            r.set("tasks", all);
            r.put("count", all.size());
            yield r;
          }
          case "get" -> g.json(Req.get(task(list, c, in)));
          case "create" ->
              g.json(
                  Req.of("POST", list + "/tasks")
                      .param("parent", Support.text(c.parent(), in))
                      .json(body(c, in, true, host.now())));
          case "update" -> {
            ObjectNode b = body(c, in, false, host.now());
            if (b.isEmpty()) {
              throw new NodeError("Nothing to change: fill in at least one task field");
            }
            yield g.json(Req.of("PATCH", task(list, c, in)).json(b));
          }
          case "complete" -> {
            ObjectNode b = obj();
            b.put("status", "completed");
            yield g.json(Req.of("PATCH", task(list, c, in)).json(b));
          }
          case "delete" -> {
            String url = task(list, c, in);
            g.send(Req.of("DELETE", url));
            ObjectNode r = obj();
            r.put("id", Support.text(c.taskId(), in));
            r.put("deleted", true);
            yield r;
          }
          case "clear" -> {
            g.send(Req.of("POST", list + "/clear"));
            ObjectNode r = obj();
            r.put("listId", listName);
            r.put("cleared", true);
            yield r;
          }
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", Support.put(in, c.resultPath(), result));
  }

  private String task(String list, Config c, Message in) throws NodeError {
    return list + "/tasks/" + enc(Support.required(c.taskId(), in, "Task id"));
  }

  private ObjectNode body(Config c, Message in, boolean creating, Instant now) throws NodeError {
    ObjectNode b = obj();
    String title = Support.text(c.title(), in);
    if (creating && title.isEmpty()) {
      throw new NodeError("'Title' is empty");
    }
    if (!title.isEmpty()) {
      b.put("title", title);
    }
    String notes = Support.raw(c.notes(), in);
    if (!notes.isBlank()) {
      b.put("notes", notes);
    }
    String due = Support.text(c.due(), in);
    if (!due.isEmpty()) {
      TimeSpec.Value v = TimeSpec.parse(due, now, ZoneOffset.UTC, "Due");
      String day = v.instant(ZoneOffset.UTC).toString().substring(0, 10);
      b.put("due", day + "T00:00:00.000Z");
    }
    return b;
  }
}
