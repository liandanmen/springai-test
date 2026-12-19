package org.example.springaitest.dto;

import org.example.springaitest.pojo.UserAccount;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public record AdminUserVO(
        Long id,
        String username,
        String role,
        String status,
        String createdAt,
        String lastLoginAt
) {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static AdminUserVO from(UserAccount account) {
        return new AdminUserVO(
                account.getId(),
                account.getUsername(),
                account.getRole(),
                account.getStatus(),
                format(account.getCreatedAt()),
                format(account.getLastLoginAt())
        );
    }

    private static String format(LocalDateTime time) {
        return time == null ? null : time.format(FMT);
    }
}
