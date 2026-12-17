package com.tradevision.model;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/** What an admin did to an account, and when. */
@Data
@Document(collection = "admin_actions")
public class AdminAction {
    @Id private String id;
    private String adminId;
    private String action;
    private String targetUserId;
    private String detail;
    @Indexed private LocalDateTime at = LocalDateTime.now();
}
