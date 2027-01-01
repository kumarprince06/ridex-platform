package com.ridex.support.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.support.entity.SupportMessage;

public interface SupportMessageRepository extends JpaRepository<SupportMessage, String> {

    List<SupportMessage> findByTicketIdOrderByCreatedAtAsc(String ticketId);
}
