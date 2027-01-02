package com.ridex.auth.dto;

import java.util.Set;

import com.ridex.auth.enums.AppContext;
import com.ridex.auth.enums.UserRole;

public record RefreshTokenResponse(
        String accessToken,
        String tokenType,
        String userId,
        String email,
        Set<UserRole> roles,
        AppContext app,
        String refreshToken) {
}
