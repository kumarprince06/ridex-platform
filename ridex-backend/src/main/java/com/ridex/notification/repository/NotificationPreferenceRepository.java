package com.ridex.notification.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import com.ridex.notification.entity.NotificationPreference;

public interface NotificationPreferenceRepository
        extends JpaRepository<NotificationPreference, String> {
}
