package com.taskforge.api.config;

import com.taskforge.core.model.Role;
import java.util.UUID;

public record AuthenticatedUser(UUID id, String email, Role role) {
}
