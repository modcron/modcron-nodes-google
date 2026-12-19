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
 * exit; smaller ones are delivered whole; a mail's attachments together are at most 50 MB, past
 * that refused in words. Each runs in a JVM of its own ({@link DownloadsAtTheLimit}), on the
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

  @Test
  void aMailsAttachmentsOverFiftyMegabytesTogetherAreRefusedInWords() throws Exception {
    run("gmail", "a", "words:The files come to more than 50 MB", "20,20,20");
  }

  static void run(String... args) throws Exception {
    SmallHeap.Result r = SmallHeap.run(DownloadsAtTheLimit.class, args);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
