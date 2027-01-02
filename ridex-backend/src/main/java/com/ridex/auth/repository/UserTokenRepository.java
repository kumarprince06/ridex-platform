package com.ridex.auth.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.auth.enums.TokenPurpose;
import com.ridex.auth.entity.UserToken;

public interface UserTokenRepository extends JpaRepository<UserToken, String> {

    // Lookup is by hash, never by raw token - that is why the digest is deterministic (SHA-256)
    // rather than salted, and why uk_user_tokens_token_hash exists.
    Optional<UserToken> findByTokenHash(String tokenHash);

    // Lookup is by account and purpose, never by the code: six digits hashed deterministically
    // would be reversible from a database leak. Newest first - reissuing supersedes.
    Optional<UserToken> findFirstByUserIdAndPurposeAndConsumedAtIsNullOrderByCreatedAtDesc(
            String userId, TokenPurpose purpose);
}
