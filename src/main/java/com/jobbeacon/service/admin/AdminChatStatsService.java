package com.jobbeacon.service.admin;

import com.jobbeacon.dto.response.admin.AdminChatStatsResponse;

public interface AdminChatStatsService {

  AdminChatStatsResponse stats(int days);
}
