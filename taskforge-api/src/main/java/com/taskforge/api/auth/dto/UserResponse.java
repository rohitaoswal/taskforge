package com.taskforge.api.auth.dto;

import com.taskforge.core.model.AppUser;
import com.taskforge.core.model.Role;
import java.time.Instant;
import java.util.UUID;

public record UserResponse(UUID id, String email, Role role, Instant createdAt) {

    public static UserResponse from(AppUser user) {
        return new UserResponse(
                user.getId(), user.getUsername(), user.getRole(), user.getCreatedAt());
    }
}
