package com.ridex.payment.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.ridex.payment.entity.PaymentEvent;

public interface PaymentEventRepository extends JpaRepository<PaymentEvent, String> {

    boolean existsByProviderAndProviderEventId(String provider, String providerEventId);

    java.util.List<PaymentEvent> findByPaymentIdOrderByReceivedAtAsc(String paymentId);
}
