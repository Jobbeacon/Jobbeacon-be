package com.jobbeacon.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.genai.types.Content;
import com.google.genai.types.Part;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ChatReplyGroundingTest {

  private static final String KNOWN = "3f1c2b9a-0d4e-4a7b-9c11-2e5f6a7b8c9d";
  private static final String OTHER = "11111111-2222-4333-8444-555555555555";

  @Test
  void keepsLinksToJobsFromToolResults() {
    String reply = "1. [**Java Dev**](/jobs/" + KNOWN + ") – ACME – 20 - 30 triệu";

    ChatReplyGrounding.Result result = ChatReplyGrounding.ground(reply, Set.of(KNOWN));

    assertThat(result.text()).isEqualTo(reply);
    assertThat(result.changed()).isFalse();
  }

  @Test
  void matchesIdsWhateverTheCase() {
    String reply = "[Job](/jobs/" + KNOWN.toUpperCase() + ")";

    assertThat(ChatReplyGrounding.ground(reply, Set.of(KNOWN)).changed()).isFalse();
  }

  @Test
  void unlinksJobsNoToolReturnedAndMalformedIds() {
    String reply = "1. [**Java Dev**](/jobs/" + OTHER + ") – ACME\n2. [Tester](/jobs/123)";

    ChatReplyGrounding.Result result = ChatReplyGrounding.ground(reply, Set.of(KNOWN));

    assertThat(result.text()).isEqualTo("1. **Java Dev** – ACME\n2. Tester");
    assertThat(result.removedLinks()).isEqualTo(2);
  }

  @Test
  void unlinksExternalAndOtherLinks() {
    String reply = "Ứng tuyển [tại đây](https://evil.example/apply \"x\") hoặc [trang chủ](/companies/1).";

    ChatReplyGrounding.Result result = ChatReplyGrounding.ground(reply, Set.of(KNOWN));

    assertThat(result.text()).isEqualTo("Ứng tuyển tại đây hoặc trang chủ.");
    assertThat(result.removedLinks()).isEqualTo(2);
  }

  @Test
  void replacesBareUrlsByTheirHost() {
    String reply = "Nguồn: https://www.itviec.com/it-jobs/java-123?src=x. Xem thêm http://topcv.vn";

    ChatReplyGrounding.Result result = ChatReplyGrounding.ground(reply, Set.of());

    assertThat(result.text()).isEqualTo("Nguồn: itviec.com. Xem thêm topcv.vn");
    assertThat(result.removedLinks()).isEqualTo(2);
  }

  @Test
  void leavesPlainTextAlone() {
    String reply = "Không tìm thấy tin nào. Bạn thử bỏ bớt bộ lọc [lương] nhé (ví dụ: Hà Nội).";

    assertThat(ChatReplyGrounding.ground(reply, Set.of()).changed()).isFalse();
  }

  @Test
  void knownIdsComeFromFunctionResponsesAnywhereInTheSession() {
    Map<String, Object> search = Map.of("result", Map.of("jobs", List.of(Map.of("id", KNOWN, "title", "Java"))));
    Map<String, Object> compacted = Map.of("result", Map.of("job_ids", List.of(OTHER.toUpperCase())));
    List<Content> contents = List.of(
        Content.builder().role("user").parts(Part.fromText("job " + "99999999-2222-4333-8444-555555555555"))
            .build(),
        Content.builder().role("user").parts(Part.fromFunctionResponse("search_jobs", compacted)).build(),
        Content.builder().role("user").parts(Part.fromFunctionResponse("search_jobs", search)).build());

    assertThat(ChatReplyGrounding.knownIds(contents)).containsExactlyInAnyOrder(KNOWN, OTHER);
  }
}
