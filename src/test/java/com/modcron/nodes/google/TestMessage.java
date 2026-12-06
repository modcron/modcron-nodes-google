// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.Attachment;
import com.modcron.node.ErrorRecord;
import com.modcron.node.Hop;
import com.modcron.node.Message;
import com.modcron.node.Path;
import com.modcron.node.PendingReply;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A minimal message for tests. */
record TestMessage(
    JsonNode payload,
    Set<String> tags,
    int priority,
    List<Hop> history,
    PendingReply replyHandle,
    Map<String, Attachment> attachments)
    implements Message {

  TestMessage(
      JsonNode payload,
      Set<String> tags,
      int priority,
      List<Hop> history,
      PendingReply replyHandle) {
    this(payload, tags, priority, history, replyHandle, Map.of());
  }

  static final JsonMapper JSON = JsonMapper.builder().build();

  static TestMessage of(String json) {
    return new TestMessage(JSON.readTree(json), Set.of(), 5, List.of(), null);
  }

  public String id() {
    return "m1";
  }

  public String parentId() {
    return "m0";
  }

  public String traceId() {
    return "t1";
  }

  public ErrorRecord error() {
    return null;
  }

  public Message withPayload(JsonNode p) {
    return new TestMessage(p, tags, priority, history, replyHandle, attachments);
  }

  public Message withValueAt(String path, JsonNode value) {
    return Path.parse(path).write(this, value);
  }

  public JsonNode valueAt(String path) {
    return Path.parse(path).read(this);
  }

  public Message withTags(Set<String> t) {
    return new TestMessage(
        payload, new LinkedHashSet<>(t), priority, history, replyHandle, attachments);
  }

  public Message withPriority(int p) {
    return new TestMessage(payload, tags, p, history, replyHandle, attachments);
  }

  public Message withAttachment(String name, String contentType, byte[] bytes) {
    Map<String, Attachment> a = new java.util.LinkedHashMap<>(attachments);
    a.put(name, new Att(name, contentType, bytes.clone()));
    return new TestMessage(payload, tags, priority, history, replyHandle, a);
  }

  public Message withoutAttachment(String name) {
    Map<String, Attachment> a = new java.util.LinkedHashMap<>(attachments);
    a.remove(name);
    return new TestMessage(payload, tags, priority, history, replyHandle, a);
  }

  /** A simple attachment. */
  record Att(String name, String contentType, byte[] bytes) implements Attachment {
    public long size() {
      return bytes.length;
    }

    public String checksum() {
      return "test";
    }

    public java.io.InputStream openStream() {
      return new java.io.ByteArrayInputStream(bytes);
    }

    public java.nio.ByteBuffer asReadOnlyBuffer() {
      return java.nio.ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    public byte[] copyBytes() {
      return bytes.clone();
    }

    public byte[] bytesDoNotModify() {
      return bytes;
    }
  }

  public Message withReplyHandle(PendingReply reply) {
    return new TestMessage(payload, tags, priority, history, reply, attachments);
  }

  TestMessage withHistory(List<Hop> h) {
    return new TestMessage(payload, tags, priority, h, replyHandle, attachments);
  }

  public Hop previous(int hopsBack) {
    int i = history.size() - hopsBack;
    return hopsBack >= 1 && i >= 0 ? history.get(i) : null;
  }

  public Hop previousByType(String type) {
    for (int i = history.size() - 1; i >= 0; i--) {
      if (history.get(i).nodeTypeId().equals(type)) return history.get(i);
    }
    return null;
  }

  public Hop previousByName(String name) {
    for (int i = history.size() - 1; i >= 0; i--) {
      if (history.get(i).nodeName().equals(name)) return history.get(i);
    }
    return null;
  }
}
