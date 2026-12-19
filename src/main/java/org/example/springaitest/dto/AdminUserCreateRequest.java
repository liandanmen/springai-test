package org.example.springaitest.dto;

public record AdminUserCreateRequest(String username, String password, String role, String status) {
}
