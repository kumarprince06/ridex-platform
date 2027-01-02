package com.ridex.auth.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.auth.entity.AuthEvent;

public interface AuthEventRepository extends JpaRepository<AuthEvent, String> {

    /** This account's own history, newest first. Twenty is what a security screen shows. */
    java.util.List<AuthEvent> findTop20ByUserIdOrderByOccurredAtDesc(String userId);
}
