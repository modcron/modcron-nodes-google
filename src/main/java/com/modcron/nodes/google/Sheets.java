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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-sheets",
    name = "Google Sheets",
    category = "google",
    icon = "table",
    simulateSafe = false,
    description =
        "Reads and writes cells of a Google Sheets spreadsheet with a Google account service."
            + " Pick an operation: read (a range such as 'Sheet1!A1:D10', or a whole tab such as"
            + " 'Sheet1'), write (puts rows into a range, replacing what is there), append (adds"
            + " rows after the last row of a table), clear (empties a range) and tabs (lists the"
            + " tabs of the spreadsheet). The result is written to the result path: read gives"
            + " {range, values} (a list of rows) and, with 'First row is the header', also rows"
            + " (a list of objects); write and append give the range and number of cells and rows"
            + " Google changed; tabs gives {tabs: [{sheetId, title, index, rowCount,"
            + " columnCount}]}. For write and append the rows come from 'Rows path': a list of"
            + " rows, a single row (a list of values) or, with 'Match columns by header', an"
            + " object or a list of objects whose names are the header row's cells. The"
            + " spreadsheet id (the long text in its address) and the range may use {{path}}."
            + " Values are written as if typed, but text that starts with =, +, - or @ stays text"
            + " (a value from a message must not become a formula that fetches or sends data),"
            + " unless Input is user-entered-formulas."
            + " Throttling (429, or 403 rateLimitExceeded: Sheets allows about 60 writes a"
            + " minute per user) is tried again after 1, 2, 4 ... seconds (at most 30). These go"
            + " to the error output with the message unchanged and an error record made of"
            + " Google's code, status and message (for example 'Google error 400"
            + " INVALID_ARGUMENT: Unable to parse range: Foo!A1'): any answer Google refuses; a"
            + " network failure or the time limit; a missing required field; rows that are not"
            + " a list; a header name with no column. The call really happens, even in a"
            + " preview, so this node is not safe to simulate.")
