package com.jobbeacon.controller.admin;

import com.jobbeacon.dto.response.ResponseGeneral;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse;
import com.jobbeacon.service.admin.AdminChatStatsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/chat-stats")
@RequiredArgsConstructor
public class AdminChatStatsController {

  private final AdminChatStatsService adminChatStatsService;

  @GetMapping
  public ResponseGeneral<AdminChatStatsResponse> stats(@RequestParam(defaultValue = "30") int days) {
    return ResponseGeneral.ofSuccess("success", adminChatStatsService.stats(days));
  }
}
