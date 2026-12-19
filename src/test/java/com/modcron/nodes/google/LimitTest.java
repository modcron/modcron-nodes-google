// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it), the
 * files Google nodes put on the message as attachments: Google Drive's download of a file of the 50
 * MB a download may be, and Gmail's attachments given as base64url text in an answer just under
 * the same 50 MB (37 MiB decoded), alone and two at once, end in the files or in words, never an
 * exit; smaller ones are delivered whole; a mail's attachments are bounded by working memory:
 * three of 30 MB are the message on a 1 GB heap and a refusal in words at 128 MB. Each runs in a JVM of its own ({@link DownloadsAtTheLimit}), on the
 * image's collector for that heap.
 */
class LimitTest {
  @Test
  void oneDriveDownloadOfFiftyMegabytesOnA128MbHeapEndsInTheFileOrWords() throws Exception {
    run("drive", "a", "either");
  }

  @Test
  void twoDriveDownloadsOfFiftyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords()
      throws Exception {
    run("drive", "a,b", "either");
  }

  @Test
  void twoDriveDownloadsOfThirtyMegabytesAtOnceOnA128MbHeapEndInTheFileOrWords()
      throws Exception {
    run("drive", "a,b", "either", "30");
  }

  @Test
  void aDriveDownloadOfThirtyMegabytesOnA128MbHeapIsTheFile() throws Exception {
    run("drive", "a", "file", "30");
  }

  @Test
  void oneGmailAttachmentJustUnderTheAnswerLimitOnA128MbHeapEndsInTheFileOrWords()
      throws Exception {
    run("gmail", "a", "either");
  }

  @Test
  void twoGmailAttachmentsJustUnderTheAnswerLimitAtOnceOnA128MbHeapEndInTheFileOrWords()
      throws Exception {
    run("gmail", "a,b", "either");
  }

  @Test
  void aGmailAttachmentOfThirtyMegabytesOnA128MbHeapIsTheFile() throws Exception {
    run("gmail", "a", "file", "30");
  }

  @Test
  void aMailsAttachmentsOfEightMegabytesOnA128MbHeapAreAllAttached() throws Exception {
    run("gmail", "a", "file", "8,8");
  }

  // A mail's attachments are bounded by working memory alone: three of 30 MB (40 MB of base64
  // each, under the 50 MB answer) are the message on a large heap; at 128 MB a later one is refused
  // in words, never an exit.

  @Test
  void aMailsThreeAttachmentsOfThirtyMegabytesOnA1GbHeapAreAllAttached() throws Exception {
    onAHeapOf("-Xmx1g", DownloadsAtTheLimit.class, "gmail", "a", "file", "30,30,30");
  }

  @Test
  void aMailsThreeAttachmentsOfThirtyMegabytesOnA128MbHeapAreRefusedInWords() throws Exception {
    run("gmail", "a", "words:No working memory for another attachment now", "30,30,30");
  }

  static void run(String... args) throws Exception {
    SmallHeap.Result r = SmallHeap.run(DownloadsAtTheLimit.class, args);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /**
   * The same in a JVM of a large heap ({@code heap}, such as {@code -Xmx1g}), with the collector
   * the image runs at that heap ({@code ServerJvm.collectorFor}).
   */
  static void onAHeapOf(String heap, Class<?> main, String... args) throws Exception {
    java.util.List<String> command = new java.util.ArrayList<>();
    command.add(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(heap);
    command.addAll(
        com.modcron.testing.ServerJvm.collectorFor(com.modcron.testing.ServerJvm.heapOf(heap)));
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(main.getName());
    command.addAll(java.util.List.of(args));
    Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
    String out;
    try (java.io.InputStream in = p.getInputStream()) {
      out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    } finally {
      if (!p.waitFor(300, java.util.concurrent.TimeUnit.SECONDS)) {
        p.destroyForcibly();
      }
    }
    System.out.println(out);
    assertThat(out).doesNotContain("OutOfMemoryError");
    assertThat(p.exitValue()).as(out).isZero();
  }
}