public class Sheets implements ProcessNode<Sheets.Config> {
  static final String API = "https://sheets.googleapis.com/v4/spreadsheets";
  static final Set<String> OPERATIONS = Set.of("read", "write", "append", "clear", "tabs");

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
              options = {"read", "write", "append", "clear", "tabs"},
              defaultValue = "\"read\"",
              help = "What to do.")
          String operation,
      @Field(
              templates = true,
              label = "Spreadsheet id",
              kind = FieldKind.TEXT,
              required = true,
              help =
                  "The id from the spreadsheet's address: docs.google.com/spreadsheets/d/<id>/edit."
                      + Support.TEMPLATE)
          String spreadsheetId,
      @Field(
              templates = true,
              label = "Range",
              kind = FieldKind.TEXT,
              showWhen = "operation!=tabs",
              help =
                  "A1 notation with the tab name: 'Sheet1!A1:D10', 'Sheet1!A:D', or just 'Sheet1'."
                      + " Not used by tabs. For append: the tab or a range in the table."
                      + Support.TEMPLATE)
          String range,
      @Field(
              label = "Values are",
              kind = FieldKind.SELECT,
              options = {"formatted", "unformatted", "formulas"},
              defaultValue = "\"formatted\"",
              showWhen = "operation=read",
              help =
                  "formatted: as shown in the sheet ('1,234.50'). unformatted: the raw values"
                      + " (1234.5). formulas: the formulas themselves.")
          String render,
      @Field(
              label = "First row is the header",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=read",
              help = "Also give 'rows': a list of objects named by the first row.")
          Boolean headerRow,
      @Field(
              label = "Rows path",
              kind = FieldKind.PATH,
              showWhen = "operation=write|append",
              defaultValue = "\"payload.rows\"",
              help =
                  "Where the rows to write are: a list of rows (each a list of values), one row,"
                      + " or objects. Used by write and append.")
          String rowsPath,
      @Field(
              label = "Match columns by header",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=append",
              help =
                  "The rows are objects: put each value in the column whose header (first row of"
                      + " the tab) has the object's name.")
          Boolean matchHeader,
      @Field(
              label = "Input",
              kind = FieldKind.SELECT,
              showWhen = "operation=write|append",
              options = {"user-entered", "user-entered-formulas", "raw"},
              defaultValue = "\"user-entered\"",
              help =
                  "user-entered: as if typed, so '3/4' may become a date and '12' a number, but"
                      + " text that starts with =, +, - or @ (after any spaces or control"
                      + " characters, and is not a number), or with a tab or a carriage return, is"
                      + " kept as text, so a value from a message can never become a formula."
                      + " user-entered-formulas: as if typed, formulas included: only for values"
                      + " the flow controls, since a formula such as IMPORTXML can fetch or send"
                      + " data when the sheet is opened. raw: stored exactly as given. Used by"
                      + " write and append.")
          String input,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  private final ClientSource clients;

  public Sheets() {
    this(Accounts.SERVER);
  }

  Sheets(ClientSource clients) {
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
    if (blank(c.spreadsheetId())) {
      p.add(Problem.error("spreadsheetId", "Enter the spreadsheet id."));
    }
    return p;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = blank(c.operation()) ? "read" : c.operation();
    GoogleClient g = clients.client(host, c.service());
    String sheet = API + "/" + enc(Support.required(c.spreadsheetId(), in, "Spreadsheet id"));
    JsonNode result =
        switch (op) {
          case "read" -> read(g, c, in, sheet);
          case "write" -> write(g, c, in, sheet);
          case "append" -> append(g, c, in, sheet);
          case "clear" -> clear(g, c, in, sheet);
          case "tabs" -> tabs(g, sheet);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", Support.put(in, c.resultPath(), result));
  }

  private static String range(Config c, Message in) throws NodeError {
    return Support.required(c.range(), in, "Range");
  }

  private JsonNode read(GoogleClient g, Config c, Message in, String sheet) throws NodeError {
    String render =
        switch (c.render() == null ? "formatted" : c.render()) {
          case "unformatted" -> "UNFORMATTED_VALUE";
          case "formulas" -> "FORMULA";
          default -> "FORMATTED_VALUE";
        };
    JsonNode answer =
        g.json(
            Req.get(sheet + "/values/" + enc(range(c, in)))
                .param("valueRenderOption", render)
                .param("majorDimension", "ROWS"));
    ObjectNode r = obj();
    r.put("range", answer.path("range").asString(""));
    ArrayNode values =
        answer.path("values").isArray() ? (ArrayNode) answer.get("values") : Support.arr();
    r.set("values", values);
    if (Boolean.TRUE.equals(c.headerRow())) {
      ArrayNode rows = Support.arr();
      JsonNode header = values.isEmpty() ? null : values.get(0);
      for (int i = 1; i < values.size(); i++) {
        ObjectNode o = obj();
        for (int col = 0; header != null && col < header.size(); col++) {
          JsonNode cell = values.get(i).get(col);
          o.set(
              header.get(col).asString(),
              cell == null ? Support.JSON.getNodeFactory().stringNode("") : cell);
        }
        rows.add(o);
      }
      r.set("rows", rows);
    }
    return r;
  }

  private ArrayNode rows(Config c, Message in) throws NodeError {
    String path = blank(c.rowsPath()) ? "payload.rows" : c.rowsPath().strip();
    JsonNode v;
    try {
      v = in.valueAt(path);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad rows path: " + e.getMessage(), e);
    }
    if (v == null || v.isNull()) {
      throw new NodeError("There are no rows at " + path);
    }
    if (!v.isArray() && !v.isObject()) {
      throw new NodeError("The rows at " + path + " are not a list");
    }
    ArrayNode out = Support.arr();
    if (v.isObject()) {
      out.add(v);
    } else if (v.isEmpty() || v.get(0).isArray() || v.get(0).isObject()) {
      v.forEach(out::add);
    } else {
      out.add(v); // one row of plain values
    }
    return out;
  }

  /** Cells must be strings, numbers or booleans; anything else is written as JSON text. */
  private static ArrayNode cells(JsonNode row, boolean noFormulas) {
    ArrayNode out = Support.arr();
    for (JsonNode cell : row) {
      if (cell == null || cell.isNull()) {
        out.add("");
      } else if ((cell.isObject() || cell.isArray())) {
        out.add(text(cell.toString(), noFormulas));
      } else if (cell.isString()) {
        out.add(text(cell.asString(), noFormulas));
      } else {
        out.add(cell);
      }
    }
    return out;
  }

  private static final java.util.regex.Pattern NUMBER =
      java.util.regex.Pattern.compile("[+-]?(\\d+([.,]\\d*)?|[.,]\\d+)([eE][+-]?\\d+)?%?");

  /**
   * Text that Sheets would run as a formula gets a leading apostrophe, which Sheets reads as "this
   * is text" and does not show. That is text whose first character that is not
   * whitespace or a control character is =, +, - or @ (and that is not a number), and text that
   * starts with a tab or a carriage return, which spreadsheet tools are known to read past.
   */
  static String text(String value, boolean noFormulas) {
    if (!noFormulas || value.isEmpty()) {
      return value;
    }
    if (value.charAt(0) == '\t' || value.charAt(0) == '\r') {
      return "'" + value;
    }
    int i = 0;
    while (i < value.length()
        && (Character.isWhitespace(value.charAt(i))
            || Character.isISOControl(value.charAt(i))
            || Character.isSpaceChar(value.charAt(i)))) {
      i++;
    }
    if (i == value.length() || "=+-@".indexOf(value.charAt(i)) < 0) {
      return value;
    }
    return NUMBER.matcher(value.strip()).matches() ? value : "'" + value;
  }

  private static String sheetName(String range) {
    int bang = range.lastIndexOf('!');
    String name = bang < 0 ? range : range.substring(0, bang);
    return name;
  }

  private ArrayNode toGrid(GoogleClient g, Config c, Message in, String sheet, ArrayNode rows)
      throws NodeError {
    ArrayNode grid = Support.arr();
    boolean byHeader = Boolean.TRUE.equals(c.matchHeader()) && "append".equals(c.operation());
    JsonNode header = null;
    if (byHeader) {
      String tab = sheetName(range(c, in));
      JsonNode h = g.json(Req.get(sheet + "/values/" + enc(tab + "!1:1")));
      header =
          h.path("values").isArray() && !h.get("values").isEmpty() ? h.get("values").get(0) : null;
      if (header == null) {
        throw new NodeError(
            "The first row of '" + tab + "' is empty: there are no headers to match");
      }
    }
    for (JsonNode row : rows) {
      if (byHeader) {
        if (!row.isObject()) {
          throw new NodeError("To match columns by header the rows must be objects");
        }
        for (String name : row.propertyNames()) {
          boolean found = false;
          for (JsonNode hc : header) {
            found |= hc.asString().equals(name);
          }
          if (!found) {
            throw new NodeError("The header row has no column '" + name + "'");
          }
        }
        ArrayNode line = Support.arr();
        for (JsonNode hc : header) {
          line.add(
              row.has(hc.asString())
                  ? row.get(hc.asString())
                  : Support.JSON.getNodeFactory().nullNode());
        }
        grid.add(cells(line, noFormulas(c)));
      } else {
        if (row.isObject()) {
          ArrayNode line = Support.arr();
          row.properties().forEach(e -> line.add(e.getValue()));
          grid.add(cells(line, noFormulas(c)));
        } else {
          grid.add(cells(row, noFormulas(c)));
        }
      }
    }
    return grid;
  }

  /** Whether text is kept from becoming a formula: in "user-entered", the default. */
  private static boolean noFormulas(Config c) {
    return !"raw".equals(c.input()) && !"user-entered-formulas".equals(c.input());
  }

  private String inputOption(Config c) {
    return "raw".equals(c.input()) ? "RAW" : "USER_ENTERED";
  }

  private JsonNode write(GoogleClient g, Config c, Message in, String sheet) throws NodeError {
    String range = range(c, in);
    ArrayNode grid = toGrid(g, c, in, sheet, rows(c, in));
    ObjectNode body = obj();
    body.put("range", range);
    body.put("majorDimension", "ROWS");
    body.set("values", grid);
    JsonNode a =
        g.json(
            Req.of("PUT", sheet + "/values/" + enc(range))
                .param("valueInputOption", inputOption(c))
                .json(body));
    ObjectNode r = obj();
    r.put("range", a.path("updatedRange").asString(""));
    r.put("updatedRows", a.path("updatedRows").asInt(0));
    r.put("updatedCells", a.path("updatedCells").asInt(0));
    return r;
  }

  private JsonNode append(GoogleClient g, Config c, Message in, String sheet) throws NodeError {
    String range = range(c, in);
    ArrayNode grid = toGrid(g, c, in, sheet, rows(c, in));
    ObjectNode body = obj();
    body.put("majorDimension", "ROWS");
    body.set("values", grid);
    JsonNode a =
        g.json(
            Req.of("POST", sheet + "/values/" + enc(range) + ":append")
                .param("valueInputOption", inputOption(c))
                .param("insertDataOption", "INSERT_ROWS")
                .json(body));
    JsonNode u = a.path("updates");
    ObjectNode r = obj();
    r.put("range", u.path("updatedRange").asString(""));
    r.put("updatedRows", u.path("updatedRows").asInt(0));
    r.put("updatedCells", u.path("updatedCells").asInt(0));
    return r;
  }

  private JsonNode clear(GoogleClient g, Config c, Message in, String sheet) throws NodeError {
    JsonNode a =
        g.json(Req.of("POST", sheet + "/values/" + enc(range(c, in)) + ":clear").json(obj()));
    ObjectNode r = obj();
    r.put("range", a.path("clearedRange").asString(""));
    return r;
  }

  private JsonNode tabs(GoogleClient g, String sheet) throws NodeError {
    JsonNode a = g.json(Req.get(sheet).param("fields", "sheets.properties"));
    ArrayNode tabs = Support.arr();
    for (JsonNode s : a.path("sheets")) {
      JsonNode p = s.path("properties");
      ObjectNode t = obj();
      t.put("sheetId", p.path("sheetId").asInt());
      t.put("title", p.path("title").asString(""));
      t.put("index", p.path("index").asInt());
      t.put("rowCount", p.path("gridProperties").path("rowCount").asInt());
      t.put("columnCount", p.path("gridProperties").path("columnCount").asInt());
      tabs.add(t);
    }
    ObjectNode r = obj();
    r.set("tabs", tabs);
    return r;
  }
}
